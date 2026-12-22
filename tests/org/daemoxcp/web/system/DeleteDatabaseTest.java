package org.daemoxcp.web.system;

import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.daemoxcp.web.handlers.mysql.DeleteMysqlUser;

/**
 * Deleting a database and its user, with the confirmation decided by the server.
 *
 * Before, a POST with two names was enough: no preview, no name to type, no
 * copy, and the names did not even have to be in the panel's list ("mysql" and "root"
 * got through). Here DeleteDatabase works with a fake MySQL, a fake list and a stopped
 * clock; the jobs run immediately, in the same thread. At the end the same requests go
 * through the real handler of /delete_mysql_user, with a real session and CSRF token.
 * The messages come out in English, and the expected texts are read by key from lang/en.json.
 *
 * It is run from an empty folder containing "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.DeleteDatabaseTest)
 */
public class DeleteDatabaseTest {

    private static int failed = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The text of a key up to its first {value}: what a message starts with, whatever the values are. */
    static String prefix(String key) {
        String text = I18n.tr(key);
        int brace = text.indexOf('{');
        return brace < 0 ? text : text.substring(0, brace);
    }

    static final class FakeMysql implements DeleteDatabase.Mysql {
        final Set<String> database = new HashSet<>();
        final Map<String, List<String>> host = new HashMap<>();
        final Map<String, List<String>> others = new HashMap<>();
        final List<String> authLog = new ArrayList<>();
        boolean copyFails, deleteFails, mysqlDown;
        Path folder;

        @Override public boolean databaseExists(String db) throws Exception {
            if (mysqlDown) throw new java.sql.SQLException("Communications link failure", "08S01", 0);
            return database.contains(db);
        }
        @Override public long[] tablesAndSize(String db) { return new long[] { 12, 5L * 1024 * 1024 + 300 * 1024 }; }
        @Override public List<String> otherDatabases(String u, String db) { return others.getOrDefault(u, List.of()); }
        @Override public List<String> host(String u, String db) { return host.getOrDefault(u, List.of()); }
        @Override public Path copy(String db) throws Exception {
            authLog.add("copy:" + db);
            if (copyFails) throw new IOException("mysqldump exited with code: 2 (Got error: 1044)");
            Path f = folder.resolve(db + "-before-deletion-20260101T000000Z.sql");
            Files.writeString(f, "-- copy of " + db + "\n");
            return f;
        }
        @Override public void delete(String db, String u, List<String> h) throws Exception {
            authLog.add("delete:" + db + ":" + u + ":" + h);
            if (deleteFails) throw new java.sql.SQLException("Access denied for user 'root'@'localhost'", "28000", 1045);
            database.remove(db);
            host.remove(u);
        }
    }

    static final class FakeRegistry implements DeleteDatabase.Inventory {
        final Set<String> pairs = new HashSet<>();
        final List<String> removed = new ArrayList<>();
        boolean removeFails;
        @Override public boolean contains(String db, String u) { return pairs.contains(db + "|" + u); }
        @Override public void remove(String db, String u) throws Exception {
            if (removeFails) throw new java.sql.SQLException("[SQLITE_BUSY] The database file is locked (database is locked)", null, 5);
            pairs.remove(db + "|" + u);
            removed.add(db + "|" + u);
        }
    }

    static final long[] STAMP = { 1_790_000_000_000L };
    static FakeMysql mysql;
    static FakeRegistry inventory;
    /** The panel users who have passkeys: for them the deletion asks for one. */
    static final Set<String> withPasskey = new HashSet<>();
    /** The confirmation the fake passkey accepts: the signature of that request, for that session. */
    static String signature(String session) { return "passkey-signature:" + session; }
    /** The held-back jobs, when the test wants a deletion still in progress. */
    static final List<Runnable> held = new ArrayList<>();
    static boolean hold = false;

