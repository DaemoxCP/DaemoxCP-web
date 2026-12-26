package org.daemoxcp.web.system;

import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.SecurityUtils;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.OutputStream;
import java.io.PrintStream;
import java.sql.ResultSet;
import java.util.List;
import org.daemoxcp.web.handlers.mysql.CreateMysqlUserDatabase;
import org.daemoxcp.web.handlers.mysql.UpdateMysqlDescription;

/**
 * The description of a panel database: which characters are accepted, on creation and on update.
 *
 * Creation (/insert_mysql_user_db) used to save the description as it was, and the SQL Import,
 * SQL Export, Empty database and Kafka pages put it in innerHTML: an "<img onerror=...>" ran in
 * the panel. The update silently dropped the characters that are not allowed, but let line breaks
 * through. Now both routes refuse the same thing, with a message that says what is allowed.
 *
 * Until 06/12/2026 the update also trimmed the spaces at the ends (rule r4: refused, never cleaned), the token came in
 * the body, and neither route wrote a line in the audit log.
 *
 * Run it from the folder with src/ (it reads the pages' fields), with a "database/" directory there (the SQLite path is
 * relative).
 */
public class DatabaseDescriptionTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        // The accounts' certificates in a folder of the test's own, with no CA: the accounts it makes get TLS alone, and
        // nothing is written in MySQL's real folder or its CRL (MYSQL-ACCOUNT-CERTS.md).
        MysqlSslDir.dir = java.nio.file.Files.createTempDirectory("ssl-of-the-test");
        rule();
        handlers();
        OUT.println(failures == 0 ? "\nAll checks passed." : "\nFailed checks: " + failures);
        if (failures > 0) System.exit(1);
    }

    static void rule() {
        OUT.println("== Which descriptions are accepted ==");
        for (String d : List.of("", "Online shop", "API: v2 / backend_1 (prod)", "E-commerce site, orders!", "x".repeat(255)))
            check("accepted: \"" + (d.length() > 30 ? d.substring(0, 30) + "..." : d) + "\"", SecurityUtils.isValidDescription(d));
        for (String d : List.of("<img src=x onerror=alert(1)>", "\" onmouseover=\"alert(1)", "the company's", "Caf\u00e9",
                "a\nb", "a\tb", "R&D", "x".repeat(256))) {
            String shown = d.replace("\n", "\\n").replace("\t", "\\t");
            check("refused: " + shown.substring(0, Math.min(shown.length(), 30)), !SecurityUtils.isValidDescription(d));
        }
        check("null is refused", !SecurityUtils.isValidDescription(null));
        check("a space at its start or end is refused, never trimmed (rule r4)", !SecurityUtils.isValidDescription(" Shop")
                && !SecurityUtils.isValidDescription("Shop ") && !SecurityUtils.isValidDescription(" "));
        // The pages' fields say the same rule before anything is sent: their pattern, as the browser reads it (the whole
        // value), accepts and refuses what the server does.
        List<String> samples = List.of("Online shop", "API: v2 / backend_1 (prod)", "E-commerce site, orders!", "x".repeat(255), "a",
                "<img src=x onerror=alert(1)>", "the company's", "Caf\u00e9", "a\nb", "R&D", " Shop", "Shop ", " ", "x".repeat(256));
        for (String[] field : new String[][] {{"database-add.html", "description"}, {"databases.html", "newDescription"}}) {
            try {
                String page = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/pages", field[0]));
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("<input[^>]*\\bid=\"" + field[1] + "\"[^>]*>").matcher(page);
                java.util.regex.Matcher p = m.find() ? java.util.regex.Pattern.compile("\\bpattern=\"([^\"]+)\"").matcher(m.group()) : null;
                java.util.regex.Pattern rule = p != null && p.find() ? java.util.regex.Pattern.compile(p.group(1)) : null;
                List<String> differ = new java.util.ArrayList<>();
                for (String d : samples)
                    if (rule == null || rule.matcher(d).matches() != SecurityUtils.isValidDescription(d)) differ.add(d.length() > 20 ? d.substring(0, 20) : d);
                check(field[0] + " #" + field[1] + ": the browser's rule is the server's" + (differ.isEmpty() ? "" : ", not for " + differ),
                        rule != null && differ.isEmpty() && m.group().contains("maxlength=\"255\"") && m.group().contains("aria-describedby=\""));
            } catch (java.io.IOException e) {
                check(field[0] + " read (run from the folder with src/)", false);
            }
        }
    }

    static String description(String user, String db) throws Exception {
        try (ResultSet rs = Main.dbManager.getMysqlUser(user, db)) { return rs.next() ? rs.getString("description") : null; }
    }

    static void handlers() throws Exception {
        OUT.println("\n== The real routes ==");
        PrintStream out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "admin");
        Main.dbManager.insertMysqlUser("u_desc", "test", "db_desc", "Old description");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(out);
        FakeExchange.cookie = prefix + "=" + sid;
        String csrf = Main.sessionsManager.getCsrfToken(sid);
        FakeExchange.auditTable();
        String html = "<img src=x onerror=alert(1)>";
        FakeExchange s;

        s = FakeExchange.run(new CreateMysqlUserDatabase(), new FakeExchange("POST", "/insert_mysql_user_db",
                new JSONObject().put("databaseName", "db_new").put("username", "u_new").put("password", "Test1234!")
                        .put("description", html).toString()).withCookie().withToken(csrf));
        check("creation with HTML in the description: 400 with the message, before MySQL", refused(s, 400, "server.db.badDescription"));
        check("and nothing goes into the panel list", Main.dbManager.mysqlUserOfDatabase("db_new") == null);
        s = FakeExchange.run(new CreateMysqlUserDatabase(), new FakeExchange("POST", "/insert_mysql_user_db",
                new JSONObject().put("databaseName", "db_new").put("username", "u_new").put("password", "Test1234!")
                        .put("description", " Shop").toString()).withCookie().withToken(csrf));
        check("creation with a space at the start of the description: refused, never cleaned (rule r4)",
                refused(s, 400, "server.db.badDescription") && Main.dbManager.mysqlUserOfDatabase("db_new") == null);
        s = FakeExchange.run(new CreateMysqlUserDatabase(), new FakeExchange("POST", "/insert_mysql_user_db",
                new JSONObject().put("databaseName", "db_new").put("username", "u_new").put("password", "Test1234!")
                        .put("description", "x".repeat(5000)).toString()).withCookie().withToken(csrf));
        check("creation with a body beyond its bound (4 KiB): 413, never read further", refused(s, 413, "server.common.tooLarge"));

        // MySQL takes 32 characters for a user (64 for a database): until 27/12/2026 a longer name passed and MySQL's error came back.
        s = FakeExchange.run(new CreateMysqlUserDatabase(), new FakeExchange("POST", "/insert_mysql_user_db",
                new JSONObject().put("databaseName", "db_new").put("username", "u".repeat(33)).put("password", "Test1234!")
                        .put("description", "Shop").toString()).withCookie().withToken(csrf));
        check("creation with a user's name of 33 characters: refused before MySQL, with the message",
                refused(s, 400, "server.db.badUserName") && Main.dbManager.mysqlUserOfDatabase("db_new") == null);

        UpdateMysqlDescription h = new UpdateMysqlDescription();
        int lines = FakeExchange.audit("MYSQL_DESCRIPTION_CHANGED").size();
        s = update(h, "u_desc", "db_desc", html, csrf);
        check("update with HTML: 400 with the message, instead of silently dropping it", refused(s, 400, "server.db.badDescription"));
        check("and the description stays as it was", "Old description".equals(description("u_desc", "db_desc")));
        s = update(h, "u_desc", "db_desc", "line one\nline two", csrf);
        check("a line break is refused (it used to pass): 400", refused(s, 400, "server.db.badDescription"));
        s = update(h, "u_desc", "db_desc", "  API: v2 / backend_1 (prod)  ", csrf);
        check("spaces at its ends: refused, never trimmed (until 06/12/2026 it was saved without them; rule r4)",
                refused(s, 400, "server.db.badDescription") && "Old description".equals(description("u_desc", "db_desc")));
        s = update(h, "u_other", "db_desc", "Shop", csrf);
        check("a pair not in the panel's list: 404, said as such (it used to be a failure of the database)",
                refused(s, 404, "server.db.notPanelUser"));
        s = update(h, "u_desc", "db_desc", "Shop", null);
        check("without the token in the header: 403, nothing changed", refused(s, 403, "server.common.invalidToken")
                && "Old description".equals(description("u_desc", "db_desc")));
        s = FakeExchange.run(h, new FakeExchange("POST", "/update_mysql_description", new JSONObject().put("database", "db_desc")
                .put("username", "u_desc").put("description", "Shop").put("csrf_token", csrf).toString()).withCookie());
        check("  the token in the body as before 06/12/2026: 403 too", refused(s, 403, "server.common.invalidToken"));
        check("  and no line written for any refusal", FakeExchange.audit("MYSQL_DESCRIPTION_CHANGED").size() == lines);
        s = update(h, "u_desc", "db_desc", "API: v2 / backend_1 (prod)", csrf);
        check("a valid description: 200, saved as it was sent", s.status == 200 && s.json().optBoolean("success")
                && I18n.tr("server.db.descriptionSaved").equals(s.json().optString("message"))
                && "API: v2 / backend_1 (prod)".equals(description("u_desc", "db_desc")));
        check("  its answer: JSON with its charset, never kept (rule r15)",
                "application/json; charset=utf-8".equals(s.responseHeaders.getFirst("Content-Type"))
                        && "no-store".equals(s.responseHeaders.getFirst("Cache-Control")));
        java.util.List<String> written = FakeExchange.audit("MYSQL_DESCRIPTION_CHANGED");
        check("  one line in the audit log: who, which pair, from where (rule r22)", written.size() == lines + 1
                && written.get(written.size() - 1).equals("admin|database=db_desc user=u_desc|" + FakeExchange.IP));
        s = FakeExchange.run(h, new FakeExchange("GET", "/update_mysql_description", null).withCookie().withToken(csrf));
        check("another method: 405 with the method allowed", refused(s, 405, "server.common.methodNotAllowed")
                && "POST".equals(s.responseHeaders.getFirst("Allow")));
        s = update(h, "u_desc", "db_desc", "x".repeat(3000), csrf);
        check("a body beyond its bound: 413, never read further", refused(s, 413, "server.common.tooLarge"));
    }

    static FakeExchange update(UpdateMysqlDescription h, String user, String db, String description, String token) throws Exception {
        FakeExchange ex = new FakeExchange("POST", "/update_mysql_description", new JSONObject().put("database", db)
                .put("username", user).put("description", description).toString()).withCookie();
        return FakeExchange.run(h, token == null ? ex : ex.withToken(token));
    }

    /** A refusal in the pages' shape: the status, {"success": false, "error": the key's text} and nothing else. */
    static boolean refused(FakeExchange s, int status, String key) {
        JSONObject j = s.json();
        return s.status == status && j.length() == 2 && !j.optBoolean("success", true) && I18n.tr(key).equals(j.optString("error"));
    }
}
