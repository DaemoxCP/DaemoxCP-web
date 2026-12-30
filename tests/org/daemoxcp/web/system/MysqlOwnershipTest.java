package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.db.MysqlLocal;
import org.daemoxcp.web.handlers.mysql.CreateMysqlUserDatabase;
import org.daemoxcp.web.handlers.sql.SqlExportStart;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.webserver.Access;
import org.daemoxcp.web.webserver.Routes;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What of MySQL's the panel may take as its own, and how far a site's grant reaches (security review 01/12/2026,
 * F5/F72/F84, F9/F77, F42, F43, F51).
 *
 * <ol>
 *   <li>The names: MySQL's own databases in any case of letters, and a database's name as a grant reads it ({@code _}
 *       and {@code %} are wildcards there).</li>
 *   <li>The routes: the MySQL page's process list and slow log need databases.manage, not the viewer's services.view,
 *       with the action repeated or encoded too.</li>
 *   <li>The real MySQL of the VM, as root (PANEL_SECRETS = the panel's secrets file, copied here: the test never
 *       writes the real one):
 *     <ul>
 *       <li>the creation refuses a system database, a user that exists at any host, a database the panel did not
 *           make, and grants a name with _ on that database only, not on the ones its pattern matches;</li>
 *       <li>SiteMysqlHost.ofPair: the account of a pair is the one granted on its database, two granted ones are
 *           refused;</li>
 *       <li>the SQL export refuses MySQL's own databases and those not in the panel's list (the dump is made as
 *           root);</li>
 *       <li>the startup migration: an old grant with a wildcard becomes the grant on that database only, once.</li>
 *     </ul></li>
 *   <li>The sources: the password change, the deletion and Debezium's user use the same names and hosts.</li>
 *   <li>At the start (05/12/2026): the startup checks of SiteUserGrants wait for the work part's first start before
 *       they read the panel's MySQL users, which live in the work part's database. They ran before it and found no
 *       user: the migration of point 3 never ran on a separated panel. awaitFirstStart waits its time where
 *       awaitStarted returns at once, and with the users moved and no work part nothing is read as "no user".</li>
 * </ol>
 * Everything it makes in MySQL starts with "mot" and is dropped at the end, even after a failure.
 *
 * Run it from an empty directory with a "database/" directory inside (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlOwnershipTest)
 */