    static void newWorld(Path folder) {
        mysql = new FakeMysql();
        mysql.folder = folder;
        mysql.database.add("db_shop");
        mysql.host.put("u_shop", new ArrayList<>(List.of("%")));
        mysql.database.add("db_blog");
        mysql.host.put("u_blog", new ArrayList<>(List.of("%", "localhost")));
        mysql.others.put("u_blog", List.of("db_old"));
        inventory = new FakeRegistry();
        inventory.pairs.addAll(List.of("db_shop|u_shop", "db_blog|u_blog", "db_gone|u_gone", "mysql|u_sneaky", "db_x|root"));
        DeleteDatabase.mysql = mysql;
        DeleteDatabase.inventory = inventory;
        DeleteDatabase.passkeyConfirmation = new DeleteDatabase.PasskeyConfirmation() {
            @Override public boolean isNeeded(String u) { return withPasskey.contains(u); }
            @Override public void verify(String session, String u, String request, String credential) throws Exception {
                if (!"passkey-request".equals(request) || !signature(session).equals(credential)) throw new Exception("invalid signature");
            }
        };
        DeleteDatabase.clock = () -> STAMP[0];
        DeleteDatabase.executor = r -> { if (hold) held.add(r); else r.run(); };
    }

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        Path folder = Files.createTempDirectory("delete-db-test");
        try {
            newWorld(folder);
            preview();
            confirmations();
            jobs(folder);
            handler(folder);
        } finally {
            try (var s = Files.walk(folder)) { s.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete()); }
        }
        OUT.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        if (failed > 0) System.exit(1);
    }

    static void preview() {
        OUT.println("\n== Preview: what is lost, and only for the panel's pairs ==");
        DeleteDatabase.Reply r = DeleteDatabase.preview(null, "admin", "db_shop", "u_shop", true);
        check("no session: 401", r.status() == 401);
        check("name with a hyphen: 400", DeleteDatabase.preview("s", "admin", "db-shop", "u_shop", true).status() == 400);
        check("two-letter name: 400", DeleteDatabase.preview("s", "admin", "db", "u_shop", true).status() == 400);
        check("65-character name: 400", DeleteDatabase.preview("s", "admin", "d".repeat(65), "u_shop", true).status() == 400);
        check("user with a quote: 400", DeleteDatabase.preview("s", "admin", "db_shop", "u'shop", true).status() == 400);
        r = DeleteDatabase.preview("s", "admin", "mysql", "u_sneaky", true);
        check("\"mysql\" even if it is in the list: 403 (" + r.body().optString("error") + ")", r.status() == 403
                && r.body().optString("error").equals(I18n.tr("server.dbDelete.systemDb", Map.of("name", "mysql"))) && !r.body().has("message"));
        check("\"MySQL\" and \"information_schema\": 403",
                DeleteDatabase.preview("s", "admin", "MySQL", "u_sneaky", true).status() == 403
                && DeleteDatabase.preview("s", "admin", "information_schema", "u_sneaky", true).status() == 403);
        check("user root even if it is in the list: 403", DeleteDatabase.preview("s", "admin", "db_x", "root", true).status() == 403);
        r = DeleteDatabase.preview("s", "admin", "db_shop", "u_blog", true);
        check("pair not in the list (db_shop with u_blog): 404", r.status() == 404);

        r = DeleteDatabase.preview("s", "admin", "db_shop", "u_shop", true);
        JSONObject c = r.body();
        check("db_shop: 200, exists, 12 tables, \"5,3 MB\": " + c.optString("size"),
                r.status() == 200 && c.getBoolean("exists") && c.getLong("tables") == 12 && "5,3 MB".equals(c.optString("size")));
        check("the account that goes away: u_shop@%", c.getJSONArray("account").toList().equals(List.of("u_shop@%")));
        check("token of 64 hex digits, 300 seconds, passkey not required",
                c.getString("token").matches("[0-9a-f]{64}") && c.getLong("expiresInSeconds") == 300 && !c.getBoolean("needsPasskey"));
        r = DeleteDatabase.preview("s", "admin", "db_blog", "u_blog", true);
        check("u_blog also has privileges on db_old: it says so", r.body().getJSONArray("otherDatabases").toList().equals(List.of("db_old")));
        check("and two accounts: u_blog@% and u_blog@localhost",
                r.body().getJSONArray("account").toList().equals(List.of("u_blog@%", "u_blog@localhost")));
        r = DeleteDatabase.preview("s", "admin", "db_gone", "u_gone", true);
        check("database no longer in MySQL: exists false, no accounts", r.status() == 200
                && !r.body().getBoolean("exists") && r.body().getJSONArray("account").isEmpty());
        mysql.mysqlDown = true;
        r = DeleteDatabase.preview("s", "admin", "db_shop", "u_shop", true);
        check("MySQL not answering: 502 and no token", r.status() == 502 && !r.body().has("token"));
        check("  said by its SQLSTATE, never by MySQL's words (rule r19): " + r.body().optString("error"),
                r.body().optString("error").equals(I18n.tr("server.dbDelete.mysqlError", Map.of("error", "SQLSTATE 08S01")))
                        && !r.body().toString().contains("Communications"));
        mysql.mysqlDown = false;
        withPasskey.add("adminPk");
        check("who has passkeys: needsPasskey",
                DeleteDatabase.preview("s", "adminPk", "db_shop", "u_shop", true).body().getBoolean("needsPasskey"));
        // Security review 01/12/2026, F23: the Host comes with the request, so it never skips the passkey.
        DeleteDatabase.Reply byIp = DeleteDatabase.preview("s", "adminPk", "db_shop", "u_shop", false);
        check("opened with an IP address, who has passkeys: refused (403), not asked for less",
                byIp.status() == 403 && byIp.body().optString("error").equals(I18n.tr("server.dbDelete.passkeyByName"))
                        && !byIp.body().has("token") && !byIp.body().has("needsPasskey"));
        check("opened with an IP address, who has no passkeys: the deletion as before, without one",
                DeleteDatabase.preview("s", "admin", "db_shop", "u_shop", false).status() == 200
                        && !DeleteDatabase.preview("s", "admin", "db_shop", "u_shop", false).body().getBoolean("needsPasskey"));
    }

    static String token(String session, String user, String db, String u) {
        return DeleteDatabase.preview(session, user, db, u, true).body().getString("token");
    }

    static void confirmations() throws Exception {
        OUT.println("\n== Confirmation: token, typed name, attempts, expiry ==");
        hold = true;  // nothing must start here: the held-back jobs are counted
        String t = token("sA", "admin", "db_shop", "u_shop");
        DeleteDatabase.Reply r = DeleteDatabase.delete("sB", "admin", "db_shop", "u_shop", t, "db_shop", "", "", true);
        check("token of another session: 403", r.status() == 403);
        r = DeleteDatabase.delete("sA", "admin", "db_blog", "u_blog", t, "db_blog", "", "", true);
        check("token of another database: 403", r.status() == 403);
        check("made-up or missing token: 410",
                DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", "0".repeat(64), "db_shop", "", "", true).status() == 410
                && DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", null, "db_shop", "", "", true).status() == 410);
        r = DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "DB_SHOP", "", "", true);
        check("name with the wrong capitals: 400, 2 attempts left", r.status() == 400
                && r.body().optString("error").contains(I18n.tr("server.dbDelete.attemptsLeft", Map.of("n", 2))));
        r = DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "db_shop ", "", "", true);
        check("name with a trailing space: 400, 1 attempt left", r.status() == 400
                && r.body().optString("error").contains(I18n.tr("server.dbDelete.attemptsLeft", Map.of("n", 1))));
        r = DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "db_blog", "", "", true);
        check("third wrong one: 403, the confirmation is no longer valid", r.status() == 403);
        check("and after that, not even with the right name: 410",
                DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "db_shop", "", "", true).status() == 410);

        t = token("sA", "admin", "db_shop", "u_shop");
        STAMP[0] += DeleteDatabase.CONFIRM_TIMEOUT_MS + 1;
        check("after five minutes the confirmation has expired: 410",
                DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "db_shop", "", "", true).status() == 410);

        OUT.println("\n== Confirmation with the passkey: request, signature, session ==");
        t = token("sA", "adminPk", "db_shop", "u_shop");
        check("without the passkey signature: 400", DeleteDatabase.delete("sA", "adminPk", "db_shop", "u_shop", t, "db_shop", "", "", true).status() == 400);
        r = DeleteDatabase.delete("sA", "adminPk", "db_shop", "u_shop", t, "db_shop", "passkey-request", signature("sB"), true);
        check("the signature made for another session: 400 (" + r.body().optString("error") + ")", r.status() == 400
                && r.body().optString("error").startsWith(I18n.tr("server.dbDelete.badPasskey")));
        r = DeleteDatabase.delete("sA", "adminPk", "db_shop", "u_shop", t, "db_shop", "passkey-request", signature("sA"), true);
        check("the right signature at the third attempt: 202, job started", r.status() == 202 && held.size() == 1);
        held.remove(0).run();
        mysql.database.add("db_shop");
        mysql.host.put("u_shop", new ArrayList<>(List.of("%")));
        inventory.pairs.add("db_shop|u_shop");
        t = token("sA", "adminPk", "db_shop", "u_shop");
        r = DeleteDatabase.delete("sA", "adminPk", "db_shop", "u_shop", t, "db_shop_x", "passkey-request", signature("sA"), true);
        check("with the right passkey but the wrong name: 400, the name is checked anyway", r.status() == 400);
        STAMP[0] += DeleteDatabase.CONFIRM_TIMEOUT_MS + 1;

        OUT.println("\n== One at a time, confirmations counted ==");
        t = token("sA", "admin", "db_shop", "u_shop");
        check("first start: 202", DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "db_shop", "", "", true).status() == 202);
        String t2 = token("sA", "admin", "db_shop", "u_shop");
        r = DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t2, "db_shop", "", "", true);
        check("while it runs, a second deletion of the same database: 409", r.status() == 409);
        check("and the used token is no longer valid: 410",
                DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "db_shop", "", "", true).status() == 410);
        held.remove(0).run();
        check("once the job is done, nothing is left in the queue", held.isEmpty());
        mysql.database.add("db_shop");
        mysql.host.put("u_shop", new ArrayList<>(List.of("%")));
        inventory.pairs.add("db_shop|u_shop");

        String first = token("sA", "admin", "db_shop", "u_shop");
        for (int i = 0; i < DeleteDatabase.MAX_CONFIRMATIONS + 20; i++) {
            STAMP[0] += 1;
            token("sA", "admin", "db_shop", "u_shop");
        }
        check("beyond " + DeleteDatabase.MAX_CONFIRMATIONS + " open confirmations the oldest goes away: 410",
                DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", first, "db_shop", "", "", true).status() == 410);
        STAMP[0] += DeleteDatabase.CONFIRM_TIMEOUT_MS + 1;
        hold = false;
    }

    static void jobs(Path folder) throws Exception {
        OUT.println("\n== The job: first the copy, then the deletion, then the list ==");
        mysql.authLog.clear();
        String t = token("sA", "admin", "db_shop", "u_shop");
        DeleteDatabase.Reply r = DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "db_shop", "", "", true);
        String id = r.body().getString("job");
        JSONObject l = DeleteDatabase.status("sA", id).body();
        check("order: copy, then deletion with the hosts of u_shop: " + mysql.authLog,
                mysql.authLog.equals(List.of("copy:db_shop", "delete:db_shop:u_shop:[%]")));
        check("succeeded, the list row removed", l.getBoolean("finished") && l.getBoolean("succeeded")
                && inventory.removed.contains("db_shop|u_shop") && !inventory.contains("db_shop", "u_shop"));
        check("the message says where the copy is: " + l.getString("message"),
                l.getString("message").contains(I18n.tr("server.dbDelete.copyIn", Map.of("file", "db_shop-before-deletion-20260101T000000Z.sql"))));
        check("the token is not valid a second time: 410",
                DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "db_shop", "", "", true).status() == 410);
        check("only the session that started it sees the state (sB: 404)", DeleteDatabase.status("sB", id).status() == 404);
        check("an unknown job: 404", DeleteDatabase.status("sA", "f".repeat(64)).status() == 404);
        check("a request with the pair that is no longer there: 404", DeleteDatabase.preview("sA", "admin", "db_shop", "u_shop", true).status() == 404);

        OUT.println("\n== Copy failed: nothing is deleted ==");
        mysql.authLog.clear();
        mysql.copyFails = true;
        t = token("sA", "admin", "db_blog", "u_blog");
        id = DeleteDatabase.delete("sA", "admin", "db_blog", "u_blog", t, "db_blog", "", "", true).body().getString("job");
        l = DeleteDatabase.status("sA", id).body();
        check("only the copy attempt, no DROP: " + mysql.authLog, mysql.authLog.equals(List.of("copy:db_blog")));
        check("finished, failed, and it says so: " + l.getString("message"), l.getBoolean("finished") && !l.getBoolean("succeeded")
                && l.getString("message").equals(I18n.tr("server.dbDelete.copyFailed", Map.of("error", "IOException"))));
        check("database and list row are still there", mysql.database.contains("db_blog") && inventory.contains("db_blog", "u_blog"));
        mysql.copyFails = false;

        OUT.println("\n== Without a copy, by choice ==");
        mysql.authLog.clear();
        t = token("sA", "admin", "db_blog", "u_blog");
        id = DeleteDatabase.delete("sA", "admin", "db_blog", "u_blog", t, "db_blog", "", "", false).body().getString("job");
        l = DeleteDatabase.status("sA", id).body();
        check("no copy, DROP for both hosts: " + mysql.authLog,
                mysql.authLog.equals(List.of("delete:db_blog:u_blog:[%, localhost]")));
        check("succeeded, \"" + I18n.tr("server.dbDelete.noCopy") + "\"", l.getBoolean("succeeded")
                && l.getString("message").endsWith(I18n.tr("server.dbDelete.noCopy")));

        OUT.println("\n== Database already gone from MySQL ==");
        mysql.authLog.clear();
        t = token("sA", "admin", "db_gone", "u_gone");
        id = DeleteDatabase.delete("sA", "admin", "db_gone", "u_gone", t, "db_gone", "", "", true).body().getString("job");
        l = DeleteDatabase.status("sA", id).body();
        check("nothing to copy, removed anyway: " + mysql.authLog,
                mysql.authLog.equals(List.of("delete:db_gone:u_gone:[]")) && l.getBoolean("succeeded")
                && l.getString("message").contains(I18n.tr("server.dbDelete.nothingToCopy")));

        OUT.println("\n== DROP failed: the row stays, and so does the copy ==");
        mysql.database.add("db_shop");
        mysql.host.put("u_shop", new ArrayList<>(List.of("%")));
        inventory.pairs.add("db_shop|u_shop");
        mysql.deleteFails = true;
        t = token("sA", "admin", "db_shop", "u_shop");
        id = DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "db_shop", "", "", true).body().getString("job");
        l = DeleteDatabase.status("sA", id).body();
        check("failed, the row is still in the list", !l.getBoolean("succeeded") && inventory.contains("db_shop", "u_shop"));
        check("and it says the copy made before is still there: " + l.getString("message"),
                l.getString("message").startsWith(prefix("server.dbDelete.failed"))
                && l.getString("message").contains(prefix("server.dbDelete.copyKept")));
        check("  MySQL's failure said by its number and SQLSTATE, never by its words (rule r19)",
                l.getString("message").startsWith(I18n.tr("server.dbDelete.failed", Map.of("error", "MySQL error 1045, SQLSTATE 28000")))
                        && !l.getString("message").contains("Access denied"));
        mysql.deleteFails = false;

        OUT.println("\n== Panel list not writable ==");
        inventory.removeFails = true;
        t = token("sA", "admin", "db_shop", "u_shop");
        id = DeleteDatabase.delete("sA", "admin", "db_shop", "u_shop", t, "db_shop", "", "", false).body().getString("job");
        l = DeleteDatabase.status("sA", id).body();
        check("database and user deleted, and it says the row was left: " + l.getString("message"),
                l.getBoolean("succeeded") && l.getString("message").contains(I18n.tr("server.dbDelete.rowLeft", Map.of("error", "SQLException")))
                        && !l.getString("message").contains("locked"));
        inventory.removeFails = false;
        inventory.pairs.remove("db_shop|u_shop");

        OUT.println("\n== Finished jobs are forgotten after half an hour ==");
        check("right away: the state is there", DeleteDatabase.status("sA", id).status() == 200);
        STAMP[0] += DeleteDatabase.KEEP_JOBS_MS + 1;
        DeleteDatabase.preview("sA", "admin", "db_blog", "u_blog", true);
        check("after half an hour: 404", DeleteDatabase.status("sA", id).status() == 404);
    }

    static void handler(Path folder) throws Exception {
        OUT.println("\n== The real /delete_mysql_user handler ==");
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        FakeExchange.cookie = prefix + "=" + sid;
        String csrf = Main.sessionsManager.getCsrfToken(sid);

        newWorld(folder);
        FakeExchange.auditTable();
        DeleteMysqlUser h = new DeleteMysqlUser();
        FakeExchange s;

        String oldBody = new JSONObject().put("database", "db_shop").put("username", "u_shop").toString();
        s = FakeExchange.run(h, new FakeExchange("POST", "/delete_mysql_user", oldBody).withToken(csrf));
        check("no session: 401", s.status == 401);
        s = post(h, new JSONObject().put("action", "preview").put("database", "db_shop").put("username", "u_shop"), "wrong");
        check("wrong CSRF token: 403", refused(s, 403, I18n.tr("server.common.invalidToken")));
        s = FakeExchange.run(h, new FakeExchange("POST", "/delete_mysql_user", new JSONObject().put("action", "preview")
                .put("database", "db_shop").put("username", "u_shop").put("csrf_token", csrf).toString()).withCookie());
        check("the token in the body as before 06/12/2026: 403", refused(s, 403, I18n.tr("server.common.invalidToken")));
        s = post(h, new JSONObject(oldBody), csrf);
        check("the old request (without \"action\"): 400, and no DROP", refused(s, 400, I18n.tr("server.common.unknownRequest"))
                && mysql.authLog.isEmpty() && mysql.database.contains("db_shop"));
        s = FakeExchange.run(h, new FakeExchange("PUT", "/delete_mysql_user", "{}").withCookie().withToken(csrf));
        check("PUT: 405 with Allow", refused(s, 405, I18n.tr("server.common.methodNotAllowed"))
                && "GET, POST".equals(s.responseHeaders.getFirst("Allow")));
        s = FakeExchange.run(h, new FakeExchange("POST", "/delete_mysql_user", "x".repeat(17000)).withCookie().withToken(csrf));
        check("body too large: 413", refused(s, 413, I18n.tr("server.common.tooLarge")));
        s = FakeExchange.run(h, new FakeExchange("POST", "/delete_mysql_user", "{not json").withCookie().withToken(csrf));
        check("body that is not JSON: 400", refused(s, 400, I18n.tr("server.common.badRequest")));
        check("GET without a job, or with a job that is not hexadecimal: 400",
                refused(FakeExchange.run(h, new FakeExchange("GET", "/delete_mysql_user", null).withCookie()), 400, I18n.tr("server.db.noJob"))
                && refused(FakeExchange.run(h, new FakeExchange("GET", "/delete_mysql_user?job=../x", null).withCookie()), 400, I18n.tr("server.db.noJob"))
                && refused(FakeExchange.run(h, new FakeExchange("GET", "/delete_mysql_user?job=" + "A".repeat(64), null).withCookie()), 400, I18n.tr("server.db.noJob")));

        s = post(h, new JSONObject().put("action", "preview").put("database", "mysql").put("username", "u_sneaky"), csrf);
        check("preview of \"mysql\": 403 from the handler too", refused(s, 403, I18n.tr("server.dbDelete.systemDb", Map.of("name", "mysql"))));

        s = post(h, new JSONObject().put("action", "preview").put("database", "db_shop").put("username", "u_shop"), csrf);
        JSONObject a = s.json();
        // One CSRF token per session, for as long as it lives (r14), in the header: no answer carries it (until
        // 06/12/2026 the preview gave it back in the body, the same one).
        check("preview: 200, JSON with its charset, no-store, a confirmation, and no CSRF token in it", s.status == 200
                && "no-store".equals(s.responseHeaders.getFirst("Cache-Control"))
                && "application/json; charset=utf-8".equals(s.responseHeaders.getFirst("Content-Type"))
                && a.optString("token").matches("[0-9a-f]{64}") && !a.has("csrf_token"));
        check("  a preview writes no line", FakeExchange.audit("MYSQL_DB_DELETION_STARTED").isEmpty());

        s = post(h, new JSONObject().put("action", "delete").put("database", "db_shop").put("username", "u_shop")
                .put("token", a.getString("token")).put("typed", "db_shoq").put("copy", true), csrf);
        check("wrong name: 400, no CSRF token in it, no line", s.status == 400 && !s.json().has("csrf_token")
                && !s.json().optBoolean("success", true) && FakeExchange.audit("MYSQL_DB_DELETION_STARTED").isEmpty());
        s = post(h, new JSONObject().put("action", "delete").put("database", "db_shop").put("username", "u_shop")
                .put("token", a.getString("token")).put("typed", "db_shop").put("copy", "no"), csrf);
        JSONObject e = s.json();
        check("right name: 202 with the job", s.status == 202 && e.optString("job").matches("[0-9a-f]{64}"));
        check("\"copy\" that is not true/false counts as true: the copy is there", mysql.authLog.contains("copy:db_shop"));
        List<String> started = FakeExchange.audit("MYSQL_DB_DELETION_STARTED");
        check("  one line in the audit log: who, which pair, the copy, from where (rule r22): " + started, started.size() == 1
                && started.get(0).equals("admin|database=db_shop user=u_shop copy=true|" + FakeExchange.IP));
        s = FakeExchange.run(h, new FakeExchange("GET", "/delete_mysql_user?job=" + e.getString("job"), null).withCookie());
        check("GET of the state: finished and succeeded", s.status == 200 && s.json().getBoolean("finished") && s.json().getBoolean("succeeded"));
        String sid2 = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        FakeExchange other = new FakeExchange("GET", "/delete_mysql_user?job=" + e.getString("job"), null);
        other.requestHeaders.add("Cookie", prefix + "=" + sid2);
        check("the same state from another session: 404", FakeExchange.run(h, other).status == 404);
    }

    static FakeExchange post(DeleteMysqlUser h, JSONObject body, String token) throws Exception {
        return FakeExchange.run(h, new FakeExchange("POST", "/delete_mysql_user", body.toString()).withCookie().withToken(token));
    }

    /** A refusal in the pages' shape: the status and {"success": false, "error": the text}. */
    static boolean refused(FakeExchange s, int status, String text) {
        JSONObject j = s.json();
        return s.status == status && j.length() == 2 && !j.optBoolean("success", true) && text.equals(j.optString("error"));
    }
}
