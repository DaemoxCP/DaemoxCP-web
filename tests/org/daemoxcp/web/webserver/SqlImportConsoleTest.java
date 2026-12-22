package org.daemoxcp.web.webserver;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.daemoxcp.web.handlers.sql.SqlImportJob;

/**
 * The console of an SQL import (SqlImportJob): every line goes to the page with its level, in the same
 * order, so that the page colours the panel's lines by the level and not by their words, which are translated
 * (25/11/2026). The page splits consoleLog at every newline and takes the level at the same position: if the two
 * drifted apart by a single line, every colour after it would be on the wrong line. sql-import-browser-test.js checks
 * the page's side.
 *
 * Then the outcome: mysql runs with --force, goes on past a statement it refuses and still exits 0, so the exit code
 * alone said "completed successfully" with statements skipped (measured on the VM, 25/11/2026). Its ERROR lines are
 * counted now, and a cancelled import stays cancelled.
 */
public class SqlImportConsoleTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The lines of consoleLog as the page reads them: split at each newline, the last empty piece left out. */
    static List<String> lines(JSONObject j) {
        String log = j.getString("consoleLog");
        List<String> out = new ArrayList<>(List.of(log.split("\n", -1)));
        if (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
        return out;
    }

    static List<String> levels(JSONObject j) {
        JSONArray a = j.getJSONArray("consoleLevels");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        return out;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== The levels ==");
        SqlImportJob job = new SqlImportJob("job-1");
        job.sqlFile = "/home/panel/sql/shop.sql";
        job.appendLog("info", "=== SQL IMPORT START ===");
        job.appendLog("File: /home/panel/sql/error-notes.sql");
        job.appendLog("warning", "WARNING: pv not installed");
        job.appendOutput("ERROR 1064 (42000) at line 3");
        job.appendLog("");
        job.appendLog("success", "=== IMPORT COMPLETED ===");
        JSONObject j = job.toJson();
        check("one level per line, in the same order: " + levels(j),
                levels(j).equals(List.of("info", "", "warning", "output", "", "success"))
                        && lines(j).equals(List.of("=== SQL IMPORT START ===", "File: /home/panel/sql/error-notes.sql",
                        "WARNING: pv not installed", "ERROR 1064 (42000) at line 3", "", "=== IMPORT COMPLETED ===")));
        check("a plain line of the panel has no level, whatever its words", levels(j).get(1).isEmpty());
        check("a line of mysql is output: the page reads its English words", levels(j).get(3).equals("output"));

        System.out.println("\n== A text with newlines inside ==");
        SqlImportJob two = new SqlImportJob("job-2");
        two.appendLog("error", "=== ERROR: first line\nsecond line ===");
        two.appendLog("after");
        JSONObject t = two.toJson();
        check("split into two lines, both with the level: " + levels(t), levels(t).equals(List.of("error", "error", ""))
                && lines(t).equals(List.of("=== ERROR: first line", "second line ===", "after")));
        check("null is a line too, not a crash", lines(new SqlImportJob("job-0") {{ appendLog("error", null); }}.toJson()).equals(List.of("null")));

        System.out.println("\n== The last 500 lines ==");
        SqlImportJob many = new SqlImportJob("job-3");
        for (int i = 0; i < 600; i++) {
            if (i % 3 == 0) many.appendOutput("line " + i);
            else if (i % 3 == 1) many.appendLog("line " + i);
            else many.appendLog("info", "line " + i);
        }
        JSONObject m = many.toJson();
        List<String> ml = lines(m), mv = levels(m);
        check("500 lines and 500 levels", ml.size() == 500 && mv.size() == 500);
        check("the first ones dropped, the last kept", ml.get(0).equals("line 100") && ml.get(499).equals("line 599"));
        boolean aligned = true;
        for (int k = 0; k < 500; k++) {
            int i = Integer.parseInt(ml.get(k).substring(5));
            String want = i % 3 == 0 ? "output" : i % 3 == 1 ? "" : "info";
            if (!mv.get(k).equals(want)) aligned = false;
        }
        check("every kept line with its own level", aligned);

        System.out.println("\n== Written while it is read ==");
        // The import thread writes, the page's requests read: toJson must never see a line without its level.
        SqlImportJob busy = new SqlImportJob("job-4");
        AtomicReference<Throwable> broke = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            try { for (int i = 0; i < 20000; i++) busy.appendLog(i % 2 == 0 ? "info" : "", "line " + i); }
            catch (Throwable e) { broke.set(e); }
        });
        writer.start();
        boolean always = true;
        while (writer.isAlive()) {
            try {
                JSONObject b = busy.toJson();
                if (lines(b).size() != levels(b).size()) always = false;
            } catch (Throwable e) { broke.set(e); break; }
        }
        writer.join();
        check("no error while reading and writing together" + (broke.get() == null ? "" : ": " + broke.get()), broke.get() == null);
        check("lines and levels always the same number", always);

        System.out.println("\n== The outcome ==");
        // The texts are read by key, in English: the test holds no text of its own.
        org.daemoxcp.web.i18n.I18n.setProcessLanguage("en");
        SqlImportJob clean = new SqlImportJob("job-5");
        clean.appendOutput("Query OK, 1 row affected");
        clean.finish(0, "SUCCESS LINE", "DURATION LINE");
        check("exit 0 and nothing refused: completed, with the success and the duration lines",
                clean.status.equals("completed") && lines(clean.toJson()).containsAll(List.of("SUCCESS LINE", "DURATION LINE"))
                        && clean.toJson().getInt("sqlErrors") == 0);

        SqlImportJob refused = new SqlImportJob("job-6");
        refused.appendOutput("ERROR 1064 (42000) at line 2: You have an error in your SQL syntax");
        refused.appendOutput("<img src=x onerror=\"alert(1)\">");
        refused.appendOutput("mysql: [Warning] Using a password on the command line interface can be insecure.");
        refused.appendOutput("ERROR 1146 (42S02) at line 7: Table 'shop.t9' doesn't exist");
        refused.finish(0, "SUCCESS LINE", "DURATION LINE");
        JSONObject rj = refused.toJson();
        String withErrors = org.daemoxcp.web.i18n.I18n.trn("server.sqlImport.log.withErrors", 2, java.util.Map.of());
        check("exit 0 but two statements refused (mysql --force goes past them): completed_with_errors, "
                + rj.getInt("sqlErrors") + " errors", refused.status.equals("completed_with_errors") && rj.getInt("sqlErrors") == 2);
        check("no success line, the warning instead: " + withErrors, !lines(rj).contains("SUCCESS LINE")
                && lines(rj).contains("=== " + withErrors + " ===") && levels(rj).get(lines(rj).indexOf("=== " + withErrors + " ===")).equals("warning"));
        check("the duration, since mysql went to the end", lines(rj).contains("DURATION LINE"));
        check("the reason for whoever reads the history", refused.errorMessage.equals(withErrors));
        check("one refused statement, the singular text", !org.daemoxcp.web.i18n.I18n.trn("server.sqlImport.log.withErrors", 1, java.util.Map.of())
                .equals(withErrors));

        SqlImportJob failedJob = new SqlImportJob("job-7");
        failedJob.appendOutput("ERROR 2026 (HY000): SSL connection error: SSL is required but the server doesn't support it");
        failedJob.finish(1, "SUCCESS LINE", "DURATION LINE");
        check("any other exit: error, with the exit code, and no duration", failedJob.status.equals("error")
                && failedJob.errorMessage.equals("MySQL exit code: 1") && !lines(failedJob.toJson()).contains("DURATION LINE")
                && levels(failedJob.toJson()).get(levels(failedJob.toJson()).size() - 1).equals("error"));

        SqlImportJob cancelled = new SqlImportJob("job-8");
        cancelled.status = "cancelled";
        cancelled.appendLog("warning", "cancelled by the user");
        cancelled.finish(137, "SUCCESS LINE", "DURATION LINE");
        check("cancelled from the page: mysql stopped exits with an error code, and it stays cancelled",
                cancelled.status.equals("cancelled") && lines(cancelled.toJson()).equals(List.of("cancelled by the user")));

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        if (failed > 0) System.exit(1);
    }
}