public class MysqlOwnershipTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final List<String> USERS = List.of("mot_hand", "mot_u1", "mot_u2", "mot_two", "mot_one", "mot_old", "mot_plain", "mot_dup", "mot_sys");
    static final List<String> DATABASES = List.of("mot_foreign", "mot_a_1", "motxax1", "mot_t_2", "mot_n_3", "mot_o_1", "motxoy1", "motplain", "mot_d_4", "MOT_FOREIGN");

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        // The accounts' certificates in a folder of the test's own, with no CA: the accounts it makes get TLS alone, and
        // nothing is written in MySQL's real folder or its CRL (MYSQL-ACCOUNT-CERTS.md).
        MysqlSslDir.dir = java.nio.file.Files.createTempDirectory("ssl-of-the-test");
        names();
        routes();
        realMysql();
        sources();
        atStart();
        OUT.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void names() {
        OUT.println("== 1. The names ==");
        for (String db : List.of("mysql", "MySQL", "SYS", "Performance_Schema", "INFORMATION_SCHEMA"))
            check("a system database: " + db, SiteMysqlHost.systemDatabase(db));
        for (String db : List.of("mysqlx", "sys_app", "my_ql", "shop"))
            check("  not one: " + db, !SiteMysqlHost.systemDatabase(db));
        check("a grant's name: _ and % escaped (shop_1 -> " + SiteMysqlHost.grantName("shop_1") + ")",
                SiteMysqlHost.grantName("shop_1").equals("shop\\_1") && SiteMysqlHost.grantName("a%b").equals("a\\%b"));
        check("  a backslash doubled first, a plain name as it is",
                SiteMysqlHost.grantName("a\\_b").equals("a\\\\\\_b") && SiteMysqlHost.grantName("shop").equals("shop"));
    }

    static String permission(Access a, String uri) throws Exception {
        Method m = Access.class.getDeclaredMethod("permissionFor", com.sun.net.httpserver.HttpExchange.class);
        m.setAccessible(true);
        return (String) m.invoke(a, new FakeExchange("GET", uri, null));
    }

    static void routes() throws Exception {
        OUT.println("\n== 2. The MySQL page's process list and slow log ==");
        Access a = Routes.all().stream().filter(r -> r.path().equals("/mysql_config_api")).findFirst().orElseThrow().access();
        check("the viewer has services.view, not databases.manage", AuthStore.permissionsOf("viewer").contains("services.view")
                && !AuthStore.permissionsOf("viewer").contains("databases.manage"));
        check("?action=info: services.view", "services.view".equals(permission(a, "/mysql_config_api?action=info")));
        check("?action=validate_mycnf: services.view", "services.view".equals(permission(a, "/mysql_config_api?action=validate_mycnf")));
        check("?action=processlist: databases.manage", "databases.manage".equals(permission(a, "/mysql_config_api?action=processlist")));
        check("?action=slow_log: databases.manage", "databases.manage".equals(permission(a, "/mysql_config_api?action=slow_log")));
        check("  the action after another (the handler reads the last): databases.manage",
                "databases.manage".equals(permission(a, "/mysql_config_api?action=info&action=processlist")));
        check("  before another: databases.manage too",
                "databases.manage".equals(permission(a, "/mysql_config_api?action=slow_log&action=info")));
        check("  its letters encoded: databases.manage",
                "databases.manage".equals(permission(a, "/mysql_config_api?action=process%6Cist")));
        check("  an encoded & and = (the handler splits the decoded query): databases.manage",
                "databases.manage".equals(permission(a, "/mysql_config_api?action=info%26action%3Dprocesslist")));
        check("  an encoded name of the parameter: databases.manage",
                "databases.manage".equals(permission(a, "/mysql_config_api?x=1&%61ction=slow_log")));
        Access other = Routes.all().stream().filter(r -> r.path().equals("/php_config_api")).findFirst().orElseThrow().access();
        check("another route with the same action names keeps its read permission",
                "services.view".equals(permission(other, "/php_config_api?action=processlist")));
    }

    static String one(Connection c, String sql, String... params) throws Exception {
        try (PreparedStatement q = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) q.setString(i + 1, params[i]);
            try (ResultSet rs = q.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
        }
    }

    static List<String> all(Connection c, String sql, String... params) throws Exception {
        List<String> out = new ArrayList<>();
        try (PreparedStatement q = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) q.setString(i + 1, params[i]);
            try (ResultSet rs = q.executeQuery()) { while (rs.next()) out.add(rs.getString(1)); }
        }
        return out;
    }

    static void exec(Connection c, String... sql) throws Exception {
        try (Statement st = c.createStatement()) { for (String s : sql) st.execute(s); }
    }

    static String csrf, sid;

    static FakeExchange create(String db, String user) throws Exception {
        return FakeExchange.run(new CreateMysqlUserDatabase(), new FakeExchange("POST", "/insert_mysql_user_db",
                new JSONObject().put("databaseName", db).put("username", user).put("password", "Test1234!")
                        .put("description", "").toString()).withCookie().withToken(csrf));
    }

    static FakeExchange changePassword(String db, String user, String password) throws Exception {
        return FakeExchange.run(new org.daemoxcp.web.handlers.mysql.ChangeMysqlUserPassword(), new FakeExchange("POST", "/change_mysql_user",
                new JSONObject().put("database", db).put("username", user).put("newPassword", password).toString()).withCookie().withToken(csrf));
    }

    /** A refusal in the pages' shape: the status and {"success": false, "error": the text}. */
    static boolean refused(FakeExchange s, int status, String text) {
        JSONObject j;
        try { j = s.json(); } catch (org.json.JSONException e) { return false; }
        return s.status == status && j.length() == 2 && !j.optBoolean("success", true) && text.equals(j.optString("error"));
    }

    static FakeExchange export(String db) throws Exception {
        return FakeExchange.run(new SqlExportStart(), new FakeExchange("POST", "/sql_export_start",
                new JSONObject().put("database", db).toString()).withCookie().withToken(csrf));
    }

    /** Why the last getsInto said no: printed with the check that expected a yes. */
    static String lastRefusal = "";

    /** Whether this account gets into this database, over MySQL's socket. */
    static boolean getsInto(String user, String db) {
        try (Connection c = MysqlLocal.connect(user, "Test1234!", db)) {
            lastRefusal = "";
            return db.equals(one(c, "SELECT DATABASE()"));
        } catch (Exception e) {
            lastRefusal = String.valueOf(e.getMessage());
            return false;
        }
    }

    static void realMysql() throws Exception {
        OUT.println("\n== 3. The real MySQL ==");
        String secrets = System.getenv("PANEL_SECRETS");
        if (secrets == null || secrets.isEmpty()) {
            OUT.println("  (no PANEL_SECRETS: the real MySQL is checked on the VM)");
            return;
        }
        // A copy of the secrets file where the panel looks for it ("config/"): whatever the panel writes stays here.
        Path config = Path.of("config");
        Files.createDirectories(config, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.copy(Path.of(secrets), config.resolve("panel-secrets.properties"), StandardCopyOption.REPLACE_EXISTING);
        Files.setPosixFilePermissions(config.resolve("panel-secrets.properties"), PosixFilePermissions.fromString("rw-------"));
        String rootPw = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        check("root's password read from the copy of the panel's secrets", !rootPw.isEmpty());

        PrintStream out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.sessionsManager = new WebSessions();
        sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(out);
        FakeExchange.cookie = prefix + "=" + sid;
        csrf = Main.sessionsManager.getCsrfToken(sid);
        FakeExchange.auditTable();

        try (Connection root = MysqlLocal.root(rootPw, "")) {
            cleanUp(root);
            try {
                creation(root);
                pairs(root);
                exports();
                migration(root);
            } finally {
                cleanUp(root);
                check("everything made here is gone from MySQL",
                        all(root, "SELECT User FROM mysql.user WHERE User LIKE 'mot\\_%'").isEmpty()
                                && all(root, "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME LIKE 'mot%'").isEmpty());
            }
        }
    }

    static void cleanUp(Connection root) throws Exception {
        for (String u : USERS) exec(root, "DROP USER IF EXISTS `" + u + "`@'localhost'", "DROP USER IF EXISTS `" + u + "`@'%'");
        for (String d : DATABASES) exec(root, "DROP DATABASE IF EXISTS `" + d + "`");
    }

    static void creation(Connection root) throws Exception {
        OUT.println("-- the creation --");
        for (String db : List.of("mysql", "MySQL", "sys", "Performance_Schema")) {
            FakeExchange s = create(db, "mot_sys");
            check("a system database (" + db + "): 403 with the message", refused(s, 403, I18n.tr("server.db.systemDatabase", Map.of("name", db))));
        }
        check("  and no account made", all(root, "SELECT Host FROM mysql.user WHERE User = 'mot_sys'").isEmpty());

        exec(root, "CREATE USER 'mot_hand'@'%' IDENTIFIED BY 'Hand-Made-9'");
        FakeExchange s = create("mot_n_3", "mot_hand");
        check("a user made by hand at '%': 409, not a second account at 'localhost' beside it",
                refused(s, 409, I18n.tr("server.db.userExists", Map.of("name", "mot_hand")))
                && all(root, "SELECT Host FROM mysql.user WHERE User = 'mot_hand'").equals(List.of("%")));
        check("  nor its database, nor a line in the panel's list", one(root,
                "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = 'mot_n_3'") == null
                && Main.dbManager.mysqlUserOfDatabase("mot_n_3") == null);

        exec(root, "CREATE DATABASE `mot_foreign`", "CREATE TABLE `mot_foreign`.t (v INT)", "INSERT INTO `mot_foreign`.t VALUES (42)");
        s = create("mot_foreign", "mot_u2");
        check("a database the panel did not make: 409, not taken over",
                refused(s, 409, I18n.tr("server.db.databaseExists", Map.of("name", "mot_foreign"))));
        check("  no account made, no grant on it, not in the panel's list",
                all(root, "SELECT Host FROM mysql.user WHERE User = 'mot_u2'").isEmpty()
                        && all(root, "SELECT User FROM mysql.db WHERE Db IN ('mot_foreign', 'mot\\\\_foreign')").isEmpty()
                        && Main.dbManager.mysqlUserOfDatabase("mot_foreign") == null);
        s = create("MOT_FOREIGN", "mot_u2");
        check("  in other letters too (" + s.status + ")", s.status == 409 || s.status == 400);

        int refusedLines = FakeExchange.audit("MYSQL_DB_CREATED").size();
        check("  none of the refusals wrote a line", refusedLines == 0);
        exec(root, "CREATE DATABASE `motxax1`");
        s = FakeExchange.run(new CreateMysqlUserDatabase(), new FakeExchange("POST", "/insert_mysql_user_db",
                new JSONObject().put("databaseName", "mot_a_1").put("username", "mot_u1").put("password", "Test1234!")
                        .put("remote", "yes").toString()).withCookie().withToken(csrf));
        check("the switch \"from outside\" as text: refused, never read as yes or no (rule r4)",
                refused(s, 400, I18n.tr("server.common.missingData")) && all(root, "SELECT Host FROM mysql.user WHERE User = 'mot_u1'").isEmpty());
        s = FakeExchange.run(new CreateMysqlUserDatabase(), new FakeExchange("POST", "/insert_mysql_user_db",
                new JSONObject().put("databaseName", "mot_a_1").put("username", "mot_u1").put("password", "Test1234!")
                        .put("csrf_token", csrf).toString()).withCookie());
        check("the token in the body as before 06/12/2026: 403, nothing made", refused(s, 403, I18n.tr("server.common.invalidToken"))
                && all(root, "SELECT Host FROM mysql.user WHERE User = 'mot_u1'").isEmpty());
        s = create("mot_a_1", "mot_u1");
        check("a new database with _ in its name: created, 200: " + s.text(), s.status == 200 && s.json().optBoolean("success")
                && I18n.tr("server.db.created").equals(s.json().optString("message")));
        List<String> made = FakeExchange.audit("MYSQL_DB_CREATED");
        check("  one line in the audit log: who, which database, which user, which host (rule r22): " + made, made.size() == 1
                && made.get(0).equals("admin|database=mot_a_1 user=mot_u1 host=localhost site=none|" + FakeExchange.IP));
        List<String> grants = all(root, "SELECT Db FROM mysql.db WHERE User = 'mot_u1' AND Host = 'localhost'");
        check("  its grant names that database only (mysql.db: " + grants + ")", grants.equals(List.of("mot\\_a\\_1")));
        exec(root, "ALTER USER 'mot_u1'@'localhost' REQUIRE NONE");
        check("  the account gets into its database", getsInto("mot_u1", "mot_a_1"));
        check("  and not into motxax1, which the pattern mot_a_1 matches", !getsInto("mot_u1", "motxax1"));

        s = create("mot_d_4", "mot_u1");
        check("the same user again, for another database: 409 (it exists)", s.status == 409);
        s = create("mot_a_1", "mot_dup");
        check("a database of the panel's list asked again: not refused as someone else's (" + s.status + ")",
                !refused(s, 409, I18n.tr("server.db.databaseExists", Map.of("name", "mot_a_1"))));
        exec(root, "DROP USER IF EXISTS 'mot_dup'@'localhost'");

        OUT.println("-- the list and the switch \"from outside\" --");
        FakeExchange l = list();
        JSONObject row = row(l, "mot_a_1", "mot_u1");
        check("the list: 200, JSON with its charset, never kept, mot_a_1 of mot_u1 on this machine only (" + row + ")", l.status == 200
                && "application/json; charset=utf-8".equals(l.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(l.responseHeaders.getFirst("Cache-Control"))
                && row != null && "mot_u1".equals(row.optString("user")) && "localhost".equals(row.optString("host")) && !row.optBoolean("open", true));
        l = FakeExchange.run(new org.daemoxcp.web.handlers.mysql.ListMysqlUsersDatabases(), new FakeExchange("POST", "/get_mysql_user_db_list", "{}").withCookie().withToken(csrf));
        check("  another method: 405 with the method allowed", refused(l, 405, I18n.tr("server.common.methodNotAllowed"))
                && "GET".equals(l.responseHeaders.getFirst("Allow")));
        s = remote("mot_a_1", "mot_u1", "yes");
        check("the switch as text: refused (rule r4), the account where it was", refused(s, 400, I18n.tr("server.common.missingData"))
                && all(root, "SELECT Host FROM mysql.user WHERE User = 'mot_u1'").equals(List.of("localhost")));
        s = FakeExchange.run(new org.daemoxcp.web.handlers.mysql.MysqlUserRemote(), new FakeExchange("POST", "/mysql_user_remote",
                new JSONObject().put("database", "mot_a_1").put("username", "mot_u1").put("open", true).put("csrf_token", csrf).toString()).withCookie());
        check("  the token in the body as before 06/12/2026: 403, the account where it was", refused(s, 403, I18n.tr("server.common.invalidToken"))
                && all(root, "SELECT Host FROM mysql.user WHERE User = 'mot_u1'").equals(List.of("localhost")));
        s = remote("mot_foreign", "mot_u1", true);
        check("  a pair not in the panel's list: 404, MySQL not touched", refused(s, 404, I18n.tr("server.db.notPanelUser"))
                && all(root, "SELECT Host FROM mysql.user WHERE User = 'mot_u1'").equals(List.of("localhost")));
        check("  no line for the refusals", FakeExchange.audit("MYSQL_USER_OPEN").isEmpty());
        s = remote("mot_a_1", "mot_u1", true);
        check("open from outside: 200, the account moved to '%'", s.status == 200 && s.json().optBoolean("success")
                && "%".equals(s.json().optString("host")) && all(root, "SELECT Host FROM mysql.user WHERE User = 'mot_u1'").equals(List.of("%")));
        List<String> opened = FakeExchange.audit("MYSQL_USER_OPEN");
        check("  one line in the audit log: who, which pair, the host (rule r22): " + opened, opened.size() == 1
                && opened.get(0).equals("admin|database=mot_a_1 user=mot_u1 host=%|" + FakeExchange.IP));
        row = row(list(), "mot_a_1", "mot_u1");
        check("  and the list says so (" + row + ")", row != null && "%".equals(row.optString("host")) && row.optBoolean("open"));
        s = remote("mot_a_1", "mot_u1", true);
        check("  asked again: 200, nothing changed, no second line", s.status == 200 && FakeExchange.audit("MYSQL_USER_OPEN").size() == 1);
        s = remote("mot_a_1", "mot_u1", false);
        List<String> closed = FakeExchange.audit("MYSQL_USER_LOCAL");
        check("back to this machine only: 200, at 'localhost', its line", s.status == 200 && "localhost".equals(s.json().optString("host"))
                && all(root, "SELECT Host FROM mysql.user WHERE User = 'mot_u1'").equals(List.of("localhost"))
                && closed.equals(List.of("admin|database=mot_a_1 user=mot_u1 host=localhost|" + FakeExchange.IP)));
    }

    static FakeExchange list() throws Exception {
        return FakeExchange.run(new org.daemoxcp.web.handlers.mysql.ListMysqlUsersDatabases(),
                new FakeExchange("GET", "/get_mysql_user_db_list", null).withCookie());
    }

    /**
     * The list's row of this database and this user, or null. By both: the list has a row for each pair, newest first,
     * and mot_a_1 has two (mot_u1's, then mot_dup's, made later and left in the panel's list when its account is
     * dropped by hand), so a row looked for by its database alone was mot_dup's whenever the two were made in two
     * different seconds (the closing round of VHOST-OVERHAUL.md stage 7, 12/12/2026).
     */
    static JSONObject row(FakeExchange list, String database, String user) {
        if (list.status != 200) return null;
        org.json.JSONArray a = new org.json.JSONArray(list.text());
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            if (database.equals(o.optString("database")) && user.equals(o.optString("user"))) return o;
        }
        return null;
    }

    static FakeExchange remote(String db, String user, Object open) throws Exception {
        return FakeExchange.run(new org.daemoxcp.web.handlers.mysql.MysqlUserRemote(), new FakeExchange("POST", "/mysql_user_remote",
                new JSONObject().put("database", db).put("username", user).put("open", open).toString()).withCookie().withToken(csrf));
    }

    static void pairs(Connection root) throws Exception {
        OUT.println("-- the account of a pair (password change, deletion) --");
        exec(root, "CREATE DATABASE `mot_t_2`",
                "CREATE USER 'mot_one'@'localhost' IDENTIFIED BY 'Test1234!'", "CREATE USER 'mot_one'@'%' IDENTIFIED BY 'Other-Pw-77'",
                "GRANT ALL PRIVILEGES ON `mot\\_t\\_2`.* TO 'mot_one'@'%'");
        check("two accounts of that name, one granted on the database: that one (" + SiteMysqlHost.ofPair(root, "mot_one", "mot_t_2") + ")",
                "%".equals(SiteMysqlHost.ofPair(root, "mot_one", "mot_t_2")));
        exec(root, "REVOKE ALL PRIVILEGES ON `mot\\_t\\_2`.* FROM 'mot_one'@'%'", "GRANT ALL PRIVILEGES ON `mot_t_2`.* TO 'mot_one'@'localhost'");
        check("  granted the old way (the name as a pattern): found too (" + SiteMysqlHost.ofPair(root, "mot_one", "mot_t_2") + ")",
                "localhost".equals(SiteMysqlHost.ofPair(root, "mot_one", "mot_t_2")));
        exec(root, "CREATE USER 'mot_two'@'localhost' IDENTIFIED BY 'Test1234!'", "CREATE USER 'mot_two'@'%' IDENTIFIED BY 'Test1234!'",
                "GRANT ALL PRIVILEGES ON `mot\\_t\\_2`.* TO 'mot_two'@'localhost'", "GRANT SELECT ON `mot\\_t\\_2`.* TO 'mot_two'@'%'");
        String two;
        try {
            two = "chose " + SiteMysqlHost.ofPair(root, "mot_two", "mot_t_2");
        } catch (IllegalStateException e) {
            two = "refused";
        }
        check("  two granted ones: refused, not one at random (" + two + ")", two.equals("refused"));
        exec(root, "REVOKE ALL PRIVILEGES ON `mot\\_t\\_2`.* FROM 'mot_two'@'localhost'", "REVOKE SELECT ON `mot\\_t\\_2`.* FROM 'mot_two'@'%'");
        try {
            two = "chose " + SiteMysqlHost.ofPair(root, "mot_two", "mot_t_2");
        } catch (IllegalStateException e) {
            two = "refused";
        }
        check("  two accounts and no grant: refused too (" + two + ")", two.equals("refused"));
        // The page's password change asks the same: with two accounts it changes neither (until 01/12/2026, F42, '%'
        // came first and a hand-made account got the new password).
        Main.dbManager.insertMysqlUser("mot_two", "Test1234!", "mot_t_2", "");
        String before = String.join(",", all(root, "SELECT authentication_string FROM mysql.user WHERE User = 'mot_two' ORDER BY Host"));
        FakeExchange s = changePassword("mot_t_2", "mot_two", "New-Pass-42");
        check("  the page's password change with two accounts: 409 with the message, neither changed",
                refused(s, 409, I18n.tr("server.db.twoAccounts", Map.of("name", "mot_two")))
                        && before.equals(String.join(",", all(root, "SELECT authentication_string FROM mysql.user WHERE User = 'mot_two' ORDER BY Host")))
                        && FakeExchange.audit("MYSQL_PASSWORD_CHANGED").isEmpty());
        s = changePassword("mot_t_2", "mot_one", "New-Pass-42");
        check("  a pair not in the panel's list: 404, MySQL not touched", refused(s, 404, I18n.tr("server.db.notPanelUser")));
        s = FakeExchange.run(new org.daemoxcp.web.handlers.mysql.ChangeMysqlUserPassword(), new FakeExchange("POST", "/change_mysql_user",
                new JSONObject().put("database", "mot_t_2").put("username", "mot_two").put("newPassword", "New-Pass-42")
                        .put("csrf_token", csrf).toString()).withCookie());
        check("  the token in the body as before 06/12/2026: 403", refused(s, 403, I18n.tr("server.common.invalidToken")));
        s = FakeExchange.run(new org.daemoxcp.web.handlers.mysql.ChangeMysqlUserPassword(), new FakeExchange("POST", "/change_mysql_user",
                new JSONObject().put("database", "mot_t_2").put("username", "mot_two").put("newPassword", "New-Pass-42")
                        .put("pad", "x".repeat(4096)).toString()).withCookie().withToken(csrf));
        check("  a body beyond its bound (2 KB): 413, never read further, neither account changed", refused(s, 413, I18n.tr("server.common.tooLarge"))
                && before.equals(String.join(",", all(root, "SELECT authentication_string FROM mysql.user WHERE User = 'mot_two' ORDER BY Host"))));
        exec(root, "DROP USER 'mot_two'@'%'");
        check("  one account, no grant: that one", "localhost".equals(SiteMysqlHost.ofPair(root, "mot_two", "mot_t_2")));
        before = one(root, "SELECT authentication_string FROM mysql.user WHERE User = 'mot_two' AND Host = 'localhost'");
        s = changePassword("mot_t_2", "mot_two", "New-Pass-42");
        check("  the page's password change with one account: 200, that one changed, the panel's row too",
                s.status == 200 && s.json().optBoolean("success") && I18n.tr("server.db.passwordChanged").equals(s.json().optString("message"))
                        && !before.equals(one(root, "SELECT authentication_string FROM mysql.user WHERE User = 'mot_two' AND Host = 'localhost'"))
                        && "New-Pass-42".equals(Main.dbManager.mysqlUserPassword("mot_two", "mot_t_2")));
        List<String> changed = FakeExchange.audit("MYSQL_PASSWORD_CHANGED");
        check("  one line in the audit log, never the password (rule r22): " + changed, changed.size() == 1
                && changed.get(0).equals("admin|database=mot_t_2 user=mot_two|" + FakeExchange.IP));
        check("  none: null", SiteMysqlHost.ofPair(root, "mot_nobody", "mot_t_2") == null);

        // "Reveal" of the databases page (29/12/2026): the password of one user, only while it is still MySQL's.
        s = reveal("mot_t_2", "mot_two", csrf);
        check("the password revealed: 200, the one just given", s.status == 200 && "New-Pass-42".equals(s.json().optString("password")));
        List<String> looked = FakeExchange.audit("MYSQL_PASSWORD_REVEALED");
        check("  one line in the audit log, never the password: " + looked, looked.size() == 1
                && looked.get(0).equals("admin|database=mot_t_2 user=mot_two|" + FakeExchange.IP));
        for (String p : List.of("Test1234!", "Aa1!" + "x".repeat(29), "Aa1!".repeat(16), "Aa1!".repeat(32))) {
            exec(root, "ALTER USER 'mot_two'@'localhost' IDENTIFIED BY '" + p + "'");
            Main.dbManager.updateMysqlUserPassword("mot_two", "mot_t_2", p);
            s = reveal("mot_t_2", "mot_two", csrf);
            check("  another of " + p.length() + " characters: compared with MySQL's hash and shown", p.equals(s.json().optString("password")));
        }
        exec(root, "ALTER USER 'mot_two'@'localhost' IDENTIFIED BY 'By-Hand-77'");
        s = reveal("mot_t_2", "mot_two", csrf);
        check("changed by hand in MySQL: the old one is not shown, and that is said", refused(s, 409, I18n.tr("server.db.reveal.changedByHand"))
                && !s.text().contains("Aa1!"));
        check("  a pair not in the panel's list: 404", refused(reveal("mot_t_2", "mot_one", csrf), 404, I18n.tr("server.db.reveal.notPanelUser")));
        check("  without the token: 403", refused(reveal("mot_t_2", "mot_two", "wrong"), 403, I18n.tr("server.common.invalidToken")));
        check("  a name with characters no name has: 400", reveal("mot_t_2", "mot`two", csrf).status == 400);
        exec(root, "DROP USER 'mot_two'@'localhost'");
        check("  the account no longer in MySQL: not shown either", refused(reveal("mot_t_2", "mot_two", csrf), 409, I18n.tr("server.db.reveal.changedByHand")));
        check("  none of these wrote that a password was seen", FakeExchange.audit("MYSQL_PASSWORD_REVEALED").size() == 5);
    }

    static FakeExchange reveal(String database, String user, String token) throws Exception {
        return FakeExchange.run(new org.daemoxcp.web.handlers.mysql.MysqlUserPassword(), new FakeExchange("POST", "/mysql_user_password",
                new JSONObject().put("database", database).put("username", user).toString()).withCookie().withToken(token));
    }

    static void exports() throws Exception {
        OUT.println("-- the SQL export (a dump made as root) --");
        for (String db : List.of("mysql", "sys", "MySQL")) {
            FakeExchange s = export(db);
            check("MySQL's own " + db + ": 403 (" + s.status + ")", s.status == 403
                    && s.text().contains(I18n.tr("server.sqlExport.notPanelDatabase")));
        }
        FakeExchange s = export("mot_foreign");
        check("a database not in the panel's list: 403 (" + s.status + ")", s.status == 403
                && s.text().contains(I18n.tr("server.sqlExport.notPanelDatabase")));
    }

    static void migration(Connection root) throws Exception {
        OUT.println("-- the startup migration of the old grants --");
        exec(root, "CREATE DATABASE `mot_o_1`", "CREATE DATABASE `motxoy1`", "CREATE DATABASE `motplain`",
                "CREATE USER 'mot_old'@'localhost' IDENTIFIED BY 'Test1234!'",
                "GRANT ALL PRIVILEGES ON `mot_o_1`.* TO 'mot_old'@'localhost'",
                "CREATE USER 'mot_plain'@'localhost' IDENTIFIED BY 'Test1234!'",
                "GRANT ALL PRIVILEGES ON `motplain`.* TO 'mot_plain'@'localhost'");
        boolean pattern = getsInto("mot_old", "motxoy1");
        String whyPattern = lastRefusal;
        boolean own = getsInto("mot_old", "mot_o_1");
        check("before: the old grant reaches motxoy1 too (the pattern) " + whyPattern + " " + lastRefusal, pattern && own);
        List<JSONObject> rows = List.of(
                new JSONObject().put("username", "mot_old").put("database_name", "mot_o_1"),
                new JSONObject().put("username", "mot_plain").put("database_name", "motplain"),
                new JSONObject().put("username", "mot_nobody").put("database_name", "mot_x_9"),
                new JSONObject().put("username", "bad name").put("database_name", "mot_o_1"));
        List<String> done = SiteUserGrants.escapeWildcardGrants(root, rows);
        check("one grant changed: " + done, done.equals(List.of("mot_old@localhost on mot_o_1")));
        check("  mysql.db now names the database only: " + all(root, "SELECT Db FROM mysql.db WHERE User = 'mot_old'"),
                all(root, "SELECT Db FROM mysql.db WHERE User = 'mot_old'").equals(List.of("mot\\_o\\_1")));
        check("  with every right it had (ALL on the database)", "Y".equals(one(root,
                "SELECT IF(Select_priv='Y' AND Insert_priv='Y' AND Drop_priv='Y' AND Create_routine_priv='Y' AND Execute_priv='Y' AND Trigger_priv='Y', 'Y', 'N') FROM mysql.db WHERE User = 'mot_old'")));
        check("  the account gets into its database, no longer into motxoy1",
                getsInto("mot_old", "mot_o_1") && !getsInto("mot_old", "motxoy1"));
        check("  a name without _ or %: left as it is", all(root, "SELECT Db FROM mysql.db WHERE User = 'mot_plain'").equals(List.of("motplain")));
        check("again: nothing to do", SiteUserGrants.escapeWildcardGrants(root, rows).isEmpty());

        exec(root, "CREATE USER 'mot_old'@'%' IDENTIFIED BY 'Test1234!'", "GRANT ALL PRIVILEGES ON `mot_o_1`.* TO 'mot_old'@'%'",
                "REVOKE ALL PRIVILEGES ON `mot\\_o\\_1`.* FROM 'mot_old'@'localhost'", "GRANT ALL PRIVILEGES ON `mot_o_1`.* TO 'mot_old'@'localhost'");
        check("two accounts both granted the old way: left as they are, not one at random",
                SiteUserGrants.escapeWildcardGrants(root, rows).isEmpty()
                        && all(root, "SELECT Db FROM mysql.db WHERE User = 'mot_old' ORDER BY Host").equals(List.of("mot_o_1", "mot_o_1")));
    }

    static void sources() throws Exception {
        OUT.println("\n== 4. The sources ==");
        String delete = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/DeleteDatabase.java"));
        check("the deletion too", delete.contains("SiteMysqlHost.ofPair(") && delete.contains("server.db.twoAccounts")
                && delete.contains("SYSTEM_DATABASES = SiteMysqlHost.SYSTEM_DATABASES"));
        String debezium = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/DebeziumUser.java"));
        check("Debezium's user is granted the database only, not its pattern",
                debezium.contains("SiteMysqlHost.grantName(database)") && !debezium.contains("ON `\" + database + \"`.*"));
        String create = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/mysql/CreateMysqlUserDatabase.java"));
        check("the creation: both grants on the escaped name, no CREATE DATABASE IF NOT EXISTS",
                create.split("ON `\" \\+ grantDatabase \\+ \"`", -1).length == 3 && !create.contains("\"CREATE DATABASE IF NOT EXISTS"));
        String grants = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteUserGrants.java"));
        check("the migration runs at startup, before the rest of SiteUserGrants",
                grants.indexOf("escapeWildcardGrants();") > 0 && grants.indexOf("escapeWildcardGrants();") < grants.indexOf("used = run("));
    }

    static void atStart() throws Exception {
        OUT.println("\n== 5. At the start: the users read once the work part answers ==");
        // No work part was started in this JVM: awaitStarted (what the readers of a moved table wait with) returns at
        // once, so a reader that runs before markStarting finds "not started yet"; awaitFirstStart waits its time.
        long t0 = System.nanoTime();
        boolean started = WorkPart.awaitStarted(java.time.Duration.ofMillis(800));
        long quick = (System.nanoTime() - t0) / 1_000_000;
        check("awaitStarted before markStarting returns at once (" + quick + " ms): it cannot cover the start's first moments",
                !started && quick < 300);
        t0 = System.nanoTime();
        boolean first = WorkPart.awaitFirstStart(java.time.Duration.ofMillis(800));
        long waited = (System.nanoTime() - t0) / 1_000_000;
        check("awaitFirstStart with no start yet waits its time (" + waited + " ms) and says not answered", !first && waited >= 700);
        // The panel's users moved to the work part (no table here) and no work part: not readable, rather than read as none.
        Path dir = Files.createTempDirectory("mot-start-");
        DatabaseManager saved = Main.dbManager;
        try {
            DatabaseManager db = new DatabaseManager("jdbc:sqlite:" + dir.resolve("root.db"));
            Main.dbManager = db;
            // Root's database as the move leaves it (WorkTables.moveIfHere): not the owner (a database made from a URL is
            // the work part's), and without the table.
            db.ownsMysqlUsers = false;
            try (Statement st = db.get_connection().createStatement()) {
                st.executeUpdate("DROP TABLE IF EXISTS mysql_users");
            }
            boolean here = WorkTables.here(db.get_connection(), "mysql_users");
            check("  a root database without mysql_users (moved) and no work part: the users are not readable (here " + here
                    + ", work part " + WorkPart.active() + ", local " + db.mysqlUsersLocal() + ")",
                    !here && !SiteUserGrants.usersReadable(false, java.time.Duration.ZERO));
            db.ownsMysqlUsers = true;
            check("  the database that has them (the work part's own): readable", SiteUserGrants.usersReadable(false, java.time.Duration.ZERO));
        } finally {
            Main.dbManager = saved;
            new ProcessBuilder("rm", "-rf", dir.toString()).start().waitFor();
        }
        String grants = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteUserGrants.java"));
        int wait = grants.indexOf("usersReadable(awaitWorkPart, ");
        check("the startup thread waits for the users before the migration and the rest",
                wait > 0 && wait < grants.indexOf("escapeWildcardGrants();") && grants.contains("WorkPart.awaitFirstStart(most)"));
        String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        check("  the service waits (Main.nonInteractive), the terminal menu does not", start.contains("SiteUserGrants.startAtBoot(Main.nonInteractive)"));
        int mark = start.indexOf("WorkPart.markStarting();"), use = start.indexOf("WorkPart.useWorkPartTables(Main.dbManager);");
        check("  the work part marked as starting before its readers are told to ask it", mark > 0 && use > mark);
        String work = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/WorkPart.java"));
        check("  the first start counted as over in start()'s finally, answered or not",
                work.replaceAll("\\s+", " ").contains("} finally { starting = false; FIRST_START.countDown(); }"));
    }
}
