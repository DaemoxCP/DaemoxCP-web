package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The SQL import and export pages in the pages' shape (PAGES-SHAPE.md), with the real handlers: another method refused
 * with the methods allowed, in the panel's language; the session's token in the X-CSRF-Token header; every body bounded;
 * files by their names alone, never a link, never a dump still being written; no path and no exception's text on a
 * page (rule r19); each action's line in the audit log with the session's administrator and the request's address.
 *
 * <p>mysqldump and MySQL's root password are replaced (SqlExportStart.exporter, rootPassword); the database is a
 * temporary SQLite one, the session real. The dumps' and imports' folders are the panel's own (next to the jar): the test
 * writes there only files whose names start with its own prefix, and removes them.
 *
 * Run it as root from an empty folder containing "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.handlers.sql.SqlPagesTest)
 */
public class SqlPagesTest {

    private static int failed = 0;
    static final PrintStream OUT = System.out;
    static String csrf;
    static final String PREFIX = "sqlpages" + ProcessHandle.current().pid();

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static FakeExchange call(HttpHandler h, String method, String uri, String body, String token) throws Exception {
        FakeExchange ex = new FakeExchange(method, uri, body).withCookie();
        if (token != null) ex.withToken(token);
        return FakeExchange.run(h, ex);
    }

    /** A refusal in the pages' shape: the status, {"success": false, "error": the key's text}, JSON with its charset. */
    static boolean refused(FakeExchange ex, int status, String key) {
        try {
            return ex.status == status && !ex.json().optBoolean("success", true) && ex.json().optString("error").equals(I18n.tr(key))
                    && "application/json; charset=utf-8".equals(ex.responseHeaders.getFirst("Content-Type"));
        } catch (Exception e) {
            return false;
        }
    }

    /** Another method: 405 with the methods allowed, in the panel's language. */
    static boolean onlyThese(HttpHandler h, String uri, String method, String allowed) throws Exception {
        FakeExchange ex = call(h, method, uri, "{}", csrf);
        return refused(ex, 405, "server.common.methodNotAllowed") && allowed.equals(ex.responseHeaders.getFirst("Allow"));
    }

