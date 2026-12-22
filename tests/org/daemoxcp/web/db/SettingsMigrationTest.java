package org.daemoxcp.web.db;

import org.daemoxcp.web.Main;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * The settings table under its English name (r26, 24/11/2026). Until then it was
 * {@code impostazioni(chiave, valore, aggiornato)}, with Italian setting names and Italian values for the report. An
 * installed panel moves over at its first start: a panel left as it was, a second start, a panel where both tables are
 * there, one where the move stopped half way, and the first read of a setting, which must move the old table before
 * creating a new one.
 *
 * Run it from an empty folder containing "database/" (the panel's SQLite path is relative):
 *   D=$(mktemp -d) && mkdir $D/database && (cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" \
 *       org.daemoxcp.web.db.SettingsMigrationTest)
 */
public class SettingsMigrationTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Connection fresh(String name) throws Exception {
        Path f = Files.createTempFile("settings-" + name, ".db");
        Files.delete(f);
        return DriverManager.getConnection("jdbc:sqlite:" + f);
    }

    static void sql(Connection c, String s) throws Exception {
        try (Statement st = c.createStatement()) { st.execute(s); }
    }

    static String value(Connection c, String table, String name) throws Exception {
        try (PreparedStatement p = c.prepareStatement("SELECT value FROM " + table + " WHERE name = ?")) {
            p.setString(1, name);
            try (ResultSet r = p.executeQuery()) { return r.next() ? r.getString(1) : null; }
        }
    }

    static boolean table(Connection c, String name) throws Exception {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            p.setString(1, name);
            try (ResultSet r = p.executeQuery()) { return r.next(); }
        }
    }

    static List<String> columns(Connection c, String table) throws Exception {
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet r = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (r.next()) out.add(r.getString("name"));
        }
        return out;
    }

    static int rows(Connection c) throws Exception {
        try (Statement st = c.createStatement(); ResultSet r = st.executeQuery("SELECT COUNT(*) FROM settings")) {
            return r.next() ? r.getInt(1) : -1;
        }
    }

    /** The old table, with its old Italian names: input in the old format, which the migration must still read. */
    static final String OLD_TABLE = "CREATE TABLE impostazioni (chiave TEXT PRIMARY KEY, valore TEXT DEFAULT '', "
            + "aggiornato DATETIME DEFAULT CURRENT_TIMESTAMP)";

    /** What a panel configured before 24/11/2026 has in its settings: old Italian names and values, kept on purpose. */
    static void oldRows(Connection c, String table) throws Exception {
        sql(c, "INSERT INTO " + table + " (chiave, valore) VALUES ('smtp_host', 'smtp.example.com'), ('smtp_port', '587'), "
                + "('smtp_sicurezza', 'nessuna'), ('smtp_utente', 'panel'), ('smtp_mittente', 'panel@example.com'), "
                + "('smtp_nome', 'Panel'), ('report_to', 'me@example.com'), ('report_freq', 'mensile'), "
                + "('report_last_result', 'fallito: 535 authentication failed'), ('vhost.cf_sync.blog.example.com', '1')");
    }

    static void allMoved(String where, Connection c) throws Exception {
        check(where + ": the table is settings(name, value, updated_at), and impostazioni is gone",
                table(c, "settings") && !table(c, "impostazioni") && columns(c, "settings").equals(List.of("name", "value", "updated_at")));
        check(where + ": the Italian setting names take their English ones",
                "none".equals(value(c, "settings", "smtp_security")) && "panel".equals(value(c, "settings", "smtp_user"))
                        && "panel@example.com".equals(value(c, "settings", "smtp_sender")) && "Panel".equals(value(c, "settings", "smtp_sender_name")));
        check(where + ": the report's values take their English ones", "monthly".equals(value(c, "settings", "report_freq"))
                && "failed: 535 authentication failed".equals(value(c, "settings", "report_last_result")));
        check(where + ": the other settings are kept as they are", "smtp.example.com".equals(value(c, "settings", "smtp_host"))
                && "587".equals(value(c, "settings", "smtp_port")) && "me@example.com".equals(value(c, "settings", "report_to"))
                && "1".equals(value(c, "settings", "vhost.cf_sync.blog.example.com")));
        check(where + ": no old name is left", value(c, "settings", "smtp_sicurezza") == null && value(c, "settings", "smtp_utente") == null
                && value(c, "settings", "smtp_mittente") == null && value(c, "settings", "smtp_nome") == null);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("\n== A panel left as it was ==");
        Connection a = fresh("old");
        sql(a, OLD_TABLE);
        oldRows(a, "impostazioni");
        DatabaseManager.migrateLegacySettings(a);
        allMoved("old panel", a);

        System.out.println("\n== A second start ==");
        int before = rows(a);
        DatabaseManager.migrateLegacySettings(a);
        allMoved("second start", a);
        check("second start: nothing added, nothing lost (" + before + " rows)", rows(a) == before);

        System.out.println("\n== Both tables there ==");
        // An earlier start of the new version made an empty settings table, or wrote a setting into it
        Connection b = fresh("both");
        sql(b, OLD_TABLE);
        oldRows(b, "impostazioni");
        sql(b, "INSERT INTO impostazioni (chiave, valore) VALUES ('report_hour', '9')");
        sql(b, "CREATE TABLE settings (name TEXT PRIMARY KEY, value TEXT DEFAULT '', updated_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
        sql(b, "INSERT INTO settings (name, value) VALUES ('smtp_security', 'tls'), ('report_freq', 'weekly')");
        DatabaseManager.migrateLegacySettings(b);
        check("both: the settings written under the new names win", "tls".equals(value(b, "settings", "smtp_security"))
                && "weekly".equals(value(b, "settings", "report_freq")));
        check("both: what only the old table had is kept", "9".equals(value(b, "settings", "report_hour"))
                && "smtp.example.com".equals(value(b, "settings", "smtp_host")) && "panel".equals(value(b, "settings", "smtp_user")));
        check("both: the old table is gone and no old name is left", !table(b, "impostazioni")
                && value(b, "settings", "smtp_sicurezza") == null && value(b, "settings", "smtp_utente") == null);

        System.out.println("\n== Stopped half way ==");
        // The table was renamed, its columns not yet
        Connection h = fresh("half");
        sql(h, OLD_TABLE.replace("impostazioni", "settings"));
        oldRows(h, "settings");
        DatabaseManager.migrateLegacySettings(h);
        allMoved("half way", h);

        System.out.println("\n== The old default sender name ==");
        // Until 25/11/2026 an empty sender name was saved as a fixed Italian word; it is read from the migration's own
        // table, so the test holds no Italian of its own.
        String oldDefault = null;
        for (String[] v : DatabaseManager.LEGACY_SETTING_VALUES) if (v[0].equals("smtp_sender_name")) oldDefault = v[1];
        check("the old default is in the table of old values, and becomes empty", oldDefault != null && !oldDefault.isEmpty());
        Connection s = fresh("sender");
        sql(s, "CREATE TABLE settings (name TEXT PRIMARY KEY, value TEXT DEFAULT '', updated_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
        try (PreparedStatement ps = s.prepareStatement("INSERT INTO settings (name, value) VALUES ('smtp_sender_name', ?)")) {
            ps.setString(1, String.valueOf(oldDefault));
            ps.executeUpdate();
        }
        DatabaseManager.migrateLegacySettings(s);
        check("the saved old default is empty now: the message carries the panel's name in its language",
                "".equals(value(s, "settings", "smtp_sender_name")));
        sql(s, "UPDATE settings SET value = 'Web panel of example.com' WHERE name = 'smtp_sender_name'");
        DatabaseManager.migrateLegacySettings(s);
        check("a name the owner typed stays as it is", "Web panel of example.com".equals(value(s, "settings", "smtp_sender_name")));

        System.out.println("\n== The first read of a setting ==");
        // Through the panel's own database: the old table must be moved before an empty new one is created
        PrintStream out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        System.setOut(out);
        Connection p = Main.dbManager.get_connection();
        sql(p, "DROP TABLE IF EXISTS settings");
        sql(p, "DROP TABLE IF EXISTS impostazioni");
        sql(p, OLD_TABLE);
        oldRows(p, "impostazioni");
        // A new start: a manager that has not prepared its settings table yet
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        System.setOut(out);
        p = Main.dbManager.get_connection();
        check("first read: the report's frequency is found, under its new name and value",
                "monthly".equals(Main.dbManager.setting("report_freq", "?")));
        allMoved("first read", p);
        check("first read: a setting written afterwards goes in the new table",
                Main.dbManager.saveSetting("report_hour", "8") && "8".equals(value(p, "settings", "report_hour")));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
