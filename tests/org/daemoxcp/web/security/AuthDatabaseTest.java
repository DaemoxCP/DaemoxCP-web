package org.daemoxcp.web.security;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

/**
 * The sign-in's own database (AuthDatabase, auth.db; 26/11/2026), in a temporary folder:
 *
 * <ol>
 *   <li>A new installation: auth.db with the administrators' and the passkeys' tables, nothing of them in the panel's
 *       database.</li>
 *   <li>An installation of before: the six tables move with their rows, their schema and their indexes; the panel's
 *       other tables stay as they were.</li>
 *   <li>A start interrupted between the copy and the drop: it finishes. Different rows in the two files: both kept,
 *       auth.db used. The second start does nothing.</li>
 *   <li>The whole start as the panel does it (DatabaseManager, ensureAuthTablesExist, AuthStore.migrate) on an
 *       installation of before: the administrators, their theme and language, the codes in auth.db; the audit log and
 *       the old config in the panel's database.</li>
 *   <li>In the sources: no SQL on the sign-in's tables through the panel's connection.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && mkdir $D/database && ln -s $PWD/src $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.security.AuthDatabaseTest)
 */
public class AuthDatabaseTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The schema of the sign-in's tables as the versions before 26/11/2026 made them in the panel's database. */
    static final String[] OLD_SCHEMA = {
        "CREATE TABLE config (id INTEGER PRIMARY KEY AUTOINCREMENT, panel_port text, panel_ip text, panel_username text, panel_password text)",
        "INSERT INTO config (panel_port, panel_ip, panel_username, panel_password) VALUES ('2096', 'panel.example.net', 'Admin', '')",
        "CREATE TABLE mysql_users (id INTEGER PRIMARY KEY AUTOINCREMENT, username text, password text, database_name text, description text)",
        "INSERT INTO mysql_users (username, password, database_name, description) VALUES ('u_shop', 'x', 'db_shop', 'Shop')",
        "CREATE TABLE audit_log (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at DATETIME NOT NULL, actor TEXT NOT NULL, action TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '', ip TEXT NOT NULL DEFAULT '')",
        "INSERT INTO audit_log (created_at, actor, action) VALUES ('2026-11-01 10:00:00', 'Admin', 'ADMIN_CREATED')",
        "CREATE TABLE panel_admin (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL UNIQUE, password_hash TEXT NOT NULL, totp_secret TEXT, totp_enabled INTEGER DEFAULT 0, theme TEXT DEFAULT 'auto', created_at DATETIME DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME DEFAULT CURRENT_TIMESTAMP, language TEXT, email_enc TEXT, email_index TEXT, user_handle TEXT, role TEXT, last_login DATETIME)",
        "CREATE UNIQUE INDEX panel_admin_email_index ON panel_admin(email_index)",
        "CREATE UNIQUE INDEX panel_admin_user_handle ON panel_admin(user_handle)",
        "CREATE TABLE passkeys (id INTEGER PRIMARY KEY AUTOINCREMENT, admin_id INTEGER NOT NULL, credential_id TEXT NOT NULL UNIQUE, public_key_cose TEXT NOT NULL, sign_count INTEGER DEFAULT 0, name TEXT, created_at DATETIME DEFAULT CURRENT_TIMESTAMP, last_used_at DATETIME, user_handle TEXT, rp_id TEXT, FOREIGN KEY (admin_id) REFERENCES panel_admin(id) ON DELETE CASCADE)",
        "CREATE TABLE login_code_email (id INTEGER PRIMARY KEY AUTOINCREMENT, admin_id INTEGER NOT NULL, code_hash TEXT NOT NULL, created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, used_at DATETIME, FOREIGN KEY (admin_id) REFERENCES panel_admin(id) ON DELETE CASCADE)",
        "CREATE TABLE login_code_console (id INTEGER PRIMARY KEY AUTOINCREMENT, admin_id INTEGER NOT NULL, code_hash TEXT NOT NULL, created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, used_at DATETIME, FOREIGN KEY (admin_id) REFERENCES panel_admin(id) ON DELETE CASCADE)",
        "CREATE TABLE step_up_code_email (id INTEGER PRIMARY KEY AUTOINCREMENT, admin_id INTEGER NOT NULL, code_hash TEXT NOT NULL, created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, used_at DATETIME, FOREIGN KEY (admin_id) REFERENCES panel_admin(id) ON DELETE CASCADE)",
        "CREATE TABLE email_change_code (id INTEGER PRIMARY KEY AUTOINCREMENT, admin_id INTEGER NOT NULL, code_hash TEXT NOT NULL, target_enc TEXT NOT NULL, target_index TEXT NOT NULL, created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, used_at DATETIME, FOREIGN KEY (admin_id) REFERENCES panel_admin(id) ON DELETE CASCADE)",
        "INSERT INTO panel_admin (username, password_hash, theme, language, email_index, user_handle, role) VALUES ('Admin', '', 'dark', 'it', 'idx-admin', 'h1', 'superadmin')",
        "INSERT INTO panel_admin (username, password_hash, theme, language, email_index, user_handle, role) VALUES ('Nina', '', 'auto', 'en', 'idx-nina', 'h2', 'viewer')",
        "INSERT INTO passkeys (admin_id, credential_id, public_key_cose, sign_count, name, user_handle, rp_id) VALUES (1, 'cred-1', 'cose-1', 3, 'Phone', 'h1', 'panel.example.net')",
        "INSERT INTO passkeys (admin_id, credential_id, public_key_cose, sign_count, name, user_handle, rp_id) VALUES (2, 'cred-2', 'cose-2', 0, 'Laptop', 'h2', 'panel.example.net')",
        "INSERT INTO login_code_console (admin_id, code_hash, created_at, expires_at) VALUES (1, 'hash-c', '2026-11-26 10:00:00', '2026-11-26 10:10:00')",
        "INSERT INTO login_code_email (admin_id, code_hash, created_at, expires_at) VALUES (2, 'hash-e', '2026-11-26 10:00:00', '2026-11-26 10:10:00')",
    };

    static void exec(Path file, String... sql) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement st = c.createStatement()) {
            for (String s : sql) st.execute(s);
        }
    }

    static String one(Path file, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement st = c.createStatement(); ResultSet r = st.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    static boolean hasTable(Path file, String t) throws Exception {
        return one(file, "SELECT name FROM sqlite_master WHERE type = 'table' AND name = '" + t + "'") != null;
    }

    static String mode(Path p) throws Exception {
        return java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
    }

    static boolean noneOf(Path file, List<String> tables) throws Exception {
        for (String t : tables) if (hasTable(file, t)) return false;
        return true;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("auth-db");
        try {
            fresh(dir.resolve("1"));
            before(dir.resolve("2"));
            interrupted(dir.resolve("3"));
            wholeStart();
        } finally {
            AuthDatabase.useFiles(AuthDatabase.FILE, AuthDatabase.PANEL_FILE);
            try (var w = Files.walk(dir)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }
        sources();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void fresh(Path d) throws Exception {
        System.out.println("== 1. A new installation ==");
        Files.createDirectories(d);
        Path auth = d.resolve("auth.db"), panel = d.resolve("daemoxcp-web.db");
        exec(panel, "CREATE TABLE config (id INTEGER PRIMARY KEY, panel_port text)");
        AuthDatabase.useFiles(auth.toString(), panel.toString());
        AuthDatabase.connection();
        check("auth.db made, with the administrators and the passkeys", Files.isRegularFile(auth) && hasTable(auth, "panel_admin") && hasTable(auth, "passkeys"));
        check("  readable by its owner only, and so its -wal and -shm (" + mode(auth) + ", " + mode(d.resolve("auth.db-wal")) + ")",
                mode(auth).equals("rw-------") && mode(d.resolve("auth.db-wal")).equals("rw-------") && mode(d.resolve("auth.db-shm")).equals("rw-------"));
        check("  the administrator's language column", one(auth, "SELECT count(*) FROM pragma_table_info('panel_admin') WHERE name = 'language'").equals("1"));
        check("  nothing of the sign-in in the panel's database", noneOf(panel, AuthDatabase.TABLES) && hasTable(panel, "config"));
        AuthDatabase.close();
    }

    static void before(Path d) throws Exception {
        System.out.println("\n== 2. An installation of before ==");
        Files.createDirectories(d);
        Path auth = d.resolve("auth.db"), panel = d.resolve("daemoxcp-web.db");
        exec(panel, OLD_SCHEMA);
        String passkeysSchema = one(panel, "SELECT sql FROM sqlite_master WHERE name = 'passkeys'");
        AuthDatabase.useFiles(auth.toString(), panel.toString());
        List<String> done;
        try (Connection c = AuthDatabase.open()) {
            done = AuthDatabase.moveFromPanelDatabase(c);
        }
        check("the six tables moved (" + done + ")", done.size() == 12 && AuthDatabase.TABLES.stream().allMatch(t -> done.contains(t + ": moved")));
        check("  the rows: two administrators, two passkeys, two codes",
                one(auth, "SELECT count(*) FROM panel_admin").equals("2") && one(auth, "SELECT count(*) FROM passkeys").equals("2")
                        && one(auth, "SELECT count(*) FROM login_code_console").equals("1") && one(auth, "SELECT count(*) FROM login_code_email").equals("1"));
        check("  the values, as they were (role, theme, language, the passkey's counter and rpId)",
                one(auth, "SELECT role || theme || language FROM panel_admin WHERE username = 'Nina'").equals("viewerautoen")
                        && one(auth, "SELECT sign_count || rp_id FROM passkeys WHERE credential_id = 'cred-1'").equals("3panel.example.net"));
        check("  the same schema", passkeysSchema.equals(one(auth, "SELECT sql FROM sqlite_master WHERE name = 'passkeys'")));
        check("  the indexes, unique as before", one(auth, "SELECT count(*) FROM sqlite_master WHERE type = 'index' AND name IN ('panel_admin_email_index', 'panel_admin_user_handle')").equals("2")
                && refused(auth, "INSERT INTO panel_admin (username, password_hash, email_index) VALUES ('Copy', '', 'idx-admin')"));
        check("  the ids, so the passkeys still point at their administrators", one(auth, "SELECT a.username FROM passkeys p JOIN panel_admin a ON a.id = p.admin_id WHERE p.credential_id = 'cred-2'").equals("Nina"));
        check("gone from the panel's database", noneOf(panel, AuthDatabase.TABLES));
        check("  its other tables as they were: config, the MySQL users, the audit log",
                one(panel, "SELECT panel_ip FROM config").equals("panel.example.net") && one(panel, "SELECT count(*) FROM mysql_users").equals("1")
                        && one(panel, "SELECT count(*) FROM audit_log").equals("1"));
        try (Connection c = AuthDatabase.open()) {
            check("the second start does nothing", AuthDatabase.moveFromPanelDatabase(c).isEmpty());
        }
    }

    static boolean refused(Path file, String sql) {
        try {
            exec(file, sql);
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    static void interrupted(Path d) throws Exception {
        System.out.println("\n== 3. A start interrupted ==");
        Files.createDirectories(d);
        Path auth = d.resolve("auth.db"), panel = d.resolve("daemoxcp-web.db");
        exec(panel, OLD_SCHEMA);
        AuthDatabase.useFiles(auth.toString(), panel.toString());
        // The copy made, the drop not: what a stop between the two leaves.
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + auth); Statement st = c.createStatement()) {
            st.execute("ATTACH DATABASE '" + panel + "' AS panel");
            for (String t : AuthDatabase.TABLES) {
                st.execute(one(panel, "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = '" + t + "'"));
                st.execute("INSERT INTO main." + t + " SELECT * FROM panel." + t);
            }
        }
        exec(panel, "INSERT INTO login_code_email (admin_id, code_hash, created_at, expires_at) VALUES (1, 'only-there', '2026-11-26 11:00:00', '2026-11-26 11:10:00')");
        List<String> done;
        try (Connection c = AuthDatabase.open()) {
            done = AuthDatabase.moveFromPanelDatabase(c);
        }
        check("the same rows in both: dropped from the panel's database (" + done + ")", !hasTable(panel, "panel_admin") && !hasTable(panel, "passkeys")
                && done.contains("panel_admin: moved") && !done.contains("panel_admin: copied"));
        check("  different rows (a code only in the panel's database): both kept, nothing lost",
                hasTable(panel, "login_code_email") && one(panel, "SELECT count(*) FROM login_code_email WHERE code_hash = 'only-there'").equals("1")
                        && one(auth, "SELECT count(*) FROM login_code_email").equals("1"));
        try (Connection c = AuthDatabase.open()) {
            check("  the next start does not drop it either", AuthDatabase.moveFromPanelDatabase(c).isEmpty() && hasTable(panel, "login_code_email"));
        }
    }

    static void wholeStart() throws Exception {
        System.out.println("\n== 4. The whole start on an installation of before ==");
        // The test's folder (cwd) has database/: the panel's database of before, then the start as Main does it.
        AuthDatabase.useFiles(AuthDatabase.FILE, AuthDatabase.PANEL_FILE);
        Path panel = Path.of(AuthDatabase.PANEL_FILE), auth = Path.of(AuthDatabase.FILE);
        Files.deleteIfExists(panel);
        Files.deleteIfExists(auth);
        exec(panel, OLD_SCHEMA);
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();
        check("the administrators found where they are now", AuthStore.adminByUsername("Nina").isPresent()
                && "viewer".equals(AuthStore.adminByUsername("Nina").get().role()));
        check("  their passkeys", AuthStore.passkeysOf(AuthStore.adminByUsername("Admin").get().id()).size() == 1);
        check("  theme and language read and written in auth.db", "dark".equals(AuthStore.adminTheme("Admin"))
                && Main.dbManager.setAdminLanguage("Nina", "it") && "it".equals(one(auth, "SELECT language FROM panel_admin WHERE username = 'Nina'"))
                && "it".equals(Main.dbManager.getPanelLanguage()));
        check("auth.db in a folder of its own, 0700: database/auth/", Files.isRegularFile(Path.of("database/auth/auth.db"))
                && mode(Path.of("database/auth")).equals("rwx------"));
        check("  the code tables made in auth.db, not in the panel's database",
                hasTable(auth, "step_up_code_email") && hasTable(auth, "email_change_code") && noneOf(panel, AuthDatabase.TABLES));
        check("the panel's database: still no sign-in table after the start (ensureAuthTablesExist no longer makes them there)",
                noneOf(panel, AuthDatabase.TABLES) && Main.dbManager.check_tables() == 2);
        AuthStore.audit("Admin", "TEST_EVENT", "the split", "203.0.113.10");
        check("the audit log: in the panel's database, with the line of before", one(panel, "SELECT count(*) FROM audit_log").equals("2")
                && one(panel, "SELECT action FROM audit_log ORDER BY id DESC LIMIT 1").equals("TEST_EVENT"));
        check("  the old config's password emptied there", "".equals(one(panel, "SELECT panel_password FROM config")));
        long created = AuthStore.createAdmin("Leo");
        check("a new administrator goes into auth.db", created > 0 && one(auth, "SELECT count(*) FROM panel_admin WHERE username = 'Leo'").equals("1"));
        for (AuthStore.CodeFlow f : AuthStore.CodeFlow.values()) {
            java.time.Instant now = java.time.Instant.now();
            String table = f.purge.replaceAll("^DELETE FROM (\\S+).*", "$1");
            boolean saved = AuthStore.saveCode(f, created, "old", now.minusSeconds(86400 + 60), "x", "y")
                    && AuthStore.saveCode(f, created, "recent", now.minusSeconds(3600), "x", "y")
                    && AuthStore.saveCode(f, created, "fresh", now.plusSeconds(600), "x", "y");
            check(f + ": a code expired for more than a day goes with the next one, a later one stays",
                    saved && one(auth, "SELECT group_concat(code_hash) FROM (SELECT code_hash FROM " + table + " ORDER BY id)").equals("recent,fresh"));
            exec(auth, "UPDATE " + table + " SET expires_at = '2026-01-01 00:00:00'");
        }
        AuthStore.migrate();
        for (AuthStore.CodeFlow f : AuthStore.CodeFlow.values())
            check(f + ": the old ones go at a start too", one(auth, "SELECT count(*) FROM " + f.purge.replaceAll("^DELETE FROM (\\S+).*", "$1")).equals("0"));
        Main.dbManager.closeAll();
    }

    static void sources() throws Exception {
        System.out.println("\n== 5. In the sources ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web");
        if (!Files.isDirectory(src)) {
            check("the sources are here (run from the folder with src/)", false);
            return;
        }
        List<String> outside = new java.util.ArrayList<>();
        try (var w = Files.walk(src)) {
            for (Path p : w.filter(x -> x.toString().endsWith(".java")).toList()) {
                String name = p.getFileName().toString();
                if (name.equals("AuthStore.java") || name.equals("AuthDatabase.java")) continue;
                String code = Files.readString(p);
                for (String t : AuthDatabase.TABLES)
                    for (String verb : List.of("FROM " + t, "INTO " + t, "UPDATE " + t, "TABLE " + t))
                        if (code.contains(verb) && !(name.equals("DatabaseManager.java") && code.contains("auth().prepareStatement")))
                            outside.add(name + ": " + verb);
            }
        }
        check("SQL on the sign-in's tables only in AuthStore, AuthDatabase and the administrator methods on auth() (" + outside + ")", outside.isEmpty());
        String dbm = Files.readString(src.resolve("db/DatabaseManager.java"));
        int first = dbm.indexOf("private static Connection auth()"), last = dbm.indexOf("// ===================== kafka_connectors, kafka_presets");
        String admins = dbm.substring(first, last);
        check("  the administrator methods of DatabaseManager use auth(), never the panel's connection",
                admins.contains("auth().prepareStatement") && !admins.contains("this.database_.get(1).connection") && !admins.contains("get_connection()"));
    }
}