    static List<String> audit(String action) throws Exception {
        List<String> out = new ArrayList<>();
        try (PreparedStatement p = Main.dbManager.get_connection().prepareStatement(
                "SELECT actor, detail, ip FROM audit_log WHERE action = ? ORDER BY id")) {
            p.setString(1, action);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(r.getString(1) + "|" + r.getString(2) + "|" + r.getString(3));
            }
        }
        return out;
    }

    static String last(String action) throws Exception {
        List<String> all = audit(action);
        return all.isEmpty() ? "" : all.get(all.size() - 1);
    }

    /** No folder of the panel's in an answer (rule r19). */
    static boolean clean(String text, Path folder) {
        return !text.contains(folder.toString()) && !text.contains("/root") && !text.contains("/home/");
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        try (Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS audit_log (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at DATETIME NOT NULL,"
                    + " actor TEXT NOT NULL, action TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '', ip TEXT NOT NULL DEFAULT '')");
        }
        Main.dbManager.mysqlUserOfDatabase("none");
        try (Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("INSERT INTO mysql_users (username, password, database_name, description) VALUES ('shop_user', 'pw', 'shopdb', '')");
        }
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "Admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        FakeExchange.cookie = prefix + "=" + sid;
        csrf = Main.sessionsManager.getCsrfToken(sid);

        Path exports = Path.of(SqlJobs.getSqlExportsDir()), imports = Path.of(SqlJobs.getSqlImportsDir());
        org.daemoxcp.web.system.SiteFiles.privateFolder(exports);
        org.daemoxcp.web.system.SiteFiles.privateFolder(imports);
        Path outside = Files.createTempDirectory("sql-pages-outside");
        try {
            export(exports);
            lists(exports, imports, outside);
            download(exports, outside);
            delete(exports, outside);
            importStart();
            importFails(imports);
            cancel();
            realImport(imports);
            definers(outside);
            primaryKeys();
            sources();
        } finally {
            for (Path folder : List.of(exports, imports))
                try (var s = Files.list(folder)) {
                    for (Path p : s.toList()) if (p.getFileName().toString().startsWith(PREFIX) || p.getFileName().toString().startsWith("shopdb-"))
                        deleteTree(p);
                }
            deleteTree(outside);
        }

        OUT.println();
        OUT.println(failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
            try (var s = Files.list(p)) { for (Path c : s.toList()) deleteTree(c); }
        Files.delete(p);
    }

    static boolean finished(String id, long millis) throws InterruptedException {
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            SqlExportJob j = SqlJobs.exportJobs.get(id);
            if (j != null && SqlJobs.finished(j.status)) return true;
            Thread.sleep(50);
        }
        return false;
    }

    static void export(Path exports) throws Exception {
        OUT.println("\n== /api/sql/export/start and /status: a dump of one of the panel's databases ==");
        SqlExportStart start = new SqlExportStart();
        String uri = "/api/sql/export/start";
        List<String> passwords = new ArrayList<>();
        String[] fail = { null };
        CountDownLatch[] hold = { null };
        SqlExportStart.rootPassword = () -> "root-pw";
        SqlExportStart.exporter = (db, pw, file, log, started) -> {
            passwords.add(pw);
            if (hold[0] != null) hold[0].await(20, TimeUnit.SECONDS);
            if (fail[0] != null) throw new IOException(fail[0]);
            Files.writeString(file, "-- dump of " + db + "\n");
            log.accept("dumped");
            return 1;
        };
        int lines = audit("SQL_EXPORT_STARTED").size();
        check("PUT: 405 with Allow POST, in the panel's language (it was an English text without Allow)", onlyThese(start, uri, "PUT", "POST"));
        JSONObject body = new JSONObject().put("database", "shopdb");
        check("no X-CSRF-Token header, or the token in the body (as the page sent it): 403, nothing started",
                refused(call(start, "POST", uri, body.toString(), null), 403, "server.common.invalidToken")
                        && refused(call(start, "POST", uri, new JSONObject(body.toString()).put("csrf_token", csrf).toString(), null), 403,
                        "server.common.invalidToken") && passwords.isEmpty());
        check("  a token that is not the session's: 403, nothing started", refused(call(start, "POST", uri, body.toString(), "x" + csrf), 403,
                "server.common.invalidToken") && passwords.isEmpty());
        check("  a body over 4 KiB: 413, never read whole", refused(call(start, "POST", uri,
                new JSONObject(body.toString()).put("x", "a".repeat(5000)).toString(), csrf), 413, "server.common.tooLarge"));
        check("  a body that is not JSON: 400", refused(call(start, "POST", uri, "database=shopdb", csrf), 400, "server.common.badRequest"));
        check("  a name that is not a database's (\"../x\", \"-x\", none): 400",
                refused(call(start, "POST", uri, new JSONObject().put("database", "../x").toString(), csrf), 400, "server.dbDelete.badDbName")
                        && refused(call(start, "POST", uri, new JSONObject().put("database", "-x").toString(), csrf), 400, "server.dbDelete.badDbName")
                        && refused(call(start, "POST", uri, "{}", csrf), 400, "server.dbDelete.badDbName"));
        try (Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("INSERT INTO mysql_users (username, password, database_name, description) VALUES ('old_row', 'pw', 'mysql', '')");
        }
        check("  MySQL's own database (even with a row of the panel's naming it, as an old page could write), one not in the list: 403",
                refused(call(start, "POST", uri, new JSONObject().put("database", "mysql").toString(), csrf), 403, "server.sqlExport.notPanelDatabase")
                        && refused(call(start, "POST", uri, new JSONObject().put("database", "otherdb").toString(), csrf), 403, "server.sqlExport.notPanelDatabase"));
        SqlExportStart.rootPassword = () -> "";
        check("  no root password: 400, nothing started", refused(call(start, "POST", uri, body.toString(), csrf), 400, "server.sqlImport.noPassword")
                && passwords.isEmpty() && audit("SQL_EXPORT_STARTED").size() == lines);
        SqlExportStart.rootPassword = () -> "root-pw";

        FakeExchange ok = call(start, "POST", uri, body.toString(), csrf);
        String id = ok.json().optString("jobId"), name = ok.json().optString("outputFile");
        check("a dump started: its job, its file by its name alone (" + ok.text() + ")", ok.status == 200 && ok.json().getBoolean("success")
                && SqlJobs.exportJobs.containsKey(id) && name.startsWith("shopdb-") && name.endsWith(".sql") && !name.contains("/"));
        check("  its line: the session's administrator, the database, the file, the request's address (" + last("SQL_EXPORT_STARTED") + ")",
                last("SQL_EXPORT_STARTED").equals("Admin|database=shopdb file=" + name + "|" + FakeExchange.IP));
        check("  mysqldump given the root password, and done", finished(id, 10000) && passwords.equals(List.of("root-pw"))
                && "completed".equals(SqlJobs.exportJobs.get(id).status) && Files.isRegularFile(exports.resolve(name)));
        FakeExchange status = call(new SqlExportStatus(), "GET", "/api/sql/export/status?jobId=" + id, null, null);
        JSONObject job = status.json().optJSONObject("job");
        check("  its state: completed, the file by its name, no folder in the console (" + status.text().length() + " bytes)",
                status.status == 200 && job != null && "completed".equals(job.getString("status")) && job.getString("outputFile").equals(name)
                        && job.getLong("endTime") > 0 && clean(status.text(), exports) && !status.text().contains("Exception"));
        check("the state: a jobId that is not a job's identifier: 400; one no job has: 404",
                refused(call(new SqlExportStatus(), "GET", "/api/sql/export/status?jobId=../x", null, null), 400, "server.common.badRequest")
                        && refused(call(new SqlExportStatus(), "GET", "/api/sql/export/status?jobId=" + UUID.randomUUID(), null, null), 404,
                        "server.dbDelete.unknownJob"));
        check("  POST: 405 with Allow GET", onlyThese(new SqlExportStatus(), "/api/sql/export/status", "POST", "GET"));

        // A second export of one database in the same minute: one name, so it waits for the first.
        hold[0] = new CountDownLatch(1);
        FakeExchange first = call(start, "POST", uri, body.toString(), csrf);
        FakeExchange second = call(start, "POST", uri, body.toString(), csrf);
        String firstName = first.json().optString("outputFile");
        // The minute may change between the two: then the names differ and both may run.
        check("two exports of one database while the first writes its file: the second 409, never two mysqldump on one file ("
                + second.status + ")", first.status == 200 && (refused(second, 409, "server.sqlExport.stillRunning")
                || (second.status == 200 && !second.json().optString("outputFile").equals(firstName))));
        hold[0].countDown();
        hold[0] = null;
        finished(first.json().optString("jobId"), 10000);

        fail[0] = exports.resolve("secret").toString() + ": denied";
        FakeExchange broken = call(start, "POST", uri, body.toString(), csrf);
        String brokenId = broken.json().optString("jobId");
        finished(brokenId, 10000);
        FakeExchange brokenState = call(new SqlExportStatus(), "GET", "/api/sql/export/status?jobId=" + brokenId, null, null);
        // A refusal has no job: the checks below fail, never the test (a planted fault must fail a check, not crash it).
        JSONObject b = brokenState.status == 200 && brokenState.json().optJSONObject("job") != null ? brokenState.json().getJSONObject("job") : new JSONObject();
        check("a dump that fails: error, said by its kind, never its text (a path) (" + b.optString("errorMessage") + ")",
                "error".equals(b.optString("status")) && b.optString("errorMessage").equals(I18n.tr("server.common.failedKind",
                        java.util.Map.of("kind", "IOException"))) && clean(brokenState.text(), exports) && !brokenState.text().contains("denied"));
        fail[0] = null;
    }

    static void lists(Path exports, Path imports, Path outside) throws Exception {
        OUT.println("\n== /api/sql/export/files and /api/sql/files: the folders' files, by name ==");
        Files.writeString(exports.resolve(PREFIX + "-list.sql"), "x");
        Files.writeString(outside.resolve("target.sql"), "secret");
        Files.createSymbolicLink(exports.resolve(PREFIX + "-link.sql"), outside.resolve("target.sql"));
        Files.createDirectories(exports.resolve(PREFIX + "-folder.sql"));
        Files.writeString(exports.resolve(PREFIX + " spaced.sql"), "x");
        FakeExchange list = call(new SqlExportsList(), "GET", "/api/sql/export/files", null, null);
        JSONArray files = list.json().getJSONArray("files");
        List<String> names = new ArrayList<>();
        boolean noPath = true;
        for (int i = 0; i < files.length(); i++) {
            names.add(files.getJSONObject(i).getString("name"));
            noPath &= !files.getJSONObject(i).has("path");
        }
        check("the dumps: a regular file by its name, never a link, a folder or a name that is not a file's; no path (" + names + ")",
                list.status == 200 && names.contains(PREFIX + "-list.sql") && !names.contains(PREFIX + "-link.sql")
                        && !names.contains(PREFIX + "-folder.sql") && !names.contains(PREFIX + " spaced.sql") && noPath);
        check("  POST: 405 with Allow GET", onlyThese(new SqlExportsList(), "/api/sql/export/files", "POST", "GET"));
        Files.writeString(imports.resolve(PREFIX + "-in.sql"), "SELECT 1;\n");
        Files.createSymbolicLink(imports.resolve(PREFIX + "-inlink.sql"), outside.resolve("target.sql"));
        FakeExchange in = call(new SqlFilesList(), "GET", "/api/sql/files", null, null);
        String text = in.text();
        check("the files to import: the same, never a link (" + in.json().getJSONArray("files").length() + " files)", in.status == 200
                && text.contains("\"" + PREFIX + "-in.sql\"") && !text.contains(PREFIX + "-inlink.sql") && !text.contains("\"path\""));
        Path linked = Files.createSymbolicLink(outside.resolve("folder-link"), exports);
        check("  a folder that is a link: nothing listed, never followed", SqlFilesList.list(linked, ".sql").isEmpty()
                && !SqlFilesList.list(exports, ".sql").isEmpty());
        check("  without a session: 401, nothing listed", call(new SqlFilesList(), "GET", "/api/sql/files", null, null).status == 200
                && FakeExchange.run(new SqlFilesList(), new FakeExchange("GET", "/api/sql/files", null)).status == 401);
    }

    static void download(Path exports, Path outside) throws Exception {
        OUT.println("\n== /api/sql/export/download: one dump, by its name ==");
        SqlExportDownload dl = new SqlExportDownload();
        String uri = "/api/sql/export/download?file=";
        byte[] content = new byte[70000];
        for (int i = 0; i < content.length; i++) content[i] = (byte) (i * 31);
        Files.write(exports.resolve(PREFIX + "-get.sql"), content);
        int lines = audit("SQL_EXPORT_DOWNLOADED").size();
        FakeExchange got = call(dl, "GET", uri + PREFIX + "-get.sql", null, null);
        check("a dump: its bytes as they are, its length said (" + got.length + "), an attachment with its name, never kept", got.status == 200
                && Arrays.equals(got.bytes(), content) && got.length == content.length && ("attachment; filename=\"" + PREFIX + "-get.sql\"").equals(got.responseHeaders.getFirst("Content-Disposition"))
                && "application/octet-stream".equals(got.responseHeaders.getFirst("Content-Type")) && "no-store".equals(got.responseHeaders.getFirst("Cache-Control")));
        check("  its line: who took which, and how many bytes (" + last("SQL_EXPORT_DOWNLOADED") + ")",
                audit("SQL_EXPORT_DOWNLOADED").size() == lines + 1
                        && last("SQL_EXPORT_DOWNLOADED").equals("Admin|file=" + PREFIX + "-get.sql bytes=70000|" + FakeExchange.IP));
        check("a name with a path or none: 400; one the folder does not have: 404; nothing sent, no line",
                refused(call(dl, "GET", uri + "..%2F" + PREFIX + "-get.sql", null, null), 400, "server.sqlExport.badName")
                        && refused(call(dl, "GET", "/api/sql/export/download", null, null), 400, "server.sqlExport.badName")
                        && refused(call(dl, "GET", uri + PREFIX + "-none.sql", null, null), 404, "server.sqlExport.notFound")
                        && audit("SQL_EXPORT_DOWNLOADED").size() == lines + 1);
        Files.writeString(outside.resolve("dl-target.sql"), "secret-content");
        Files.createSymbolicLink(exports.resolve(PREFIX + "-dllink.sql"), outside.resolve("dl-target.sql"));
        FakeExchange link = call(dl, "GET", uri + PREFIX + "-dllink.sql", null, null);
        check("  a link in the folder: 404, never what it points to (it was followed)", refused(link, 404, "server.sqlExport.notFound")
                && !link.text().contains("secret-content"));
        SqlExportJob done = new SqlExportJob(UUID.randomUUID().toString());
        done.status = "completed";
        done.outputFile = exports.resolve(PREFIX + "-get.sql").toString();
        SqlJobs.exportJobs.put(done.id, done);
        try {
            check("  a dump whose export has ended (its job still kept): sent", call(dl, "GET", uri + PREFIX + "-get.sql", null, null).status == 200);
        } finally {
            SqlJobs.exportJobs.remove(done.id);
        }
        SqlExportJob running = new SqlExportJob(UUID.randomUUID().toString());
        running.status = "running";
        running.outputFile = exports.resolve(PREFIX + "-get.sql").toString();
        SqlJobs.exportJobs.put(running.id, running);
        try {
            check("  a dump an export still writes: 409, not half a file", refused(call(dl, "GET", uri + PREFIX + "-get.sql", null, null), 409,
                    "server.sqlExport.stillRunning"));
        } finally {
            SqlJobs.exportJobs.remove(running.id);
        }
        check("  POST: 405 with Allow GET (any method was served)", onlyThese(dl, "/api/sql/export/download", "POST", "GET"));
        check("  without a session: 401", FakeExchange.run(dl, new FakeExchange("GET", uri + PREFIX + "-get.sql", null)).status == 401);
    }

    static void delete(Path exports, Path outside) throws Exception {
        OUT.println("\n== /api/sql/export/delete: one dump deleted, by its name ==");
        SqlExportDelete del = new SqlExportDelete();
        String uri = "/api/sql/export/delete";
        Path victim = Files.writeString(exports.resolve(PREFIX + "-del.sql"), "x");
        int lines = audit("SQL_EXPORT_DELETED").size();
        JSONObject body = new JSONObject().put("fileName", PREFIX + "-del.sql");
        check("PUT: 405 with Allow POST", onlyThese(del, uri, "PUT", "POST"));
        check("no X-CSRF-Token header, or the token in the body: 403, the file kept",
                refused(call(del, "POST", uri, body.toString(), null), 403, "server.common.invalidToken")
                        && refused(call(del, "POST", uri, new JSONObject(body.toString()).put("csrf_token", csrf).toString(), null), 403,
                        "server.common.invalidToken") && Files.exists(victim));
        check("  a body over 4 KiB: 413", refused(call(del, "POST", uri, new JSONObject(body.toString()).put("x", "a".repeat(5000)).toString(), csrf),
                413, "server.common.tooLarge") && Files.exists(victim));
        check("  a name with a path, none: 400; one the folder does not have: 404",
                refused(call(del, "POST", uri, new JSONObject().put("fileName", "../" + PREFIX + "-del.sql").toString(), csrf), 400, "server.sqlExport.badName")
                        && refused(call(del, "POST", uri, "{}", csrf), 400, "server.sqlExport.badName")
                        && refused(call(del, "POST", uri, new JSONObject().put("fileName", PREFIX + "-none.sql").toString(), csrf), 404, "server.sqlExport.notFound"));
        Path target = Files.writeString(outside.resolve("del-target.sql"), "keep");
        Path link = Files.createSymbolicLink(exports.resolve(PREFIX + "-dellink.sql"), target);
        check("  a link in the folder: 404, the link and what it points to kept",
                refused(call(del, "POST", uri, new JSONObject().put("fileName", PREFIX + "-dellink.sql").toString(), csrf), 404, "server.sqlExport.notFound")
                        && Files.exists(link, LinkOption.NOFOLLOW_LINKS) && Files.exists(target));
        SqlExportJob running = new SqlExportJob(UUID.randomUUID().toString());
        running.status = "running";
        running.outputFile = victim.toString();
        SqlJobs.exportJobs.put(running.id, running);
        try {
            check("  a dump an export still writes: 409, kept", refused(call(del, "POST", uri, body.toString(), csrf), 409, "server.sqlExport.stillRunning")
                    && Files.exists(victim));
        } finally {
            SqlJobs.exportJobs.remove(running.id);
        }
        check("  no line for any of them", audit("SQL_EXPORT_DELETED").size() == lines);
        // A dump that cannot be deleted (chflags sunlnk: its unlinking refused even to root; ZFS has no uchg): said, kept,
        // its line says so.
        Path stuck = Files.writeString(exports.resolve(PREFIX + "-stuck.sql"), "x");
        int flagged = new ProcessBuilder("chflags", "sunlnk", stuck.toString()).inheritIO().start().waitFor();
        try {
            FakeExchange no = call(del, "POST", uri, new JSONObject().put("fileName", PREFIX + "-stuck.sql").toString(), csrf);
            check("  a dump that cannot be deleted (sunlnk): 500, kept, its line says success=false (" + last("SQL_EXPORT_DELETED") + ")",
                    flagged == 0 && refused(no, 500, "server.sqlExport.deleteFailed") && Files.exists(stuck)
                            && last("SQL_EXPORT_DELETED").equals("Admin|file=" + PREFIX + "-stuck.sql success=false|" + FakeExchange.IP)
                            && audit("SQL_EXPORT_DELETED").size() == lines + 1);
        } finally {
            new ProcessBuilder("chflags", "nosunlnk", stuck.toString()).inheritIO().start().waitFor();
            Files.deleteIfExists(stuck);
        }
        FakeExchange ok = call(del, "POST", uri, body.toString(), csrf);
        check("a dump deleted: gone, its line with who and which (" + last("SQL_EXPORT_DELETED") + ")", ok.status == 200
                && ok.json().getBoolean("success") && !Files.exists(victim)
                && last("SQL_EXPORT_DELETED").equals("Admin|file=" + PREFIX + "-del.sql success=true|" + FakeExchange.IP));
    }

    static void importStart() throws Exception {
        OUT.println("\n== /api/sql/import/start: the refusals before anything runs (StoredNamesTest: the stored names, the folder) ==");
        SqlImportStart start = new SqlImportStart();
        String uri = "/api/sql/import/start";
        int lines = audit("SQL_IMPORT_STARTED").size();
        JSONObject body = new JSONObject().put("sqlFile", PREFIX + "-in.sql").put("database", "shopdb");
        check("PUT: 405 with Allow POST, in the panel's language", onlyThese(start, uri, "PUT", "POST"));
        check("no X-CSRF-Token header, or the token in the body: 403",
                refused(call(start, "POST", uri, body.toString(), null), 403, "server.common.invalidToken")
                        && refused(call(start, "POST", uri, new JSONObject(body.toString()).put("csrf_token", csrf).toString(), null), 403,
                        "server.common.invalidToken"));
        check("  a body over 4 KiB: 413; not JSON: 400", refused(call(start, "POST", uri, new JSONObject(body.toString()).put("x", "a".repeat(5000)).toString(), csrf),
                413, "server.common.tooLarge") && refused(call(start, "POST", uri, "sqlFile=x", csrf), 400, "server.common.badRequest"));
        check("  a name that is not a database's: 400; a file given by a path: 400, said as such (it was a JSON exception's text)",
                refused(call(start, "POST", uri, new JSONObject(body.toString()).put("database", "-x").toString(), csrf), 400, "server.dbDelete.badDbName")
                        && refused(call(start, "POST", uri, new JSONObject(body.toString()).put("sqlFile", "/etc/passwd").toString(), csrf), 400, "server.sqlImport.badName")
                        && refused(call(start, "POST", uri, new JSONObject().put("database", "shopdb").toString(), csrf), 400, "server.sqlImport.badName"));
        check("  none of them started anything, no line", SqlJobs.importJobs.isEmpty() && audit("SQL_IMPORT_STARTED").size() == lines);
    }

    static void importFails(Path imports) throws Exception {
        OUT.println("\n== An import that fails on its way: said by its kind, never its text ==");
        // The file gone between the start and the import's thread: the exception's text is its path (rule r19).
        SqlImportJob gone = new SqlImportJob(UUID.randomUUID().toString());
        gone.sqlFile = imports.resolve(PREFIX + "-gone.sql").toString();
        gone.database = "shopdb";
        gone.username = "shop_user";
        gone.status = "running";
        new SqlImportStart().runImport(gone, "pw");
        String state = gone.toJson().toString();
        check("its file gone meanwhile: error, the exception's kind (" + gone.errorMessage + "), no folder in its state",
                "error".equals(gone.status) && gone.errorMessage != null && gone.errorMessage.contains("NoSuchFileException")
                        && !gone.errorMessage.contains("/") && !state.contains(imports.toString()) && gone.endTime > 0);
    }

    static void cancel() throws Exception {
        OUT.println("\n== /api/sql/import/cancel: a running import stopped ==");
        SqlImportCancel cancel = new SqlImportCancel();
        String uri = "/api/sql/import/cancel";
        check("PUT: 405 with Allow POST", onlyThese(cancel, uri, "PUT", "POST"));
        SqlImportJob job = new SqlImportJob(UUID.randomUUID().toString());
        job.database = "shopdb";
        job.sqlFile = "/somewhere/" + PREFIX + "-in.sql";
        job.status = "running";
        job.process = new ProcessBuilder("/bin/sleep", "60").start();
        SqlJobs.importJobs.put(job.id, job);
        int lines = audit("SQL_IMPORT_CANCELLED").size();
        try {
            JSONObject body = new JSONObject().put("jobId", job.id);
            check("no X-CSRF-Token header, or the token in the body: 403, still running",
                    refused(call(cancel, "POST", uri, body.toString(), null), 403, "server.common.invalidToken")
                            && refused(call(cancel, "POST", uri, new JSONObject(body.toString()).put("csrf_token", csrf).toString(), null), 403,
                            "server.common.invalidToken") && job.process.isAlive());
            check("  a jobId that is not a job's identifier: 400; one no job has: 404; a body over 1 KiB: 413",
                    refused(call(cancel, "POST", uri, new JSONObject().put("jobId", "none").toString(), csrf), 400, "server.common.badRequest")
                            && refused(call(cancel, "POST", uri, new JSONObject().put("jobId", UUID.randomUUID().toString()).toString(), csrf), 404,
                            "server.dbDelete.unknownJob")
                            && refused(call(cancel, "POST", uri, new JSONObject(body.toString()).put("x", "a".repeat(2000)).toString(), csrf), 413,
                            "server.common.tooLarge") && job.process.isAlive());
            FakeExchange ok = call(cancel, "POST", uri, body.toString(), csrf);
            check("cancelled: mysql stopped, the job cancelled, its line with who and which (" + last("SQL_IMPORT_CANCELLED") + ")",
                    ok.status == 200 && ok.json().getBoolean("success") && job.process.waitFor(5, TimeUnit.SECONDS)
                            && "cancelled".equals(job.status) && job.endTime > 0
                            && last("SQL_IMPORT_CANCELLED").equals("Admin|database=shopdb file=" + PREFIX + "-in.sql|" + FakeExchange.IP));
            job.finish(137, "SUCCESS", "DURATION");
            job.failed("broken");
            check("  mysql's exit and its streams' failure after it: still cancelled", "cancelled".equals(job.status)
                    && !job.toJson().getString("consoleLog").contains("broken"));
            check("  cancelled again: 409, not running, no second line", refused(call(cancel, "POST", uri, body.toString(), csrf), 409,
                    "server.sqlImport.notRunning") && audit("SQL_IMPORT_CANCELLED").size() == lines + 1);
        } finally {
            job.process.destroyForcibly();
            SqlJobs.importJobs.remove(job.id);
        }
    }

    static String one(java.sql.Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement(); ResultSet r = st.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    static void dropReal(java.sql.Connection root) throws Exception {
        try (Statement st = root.createStatement()) {
            st.executeUpdate("DROP USER IF EXISTS `sqlp_user`@'%'");
            st.executeUpdate("DROP DATABASE IF EXISTS `sqlp_db`");
        }
    }

    static SqlImportJob waitImport(String id, long millis) throws InterruptedException {
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            SqlImportJob j = SqlJobs.importJobs.get(id);
            if (j != null && SqlJobs.finished(j.status)) return j;
            Thread.sleep(100);
        }
        return SqlJobs.importJobs.get(id);
    }

    /**
     * Two imports into the VM's MySQL (PANEL_SECRETS: the panel's secrets file, copied here; the test never writes the
     * real one), as SqlImportStart runs them: the database's own user over TCP and TLS with the panel's client
     * certificate. One with a procedure (the direct import), one without (through pv). The database and the user,
     * "sqlp_db" and "sqlp_user", are dropped at the end, even after a failure.
     */
    static void realImport(Path imports) throws Exception {
        OUT.println("\n== A real import into the VM's MySQL: the user's own account, the bytes as they are, the copy removed ==");
        String secrets = System.getenv("PANEL_SECRETS");
        check("PANEL_SECRETS given (the panel's secrets file: the import runs against the VM's MySQL)", secrets != null && !secrets.isEmpty());
        if (secrets == null || secrets.isEmpty()) return;
        Path config = Path.of("config");
        Files.createDirectories(config, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        Files.copy(Path.of(secrets), config.resolve("panel-secrets.properties"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.setPosixFilePermissions(config.resolve("panel-secrets.properties"), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        String rootPw = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        String pw = "Sqlp-" + UUID.randomUUID();
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        java.util.function.LongSupplier copies = () -> {
            try (var s = Files.list(tmp)) {
                return s.filter(p -> p.getFileName().toString().startsWith("sql_import_cleaned_")).count();
            } catch (IOException e) {
                return -1;
            }
        };
        try (java.sql.Connection root = org.daemoxcp.web.db.MysqlLocal.root(rootPw, "")) {
            dropReal(root);
            try {
                try (Statement st = root.createStatement()) {
                    st.executeUpdate("CREATE DATABASE `sqlp_db`");
                    st.executeUpdate("CREATE USER `sqlp_user`@'%' IDENTIFIED BY '" + pw + "' REQUIRE SSL");
                    st.executeUpdate("GRANT ALL PRIVILEGES ON `sqlp_db`.* TO `sqlp_user`@'%'");
                }
                try (PreparedStatement p = Main.dbManager.get_connection().prepareStatement(
                        "INSERT INTO mysql_users (username, password, database_name, description) VALUES ('sqlp_user', ?, 'sqlp_db', '')")) {
                    p.setString(1, pw);
                    p.executeUpdate();
                }
                java.io.ByteArrayOutputStream dump = new java.io.ByteArrayOutputStream();
                dump.write("CREATE TABLE t1 (id INT PRIMARY KEY, b BLOB);\nINSERT INTO t1 VALUES (1, _binary'".getBytes(StandardCharsets.US_ASCII));
                dump.write(0xE9);
                dump.write(("');\nDELIMITER ;;\nCREATE DEFINER=`nobody`@`localhost` PROCEDURE p1() BEGIN SELECT 1; END ;;\nDELIMITER ;\n")
                        .getBytes(StandardCharsets.US_ASCII));
                Files.write(imports.resolve(PREFIX + "-proc.sql"), dump.toByteArray());
                Files.writeString(imports.resolve(PREFIX + "-plain.sql"), "CREATE TABLE t2 (id INT PRIMARY KEY);\nINSERT INTO t2 VALUES (1),(2);\n");
                long before = copies.getAsLong();
                int lines = audit("SQL_IMPORT_STARTED").size();

                FakeExchange started = call(new SqlImportStart(), "POST", "/api/sql/import/start",
                        new JSONObject().put("sqlFile", PREFIX + "-proc.sql").put("database", "sqlp_db").toString(), csrf);
                String id = started.json().optString("jobId");
                check("an import started, as the database's own user (" + started.text() + ")", started.status == 200 && SqlJobs.importJobs.containsKey(id));
                SqlImportJob job = waitImport(id, 120000);
                check("  completed (" + (job == null ? "no job" : job.status + " " + job.errorMessage) + ")", job != null && "completed".equals(job.status));
                check("  a byte that is not UTF-8 arrives as it was (read as UTF-8 it became EF BF BD)",
                        "E9".equals(one(root, "SELECT HEX(b) FROM `sqlp_db`.t1 WHERE id = 1")));
                check("  the procedure made by the database's user, never by the dump's definer (" + one(root,
                        "SELECT DEFINER FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = 'sqlp_db' AND ROUTINE_NAME = 'p1'") + ")",
                        "sqlp_user@%".equals(one(root, "SELECT DEFINER FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = 'sqlp_db' AND ROUTINE_NAME = 'p1'")));
                check("  the copy without DEFINERs removed (it stayed in the temporary folder until the panel stopped)", copies.getAsLong() == before);
                check("  its line: who imported which file into which database (" + last("SQL_IMPORT_STARTED") + ")",
                        audit("SQL_IMPORT_STARTED").size() == lines + 1
                                && last("SQL_IMPORT_STARTED").equals("Admin|database=sqlp_db file=" + PREFIX + "-proc.sql|" + FakeExchange.IP));
                FakeExchange state = call(new SqlImportStatus(), "GET", "/api/sql/import/status?jobId=" + id, null, null);
                check("  its state: the file by its name, no folder in it", state.status == 200
                        && state.json().getJSONObject("job").getString("sqlFile").equals(PREFIX + "-proc.sql") && clean(state.text(), imports));

                // A real dump, as the export page and a deletion make it (MysqlBackup.export), into a folder that is not
                // there yet: made root's alone before the file exists, the file 0600, no DEFINER in it.
                Path dumps = Files.createTempDirectory("sql-pages-dumps");
                try {
                    Path dumpFile = dumps.resolve("new").resolve(PREFIX + "-real.sql");
                    long lineCount = org.daemoxcp.web.system.MysqlBackup.export("sqlp_db", rootPw, dumpFile, null, null);
                    String dumped = Files.readString(dumpFile);
                    check("a real dump into a folder not yet there: the folder rwx------, the file rw-------, its tables, no DEFINER ("
                            + lineCount + " lines)", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dumpFile.getParent()))
                                    .equals("rwx------") && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dumpFile))
                                    .equals("rw-------") && dumped.contains("CREATE TABLE `t1`") && !dumped.contains("DEFINER="));
                } finally {
                    deleteTree(dumps);
                }

                FakeExchange plain = call(new SqlImportStart(), "POST", "/api/sql/import/start",
                        new JSONObject().put("sqlFile", PREFIX + "-plain.sql").put("database", "sqlp_db").toString(), csrf);
                SqlImportJob pj = waitImport(plain.json().optString("jobId"), 120000);
                check("an import through pv: completed, both rows in, its copy removed (" + (pj == null ? "no job" : pj.status) + ")",
                        pj != null && "completed".equals(pj.status) && "2".equals(one(root, "SELECT COUNT(*) FROM `sqlp_db`.t2"))
                                && copies.getAsLong() == before);

                try (PreparedStatement p = Main.dbManager.get_connection().prepareStatement("UPDATE mysql_users SET password = ? WHERE username = 'sqlp_user'")) {
                    p.setString(1, "wrong-" + pw);
                    p.executeUpdate();
                }
                FakeExchange denied = call(new SqlImportStart(), "POST", "/api/sql/import/start",
                        new JSONObject().put("sqlFile", PREFIX + "-plain.sql").put("database", "sqlp_db").toString(), csrf);
                check("a user MySQL refuses: 400, MySQL's error code, never its words (" + denied.json().optString("error") + ")",
                        denied.status == 400 && denied.json().optString("error").equals(I18n.tr("server.sqlImport.authFailed",
                                java.util.Map.of("user", "sqlp_user", "database", "sqlp_db", "error", "ERROR 1045 (28000)")))
                                && !denied.text().contains("Access denied") && audit("SQL_IMPORT_STARTED").size() == lines + 2);
            } finally {
                dropReal(root);
                try (Statement st = Main.dbManager.get_connection().createStatement()) {
                    st.executeUpdate("DELETE FROM mysql_users WHERE username = 'sqlp_user'");
                }
                check("everything made in MySQL is gone", one(root, "SELECT COUNT(*) FROM mysql.user WHERE User = 'sqlp_user'").equals("0")
                        && one(root, "SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = 'sqlp_db'").equals("0"));
            }
        }
    }

    static void definers(Path outside) throws Exception {
        OUT.println("\n== The copy without DEFINERs (SqlImportStart.withoutDefiners) ==");
        byte[] raw = { (byte) 0x80, (byte) 0xFF, (byte) 0xC3, (byte) 0x28, (byte) 0xE9 };
        java.io.ByteArrayOutputStream in = new java.io.ByteArrayOutputStream(), want = new java.io.ByteArrayOutputStream();
        in.write("CREATE DEFINER=`root`@`localhost` PROCEDURE p()\n/*!50017 DEFINER=`root`@`%`*/ /*!50003 TRIGGER t */\nINSERT INTO b VALUES ('".getBytes(StandardCharsets.US_ASCII));
        in.write(raw);
        in.write("');\n".getBytes(StandardCharsets.US_ASCII));
        want.write("CREATE PROCEDURE p()\n/*!50003 TRIGGER t */\nINSERT INTO b VALUES ('".getBytes(StandardCharsets.US_ASCII));
        want.write(raw);
        want.write("');\n".getBytes(StandardCharsets.US_ASCII));
        Path from = Files.write(outside.resolve("dump.sql"), in.toByteArray()), to = outside.resolve("clean.sql");
        long removed = SqlImportStart.withoutDefiners(from, to, new SqlImportJob(UUID.randomUUID().toString()));
        check("each clause removed once, counted once (the trigger's comment as a whole), " + removed + " counted", removed == 2);
        check("  every other byte as it was, a byte that is not UTF-8 too (it became U+FFFD)", Arrays.equals(Files.readAllBytes(to), want.toByteArray()));
    }

    static void primaryKeys() throws Exception {
        OUT.println("\n== /primary_keys_api: the refusals before MySQL is asked ==");
        org.daemoxcp.web.handlers.mysql.PrimaryKeysApi pk = new org.daemoxcp.web.handlers.mysql.PrimaryKeysApi();
        String uri = "/primary_keys_api";
        JSONObject analyze = new JSONObject().put("action", "analyze_tables").put("database", "shopdb");
        check("GET: 405 with Allow POST, in the panel's language (it was an English text without Allow)", onlyThese(pk, uri, "GET", "POST"));
        check("no X-CSRF-Token header: 403", refused(call(pk, "POST", uri, analyze.toString(), null), 403, "server.common.invalidToken"));
        check("  a body over 4 KiB: 413; not JSON: 400",
                refused(call(pk, "POST", uri, new JSONObject(analyze.toString()).put("x", "a".repeat(5000)).toString(), csrf), 413, "server.common.tooLarge")
                        && refused(call(pk, "POST", uri, "action=list_databases", csrf), 400, "server.common.badRequest"));
        FakeExchange unknown = call(pk, "POST", uri, new JSONObject().put("action", "<b>drop</b>").toString(), csrf);
        check("  an unknown action: 400, never written back (it was, as it came)", refused(unknown, 400, "server.common.badRequest")
                && !unknown.text().contains("drop"));
        check("  no database, a name that is not one: 400; one of MySQL's own (the list leaves them out): 403",
                refused(call(pk, "POST", uri, new JSONObject().put("action", "analyze_tables").toString(), csrf), 400, "server.db.nameRequired")
                        && refused(call(pk, "POST", uri, new JSONObject(analyze.toString()).put("database", "a`b").toString(), csrf), 400,
                        "server.kafka.param.database")
                        && refused(call(pk, "POST", uri, new JSONObject(analyze.toString()).put("database", "mysql").toString(), csrf), 403,
                        "server.db.analyzeSystem")
                        && refused(call(pk, "POST", uri, new JSONObject(analyze.toString()).put("database", "performance_schema").toString(), csrf), 403,
                        "server.db.analyzeSystem"));
    }

    /**
     * A page script's POSTs: how many, and how many send the session's token in the X-CSRF-Token header. A fetch with
     * method POST carries the header written there; panelPost (panel.js) writes it itself, checked once in sources().
     * Since 18/12/2026 the import page sends its two with panelPost, its answers read by their status (panelAnswer).
     */
    static int[] posts(String script) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("fetch\\([^)]*method\\s*:\\s*'POST'[^)]*\\)").matcher(script);
        int[] n = new int[2];
        while (m.find()) {
            n[0]++;
            if (m.group().contains("'X-CSRF-Token':")) n[1]++;
        }
        java.util.regex.Matcher shared = java.util.regex.Pattern.compile("panelPost\\('").matcher(script);
        while (shared.find()) {
            n[0]++;
            n[1]++;
        }
        return n;
    }

    static void sources() throws Exception {
        OUT.println("\n== The SQL pages' sources: one shape ==");
        List<String> bad = new ArrayList<>();
        List<Path> pages = new ArrayList<>();
        try (var s = Files.list(Path.of("src/main/java/org/daemoxcp/web/handlers/sql"))) { pages.addAll(s.toList()); }
        pages.add(Path.of("src/main/java/org/daemoxcp/web/handlers/mysql/PrimaryKeysApi.java"));
        {
            for (Path p : pages) {
                String t = Files.readString(p);
                for (String no : List.of("Method not allowed", "csrf_token", "getMessage()", "readBody(", "sendResponseHeaders(405"))
                    if (t.contains(no)) bad.add(p.getFileName() + ": " + no);
            }
        }
        check("no English refusal, no token in a body, no exception's text, no body read without a bound (" + bad + ")", bad.isEmpty());
        String imp = Files.readString(Path.of("src/main/resources/assets/pages/sql-import.js"));
        String exp = Files.readString(Path.of("src/main/resources/assets/pages/sql-export.js"));
        int[] i = posts(imp), e = posts(exp);
        String panel = Files.readString(Path.of("src/main/resources/assets/panel.js"));
        check("panelPost sends the session's token in the X-CSRF-Token header, never in the body",
                panel.contains("return fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': panelToken() },")
                        && panel.contains("body: JSON.stringify(body || {}) });"));
        check("the pages' scripts: each POST with the token in the X-CSRF-Token header (import " + i[1] + " of " + i[0] + ", export "
                        + e[1] + " of " + e[0] + "), never in the body; a file by its name",
                i[0] == 2 && i[1] == 2 && e[0] == 1 && e[1] == 1 && !imp.contains("csrf_token:") && !exp.contains("csrf_token:")
                        && !imp.contains("f.path") && imp.contains("data-name=\"${escHtml(f.name)}\""));
    }
}
