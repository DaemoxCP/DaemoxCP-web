package org.daemoxcp.web.handlers.sql;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/** An SQL import, as SqlImportStart runs it and the page follows it (SqlImportStatus). */
public class SqlImportJob {
    public String id;
    /** Read by other threads (the restart asks whether a job runs, RunningWork): volatile. */
    public volatile String status; // pending, running, completed, error
    public String sqlFile;
    /** The copy without DEFINERs this import reads, while it runs (another import's start leaves it alone). */
    public volatile java.nio.file.Path cleanedFile;
    public String database;
    public String username;
    public long fileSize;
    public long bytesProcessed;
    public int progressPercent;
    public String eta;
    public String speed;
    public long startTime;
    public long endTime;
    /** The console, at most 500 lines, each one {level, text}: see {@link #appendLog(String, String)}. */
    private final java.util.ArrayDeque<String[]> consoleLines = new java.util.ArrayDeque<>();
    public String errorMessage;
    public Process process;

    public SqlImportJob(String id) {
        this.id = id;
        this.status = "pending";
        this.startTime = System.currentTimeMillis();
    }

    /** A plain line the panel writes. */
    public void appendLog(String line) {
        appendLog("", line);
    }

    /** A line of mysql or pv: theirs, in English; the page colours it by the words ERROR and WARNING. */
    public void appendOutput(String line) {
        synchronized (this) {
            if (line != null && MYSQL_ERROR.matcher(line).find()) sqlErrors++;
        }
        appendLog("output", line);
    }

    /**
     * The statements mysql refused: its "ERROR 1064 (42000) at line 3: ..." lines. The import runs with --force,
     * so mysql goes on past them and still exits 0 (measured on the VM, 25/11/2026): the exit code alone said
     * "completed successfully" with a statement skipped.
     */
    public int sqlErrors = 0;
    static final java.util.regex.Pattern MYSQL_ERROR = java.util.regex.Pattern.compile("^ERROR \\d+ \\([0-9A-Z]{5}\\)");

    /**
     * The outcome, from mysql's exit code and the statements it refused. Exit 0 and none refused: completed.
     * Exit 0 with some refused: completed_with_errors, neither a success nor a failure, because what mysql could do
     * is in and the rest is not. Any other exit: error. The duration line only when mysql went to the end.
     */
    public synchronized void finish(int exitCode, String successText, String durationText) {
        // Cancelled from the page: the cancel already wrote its line, and mysql, stopped, exits with an error code
        // that would turn "cancelled" into "error".
        if ("cancelled".equals(status)) return;
        endTime = System.currentTimeMillis();
        appendLog("");
        if (exitCode != 0) {
            status = "error";
            errorMessage = "MySQL exit code: " + exitCode;
            appendLog("error", I18n.tr("server.sqlImport.log.error", java.util.Map.of("code", exitCode)));
            return;
        }
        progressPercent = 100;
        bytesProcessed = fileSize;
        if (sqlErrors == 0) {
            status = "completed";
            appendLog("success", successText);
        } else {
            status = "completed_with_errors";
            errorMessage = I18n.trn("server.sqlImport.log.withErrors", sqlErrors, java.util.Map.of());
            appendLog("warning", "=== " + errorMessage + " ===");
        }
        appendLog(durationText);
    }

    /**
     * Cancelled from the page: the state written first, then mysql stopped, so that its exit, which follows, finds the
     * job cancelled (finish, failed) and leaves it so. False when it was not running (no process yet, or already ended).
     */
    public synchronized boolean cancel(String line) {
        Process p = process;
        if (!"running".equals(status) || p == null || !p.isAlive()) return false;
        endTime = System.currentTimeMillis();
        status = "cancelled";
        appendLog("");
        appendLog("warning", line);
        org.daemoxcp.web.util.ProcessStop.force(p);
        return true;
    }

    /**
     * The import stopped by an error of the panel's (a file it could not read or write, a program it could not start):
     * said by {@code message}, a sentence of the panel's that never holds an exception's text (rule r19). A cancelled job
     * stays cancelled: stopping mysql makes its streams fail too.
     */
    public synchronized void failed(String message) {
        if ("cancelled".equals(status)) return;
        errorMessage = message;
        endTime = System.currentTimeMillis();
        status = "error";
        appendLog("");
        appendLog("error", I18n.tr("server.w.runImport.3", java.util.Map.of("message", message)));
    }

    /**
     * A line with its level: "" (plain), "info", "success", "warning", "error" or "output" (a tool's line). The page
     * colours the panel's lines by the level and never by their words, which are in the panel's language.
     */
    public synchronized void appendLog(String level, String line) {
        for (String part : String.valueOf(line).split("\n", -1)) consoleLines.add(new String[] { level, part });
        while (consoleLines.size() > 500) consoleLines.removeFirst();
    }

    /** consoleLog, one line after the other, and consoleLevels, the level of each line in the same order. */
    private synchronized void putConsole(JSONObject json) {
        StringBuilder log = new StringBuilder();
        JSONArray levels = new JSONArray();
        for (String[] l : consoleLines) {
            log.append(l[1]).append('\n');
            levels.put(l[0]);
        }
        json.put("consoleLog", log.toString());
        json.put("consoleLevels", levels);
    }

    public JSONObject toJson() {
        JSONObject json = new JSONObject();
        json.put("id", id);
        json.put("status", status);
        // The file by its name: its folder is the panel's, never the page's (rule r19).
        json.put("sqlFile", sqlFile == null ? "" : java.nio.file.Path.of(sqlFile).getFileName().toString());
        json.put("database", database);
        json.put("fileSize", fileSize);
        json.put("fileSizeHuman", humanReadableSize(fileSize));
        json.put("bytesProcessed", bytesProcessed);
        json.put("bytesProcessedHuman", humanReadableSize(bytesProcessed));
        json.put("progressPercent", progressPercent);
        json.put("sqlErrors", sqlErrors);
        json.put("eta", eta != null ? eta : "");
        json.put("speed", speed != null ? speed : "");
        json.put("startTime", startTime);
        json.put("endTime", endTime);
        // In seconds, as its name says: until 21/12/2026 it held milliseconds and the page divided by 1000
        json.put("elapsedSeconds", ((endTime > 0 ? endTime : System.currentTimeMillis()) - startTime) / 1000);
        putConsole(json);
        json.put("errorMessage", errorMessage != null ? errorMessage : "");
        return json;
    }

    private String humanReadableSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.2f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024));
        return String.format(java.util.Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
