package org.daemoxcp.web.db;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;

public class DatabaseManager {
    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(DatabaseManager.class.getName());
    HashMap<Integer, Database> database_;
    public DatabaseManager(){
        restrictFiles();
        this.database_ = new HashMap<Integer,Database>();
        Database data = new Database();
        this.database_.putIfAbsent(1,data);
        restrictFiles();
    }

    /**
     * The work part's own database (ROOT-REDUCTION.md, stage 1): only the tables of the areas moved to it, created by
     * their owner on first use. The root part's folder is never touched from here.
     */
    public DatabaseManager(String url) {
        this.database_ = new HashMap<Integer,Database>();
        this.database_.putIfAbsent(1, new Database(url));
        this.ownsCloudflare = true;
        this.ownsMysqlUsers = true;
        this.ownsKafka = true;
    }

    /**
     * The database/ folder 700 and daemoxcp-web.db 600 (also SQLite's -wal and -shm files): inside
     * there are the certificate, settings, sessions and sign-in codes.
     */
    static void restrictFiles() {
        java.nio.file.Path dir = java.nio.file.Paths.get("database");
        try {
            if (!java.nio.file.Files.isDirectory(dir)) java.nio.file.Files.createDirectories(dir);
            // 0700, or 0710 root:daemoxcp_web when the separation opened it for the web part to cross (PanelSeparation).
            org.daemoxcp.web.system.PanelSeparation.keepPrivate(dir, "rwx--x---");
            for (String f : new String[]{"daemoxcp-web.db", "daemoxcp-web.db-journal", "daemoxcp-web.db-wal", "daemoxcp-web.db-shm"}) {
                java.nio.file.Path p = dir.resolve(f);
                if (java.nio.file.Files.exists(p))
                    java.nio.file.Files.setPosixFilePermissions(p, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
        } catch (java.io.IOException | UnsupportedOperationException e) {
            // File system without POSIX permissions, or not ours: they stay as they are
        }
    }

    /**
     * The panel's TLS private key: from the secrets file. A non-empty column is a
     * value not moved yet (written by an earlier version, or with the file not
     * writable) and wins.
     */
    public String panelTlsKey() {
        try (PreparedStatement ps = this.database_.get(1).connection.prepareStatement(
                "SELECT panel_ssl_cert_key FROM config ORDER BY id LIMIT 1");
             ResultSet rs = ps.executeQuery()) {
            String v = rs.next() ? rs.getString(1) : null;
            if (v != null && !v.isEmpty()) return v;
        } catch (SQLException e) {
            // table not created yet
        }
        return org.daemoxcp.web.security.PanelSecrets.panelTlsKey();
    }

    /**
     * Saves the panel certificate generated at startup: the certificate in the database (it is not
     * a secret, anyone who connects sees it) and the private key in the secrets file, like every
     * other key (PanelSecrets). The key column is emptied, so no old copy stays in SQLite that
     * panelTlsKey() would prefer to the new one.
     */
    public boolean savePanelCertificate(String cert, String key) {
        org.daemoxcp.web.security.PanelSecrets.setPanelTlsKey(key);
        try (PreparedStatement ps = this.database_.get(1).connection.prepareStatement(
                "UPDATE config SET panel_ssl_cert = ?, panel_ssl_cert_key = '' WHERE id = 1")) {
            ps.setString(1, cert);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("Panel certificate not saved: " + e.getMessage());
            return false;
        }
    }

    public Connection get_connection(){
        return this.database_.get(1).connection;
    }

    public Connection get_mysql_connection(){
        return this.database_.get(1).connection_mysql;
    }

    /** The shared connection to this server's MySQL as root, over MySQL's checked socket (MysqlLocal). */
    public void add_mysql_connection(String rootPassword){
        this.database_.get(1).database_mysql(rootPassword);
    }

    /**
     * A connection to MySQL as root, all for whoever asks for it, who closes it.
     * Unlike add_mysql_connection it does not replace the shared connection: it is for the
     * jobs that run in a separate thread while the server answers other requests.
     */
    public Connection newMysqlRootConnection(String password) throws SQLException {
        return this.database_.get(1).newMysqlRootConnection(password);
    }

    public boolean create_tables(){
        return this.database_.get(1).create_tables();
    }

    public Integer check_tables(){
        return this.database_.get(1).check_tables();
    }

    /**
     * True when the panel's database has no configuration table yet: a new installation. Since stage 2 of
     * ROOT-REDUCTION.md mysql_users is the work part's, so root's database never again has both tables that
     * check_tables counts; deciding on that count made every start add a default configuration row.
     */
    public boolean configMissing() {
        try {
            return !this.database_.get(1).tableExists(this.database_.get(1).connection.getMetaData(), "config");
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * The default configuration rows every start added from 29/11/2026 (stage 2) until the fix (stage 4b): only the
     * first row is the panel's (it reads id 1, or the lowest id), the others go. How many were removed.
     */
    public int removeExtraConfigRows() {
        try (Statement st = this.database_.get(1).connection.createStatement()) {
            return st.executeUpdate("DELETE FROM config WHERE id <> (SELECT MIN(id) FROM config)");
        } catch (SQLException e) {
            LOGGER.warning("[Migration] the extra configuration rows not removed: " + e.getMessage());
            return 0;
        }
    }

    /**
     * The panel configuration. No passwords: sign-in is with a passkey or a one-time code,
     * and the MySQL root password and the TLS private key live in the secrets file
     * (PanelSecrets), not here. If the file is not writable the key stays here, as before.
     */
    public boolean update_config(String hostname, String port, String cert, String key, String chain, String prefix, String username){
        String keyInDatabase = "";
        try {
            org.daemoxcp.web.security.PanelSecrets.setPanelTlsKey(key);
        } catch (RuntimeException e) {
            LOGGER.warning("Secrets file not writable, the TLS key is saved in SQLite: " + e.getMessage());
            keyInDatabase = key == null ? "" : key;
        }
        try {
            PreparedStatement preparedStatement = this.database_.get(1).connection.prepareStatement("UPDATE config SET " +
                    "panel_port = ?," +
                    "panel_ip = ?," +
                    "panel_ssl_cert = ?," +
                    "panel_ssl_cert_key = ?," +
                    "panel_ssl_origin_cert = ?," +
                    "panel_sessions_prefix = ?," +
                    "panel_username = ?," +
                    "panel_password = '', " +
                    "panel_mysql_password = '' " +
                    "WHERE id = 1");

            preparedStatement.setString(1, port);
            preparedStatement.setString(2, hostname);
            preparedStatement.setString(3, cert);
            preparedStatement.setString(4, keyInDatabase);
            preparedStatement.setString(5, chain);
            preparedStatement.setString(6, prefix);
            preparedStatement.setString(7, username);
            int res = preparedStatement.executeUpdate();
            if (res > 0) {
                return true;
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        return false;
    }

    public boolean insert_data_default(){
        try {
            // Only into an empty table: the configuration is one row.
            try (Statement st = this.database_.get(1).connection.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM config")) {
                if (rs.next() && rs.getInt(1) > 0) return false;
            }
            PreparedStatement prepare = this.database_.get(1).connection.prepareStatement("INSERT INTO config (" +
                    "panel_port," +
                    "panel_ip,"+
                    "panel_ssl_cert,"+
                    "panel_ssl_cert_key,"+
                    "panel_ssl_origin_cert," +
                    "panel_sessions_prefix," +
                    "panel_username," +
                    "panel_password,"+
                    "panel_mysql_password," +
                    "nginx_installed," +
                    "php_installed," +
                    "mysql_installed," +
                    "kafka_installed) "+
                    "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)");
            prepare.setString(1,"2096");
            prepare.setString(2,"127.0.0.1");
            prepare.setString(3,"");
            prepare.setString(4,"");
            prepare.setString(5,"");
            prepare.setString(6, org.daemoxcp.web.system.Product.SLUG + "-");
            // No default credentials: no panel password, and the MySQL root
            // password is set from the menu (it goes in the secrets file, not here).
            prepare.setString(7,"Admin");
            prepare.setString(8,"");
            prepare.setString(9,"");
            prepare.setInt(10, 0);
            prepare.setInt(11, 0);
            prepare.setInt(12, 0);
            prepare.setInt(13, 0);
            Integer result_count = prepare.executeUpdate();
            if(result_count > 0)
                return true;
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        return false;
    }

    public boolean setServiceInstalled(String service, boolean installed) {
        String column;
        switch (service.toLowerCase()) {
            case "nginx": column = "nginx_installed"; break;
            case "php": column = "php_installed"; break;
            case "mysql": column = "mysql_installed"; break;
            case "kafka": column = "kafka_installed"; break;
            default: return false;
        }
        try {
            PreparedStatement prepare = this.database_.get(1).connection.prepareStatement(
                    "UPDATE config SET " + column + " = ? WHERE id = 1");
            prepare.setInt(1, installed ? 1 : 0);
            return prepare.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("Error updating service status: " + e.getMessage());
            return false;
        }
    }

    public boolean isServiceInstalled(String service) {
        String column;
        switch (service.toLowerCase()) {
            case "nginx": column = "nginx_installed"; break;
            case "php": column = "php_installed"; break;
            case "mysql": column = "mysql_installed"; break;
            case "kafka": column = "kafka_installed"; break;
            default: return false;
        }
        // Closed right away: a read left open holds the file lock and the command
        // --access-code, launched from the console while the panel runs, cannot write.
        try (PreparedStatement prepare = this.database_.get(1).connection.prepareStatement(
                    "SELECT " + column + " FROM config WHERE id = 1");
             ResultSet rs = prepare.executeQuery()) {
            if (rs.next()) {
                return rs.getInt(1) == 1;
            }
        } catch (SQLException e) {
            LOGGER.warning("Error checking service status: " + e.getMessage());
        }
        return false;
    }

    public ResultSet get_data_config(){
        try {
            // Use a DEDICATED short-lived SQLite connection per call (not the single shared one) and
            // return a DISCONNECTED CachedRowSet. Sharing one connection across many concurrent request
            // threads corrupted the config read and blanked the session cookie name -> random 401s
            // (single request = 200, concurrent burst = 401). A private connection per read removes the
            // race entirely; busy_timeout lets a read wait briefly if a write is in progress.
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:database/daemoxcp-web.db")) {
                try (Statement busy = c.createStatement()) { busy.execute("PRAGMA busy_timeout=5000"); }
                try (PreparedStatement prepare = c.prepareStatement("SELECT * FROM config where id = 1");
                     ResultSet rs = prepare.executeQuery()) {
                    javax.sql.rowset.CachedRowSet crs = javax.sql.rowset.RowSetProvider.newFactory().createCachedRowSet();
                    crs.populate(rs);
                    return crs;
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    // ===================== mysql_users: the work part's since stage 2 of ROOT-REDUCTION.md =====================

    /** Whether this database is where the panel's MySQL users live: the work part's (as ownsCloudflare). */
    public volatile boolean ownsMysqlUsers = false;

    /** The root part, once the table is the work part's: its rows as stored, asked to it; null when it does not answer. */
    public static volatile java.util.function.Supplier<org.json.JSONArray> mysqlUsersFromWorkPart = null;

    /** True when this process reads and writes mysql_users itself; otherwise the work part has them. */
    public boolean mysqlUsersLocal() {
        return ownsMysqlUsers || (mysqlUsersFromWorkPart == null && org.daemoxcp.web.system.WorkTables.here(get_connection(), "mysql_users"));
    }

    /** The work part creates its table on first use; the root part's database never gets a new one. */
    public void ensureMysqlUsersTable() {
        if (ownsMysqlUsers) {
            try (Statement st = get_connection().createStatement()) {
                st.executeUpdate("CREATE TABLE IF NOT EXISTS mysql_users (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL,"
                        + " password TEXT NOT NULL, database_name TEXT NOT NULL, description TEXT DEFAULT '', site TEXT DEFAULT '',"
                        + " created_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
            } catch (SQLException e) {
                LOGGER.warning("ensureMysqlUsersTable error: " + e.getMessage());
            }
        }
        // The column of a table made before, here (the work part's, or the root part's own before the move).
        if (!mysqlUsersSiteChecked) mysqlUsersSiteChecked = addMysqlUsersSite(this);
    }

    /** The column site seen here once: not looked for again at every read. */
    private volatile boolean mysqlUsersSiteChecked = false;

    /**
     * The site that uses each account (MYSQL-ACCOUNT-CERTS.md stage 2, 19/12/2026): a column added to a table made
     * before, the work part's or, before the move, the root part's own (WorkPart.moveTables), so that it moves whole.
     * Empty is no site. Quiet when the column is there.
     */
    public static boolean addMysqlUsersSite(DatabaseManager db) {
        Connection c = db.get_connection();
        if (!org.daemoxcp.web.system.WorkTables.here(c, "mysql_users")) return false;
        try (Statement st = c.createStatement()) {
            boolean has = false;
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(mysql_users)")) {
                while (rs.next()) if ("site".equals(rs.getString("name"))) has = true;
            }
            if (!has) {
                st.executeUpdate("ALTER TABLE mysql_users ADD COLUMN site TEXT DEFAULT ''");
                LOGGER.info("DONE: mysql_users: the column site added (the site that uses each account; empty for those of before)");
            }
            return true;
        } catch (SQLException e) {
            LOGGER.warning("mysql_users: the column site not added: " + e.getMessage());
            return false;
        }
    }

    /**
     * The panel's MySQL users as stored (password encrypted), newest first: from here, or from the work part. The root
     * part's readers that stay (the report's counts, Kafka, the SQL import, the site users' grants) use this. Empty when
     * the work part does not answer: they say no user, nothing falls back.
     */
    public java.util.List<org.json.JSONObject> mysqlUserRows() {
        java.util.List<org.json.JSONObject> rows = mysqlUserRowsRead();
        return rows == null ? new java.util.ArrayList<>() : rows;
    }

    /**
     * The same, or null when they could not be read: the work part silent, an SQL error (MAIL-PARITY.md stage 6, from
     * DaemoxCP Mail's pull request 354). Until 18/12/2026 both were no rows, and the home page counted 0 users and 0
     * databases.
     */
    public java.util.List<org.json.JSONObject> mysqlUserRowsRead() {
        java.util.List<org.json.JSONObject> out = new java.util.ArrayList<>();
        if (!mysqlUsersLocal()) {
            java.util.function.Supplier<org.json.JSONArray> remote = mysqlUsersFromWorkPart;
            org.json.JSONArray rows = remote == null ? null : remote.get();
            if (rows == null) return null;
            for (int i = 0; i < rows.length(); i++) out.add(rows.getJSONObject(i));
            out.sort((a, b) -> {
                int c = b.optString("created_at").compareTo(a.optString("created_at"));
                return c != 0 ? c : Integer.compare(b.optInt("id"), a.optInt("id"));
            });
            return out;
        }
        ensureMysqlUsersTable();
        try (PreparedStatement ps = get_connection().prepareStatement(
                "SELECT id, username, password, database_name, description, site, created_at FROM mysql_users ORDER BY created_at DESC, id DESC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new org.json.JSONObject().put("id", rs.getInt(1)).put("username", nz(rs.getString(2)))
                        .put("password", nz(rs.getString(3))).put("database_name", nz(rs.getString(4)))
                        .put("description", nz(rs.getString(5))).put("site", nz(rs.getString(6))).put("created_at", nz(rs.getString(7))));
            }
        } catch (SQLException e) {
            LOGGER.warning("Error reading MySQL users: " + e.getMessage());
            return null;
        }
        return out;
    }

    private static String nz(String s) { return s == null ? "" : s; }

    /** Why a write of the root part's is refused once the table is the work part's. */
    static final String MYSQL_USERS_MOVED = "the panel's MySQL users are the work part's";

    private boolean mysqlUsersWritable() {
        if (mysqlUsersLocal()) { ensureMysqlUsersTable(); return true; }
        LOGGER.warning("MySQL users not written here: " + MYSQL_USERS_MOVED);
        return false;
    }

    public boolean insertMysqlUser(String username, String password, String databaseName, String description) {
        return insertMysqlUser(username, password, databaseName, description, "");
    }

    /** The same, with the site that uses the account (its folder's name; empty for none). */
    public boolean insertMysqlUser(String username, String password, String databaseName, String description, String site) {
        if (!mysqlUsersWritable()) return false;
        try {
            PreparedStatement preparedStatement = this.database_.get(1).connection.prepareStatement(
                    "INSERT INTO mysql_users (username, password, database_name, description, site) VALUES (?, ?, ?, ?, ?)"
            );
            preparedStatement.setString(1, username);
            // Encrypted: the panel still needs it (SQL import, Debezium), but in the database it is not readable.
            preparedStatement.setString(2, org.daemoxcp.web.security.DataCrypto.encrypt(password));
            preparedStatement.setString(3, databaseName);
            preparedStatement.setString(4, description != null ? description : "");
            preparedStatement.setString(5, site != null ? site : "");

            int result = preparedStatement.executeUpdate();
            return result > 0;
        } catch (SQLException e) {
            LOGGER.warning("Error inserting MySQL user: " + e.getMessage());
            return false;
        }
    }

    /** Only where the table is local (the work part's handlers, or the root part before the move). */
    public ResultSet getMysqlUsers() {
        if (!mysqlUsersLocal()) return null;
        ensureMysqlUsersTable();
        try {
            PreparedStatement preparedStatement = this.database_.get(1).connection.prepareStatement(
                    "SELECT * FROM mysql_users ORDER BY created_at DESC"
            );
            return preparedStatement.executeQuery();
        } catch (SQLException e) {
            LOGGER.warning("Error getting MySQL users: " + e.getMessage());
            return null;
        }
    }

    /**
     * The password of a panel MySQL user, in clear text, for whoever must connect as that user
     * (SQL import, Debezium connector). Never toward the browser. "" if the pair is not there.
     */
    public String mysqlUserPassword(String username, String databaseName) {
        if (!mysqlUsersLocal()) {
            for (org.json.JSONObject r : mysqlUserRows())
                if (r.optString("username").equals(username) && r.optString("database_name").equals(databaseName))
                    return org.daemoxcp.web.security.DataCrypto.reveal(r.optString("password"));
            return "";
        }
        try (ResultSet rs = getMysqlUser(username, databaseName)) {
            if (rs != null && rs.next()) {
                String stored = rs.getString("password");
                return stored == null ? "" : org.daemoxcp.web.security.DataCrypto.reveal(stored);
            }
        } catch (SQLException e) {
            LOGGER.warning("Error reading MySQL user password: " + e.getMessage());
        }
        return "";
    }

    public ResultSet getMysqlUser(String username, String databaseName) {
        try {
            PreparedStatement preparedStatement = this.database_.get(1).connection.prepareStatement(
                    "SELECT * FROM mysql_users WHERE username = ? AND database_name = ?"
            );
            preparedStatement.setString(1, username);
            preparedStatement.setString(2, databaseName);
            return preparedStatement.executeQuery();
        } catch (SQLException e) {
            LOGGER.warning("Error getting MySQL user: " + e.getMessage());
            return null;
        }
    }

    // ---------- generic panel settings (key/value) ----------

    /**
     * The names and values the settings had until 24/11/2026 (r26): the table was
     * {@code impostazioni(chiave, valore, aggiornato)}, some names and the report's values were Italian.
     * {old name, new name}.
     */
    static final String[][] LEGACY_SETTING_NAMES = {
            {"smtp_mittente", "smtp_sender"}, {"smtp_nome", "smtp_sender_name"},
            {"smtp_sicurezza", "smtp_security"}, {"smtp_utente", "smtp_user"}};
    /**
     * {setting, old value, new value}. The last one, 25/11/2026: until then an empty sender name was saved as the Italian
     * "Pannello web"; now it stays empty, and the message carries the panel's name in the language of the report.
     */
    static final String[][] LEGACY_SETTING_VALUES = {
            {"report_freq", "giornaliero", "daily"}, {"report_freq", "settimanale", "weekly"},
            {"report_freq", "mensile", "monthly"}, {"smtp_security", "nessuna", "none"},
            {"report_last_result", "riuscito", "succeeded"}, {"smtp_sender_name", "Pannello web", ""}};

    private boolean settingsReady = false;

    /**
     * A key/value table for the settings that do not deserve a column of their own.
     *
     * <p>Created at the first read instead of in the initial schema: panels already installed
     * do not go through the original {@code CREATE TABLE}, and a table that exists only on new
     * installations is a table that is missing exactly where the code has been running longest.
     * Before creating it, the table with its earlier name is moved over: creating an empty one first
     * would leave the old settings behind.
     */
    public synchronized void ensureSettingsTable() {
        if (settingsReady) return;
        migrateLegacySettings(get_connection());
        try (PreparedStatement stmt = get_connection().prepareStatement(
                "CREATE TABLE IF NOT EXISTS settings (" +
                "name TEXT PRIMARY KEY," +
                "value TEXT DEFAULT ''," +
                "updated_at DATETIME DEFAULT CURRENT_TIMESTAMP" +
                ");")) {
            stmt.executeUpdate();
            settingsReady = true;
        } catch (SQLException e) {
            LOGGER.warning("ensureSettingsTable error: " + e.getMessage());
        }
    }

    /**
     * r26, 24/11/2026: {@code impostazioni(chiave, valore, aggiornato)} becomes settings(name, value, updated_at), and
     * the Italian names and values of the report take their English ones. Every step checks first, so a second run, or
     * a run after one stopped half way, does only what is left; where an old name and its new one are both there, the
     * new one wins.
     */
    public static void migrateLegacySettings(Connection c) {
        try {
            boolean old = tableExists(c, "impostazioni"), now = tableExists(c, "settings");
            if (old && !now) {
                sql(c, "ALTER TABLE impostazioni RENAME TO settings");
            } else if (old) {
                java.util.Set<String> oldColumns = columns(c, "impostazioni");
                if (oldColumns.contains("chiave")) {
                    renameSettingsColumns(c);
                    sql(c, "INSERT OR IGNORE INTO settings (name, value, updated_at) SELECT chiave, valore, aggiornato FROM impostazioni");
                }
                sql(c, "DROP TABLE impostazioni");
            }
            if (!tableExists(c, "settings")) return;
            renameSettingsColumns(c);
            for (String[] n : LEGACY_SETTING_NAMES) {
                try (PreparedStatement p = c.prepareStatement(
                        "UPDATE settings SET name = ? WHERE name = ? AND NOT EXISTS (SELECT 1 FROM settings WHERE name = ?)")) {
                    p.setString(1, n[1]); p.setString(2, n[0]); p.setString(3, n[1]);
                    p.executeUpdate();
                }
                try (PreparedStatement p = c.prepareStatement("DELETE FROM settings WHERE name = ?")) {
                    p.setString(1, n[0]);
                    p.executeUpdate();
                }
            }
            for (String[] v : LEGACY_SETTING_VALUES) {
                try (PreparedStatement p = c.prepareStatement("UPDATE settings SET value = ? WHERE name = ? AND value = ?")) {
                    p.setString(1, v[2]); p.setString(2, v[0]); p.setString(3, v[1]);
                    p.executeUpdate();
                }
            }
            // "fallito: <the error>" -> "failed: <the error>"
            sql(c, "UPDATE settings SET value = 'failed:' || substr(value, 9) WHERE name = 'report_last_result' AND value LIKE 'fallito:%'");
        } catch (SQLException e) {
            LOGGER.warning("[SettingsMigration] LEFT: the settings keep their earlier names for now: " + e.getMessage());
        }
    }

    private static void renameSettingsColumns(Connection c) throws SQLException {
        java.util.Set<String> have = columns(c, "settings");
        String[][] renames = {{"chiave", "name"}, {"valore", "value"}, {"aggiornato", "updated_at"}};
        for (String[] r : renames)
            if (have.contains(r[0]) && !have.contains(r[1])) sql(c, "ALTER TABLE settings RENAME COLUMN " + r[0] + " TO " + r[1]);
    }

    private static boolean tableExists(Connection c, String table) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            p.setString(1, table);
            try (ResultSet r = p.executeQuery()) { return r.next(); }
        }
    }

    private static java.util.Set<String> columns(Connection c, String table) throws SQLException {
        java.util.Set<String> have = new java.util.HashSet<>();
        // the table name is one of two constants of this class, never an input
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) have.add(rs.getString("name"));
        }
        return have;
    }

    private static void sql(Connection c, String statement) throws SQLException {
        try (Statement st = c.createStatement()) { st.execute(statement); }
    }

    /** The value of a setting, or the default if there is none. */
    public String setting(String key, String fallback) {
        ensureSettingsTable();
        try (PreparedStatement stmt = get_connection().prepareStatement(
                "SELECT value FROM settings WHERE name = ?")) {
            stmt.setString(1, key);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    String v = rs.getString("value");
                    return v == null ? fallback : v;
                }
            }
        } catch (SQLException e) {
            LOGGER.warning("setting(" + key + ") error: " + e.getMessage());
        }
        return fallback;
    }

    /** Writes a setting. Returns false if it was not written, without pretending it was. */
    public boolean saveSetting(String key, String value) {
        ensureSettingsTable();
        try (PreparedStatement stmt = get_connection().prepareStatement(
                "INSERT INTO settings (name, value, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP) " +
                "ON CONFLICT(name) DO UPDATE SET value = excluded.value, updated_at = CURRENT_TIMESTAMP")) {
            stmt.setString(1, key);
            stmt.setString(2, value == null ? "" : value);
            return stmt.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("saveSetting(" + key + ") error: " + e.getMessage());
            return false;
        }
    }

    /** Removes a setting: whoever reads it afterwards finds the default. */
    public boolean deleteSetting(String key) {
        ensureSettingsTable();
        try (PreparedStatement stmt = get_connection().prepareStatement(
                "DELETE FROM settings WHERE name = ?")) {
            stmt.setString(1, key);
            stmt.executeUpdate();
            return true;
        } catch (SQLException e) {
            LOGGER.warning("deleteSetting(" + key + ") error: " + e.getMessage());
            return false;
        }
    }

    // ===================== MySQL client certificates (history in the DB) =====================

    /** Creates the table if missing (auto-heal, like the others). Every generated client cert ends up here. */
    public void ensureClientCertTable() {
        try (PreparedStatement stmt = get_connection().prepareStatement(
                "CREATE TABLE IF NOT EXISTS mysql_client_certs (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "username TEXT DEFAULT ''," +
                "cert_dir TEXT DEFAULT ''," +
                "cert_path TEXT DEFAULT ''," +
                "key_path TEXT DEFAULT ''," +
                "ca_path TEXT DEFAULT ''," +
                "subject TEXT DEFAULT ''," +
                "issuer TEXT DEFAULT ''," +
                "serial TEXT DEFAULT ''," +
                "created_at DATETIME," +
                "expires_at DATETIME," +
                "cert_pem TEXT DEFAULT ''," +
                "key_pem TEXT DEFAULT ''," +
                "ca_pem TEXT DEFAULT ''," +
                "generated_at DATETIME DEFAULT CURRENT_TIMESTAMP" +
                ");")) {
            stmt.executeUpdate();
        } catch (SQLException e) {
            LOGGER.warning("ensureClientCertTable error: " + e.getMessage());
        }
    }

    /** Saves a generated client certificate: metadata + PEM content (cert/key/CA). */
    public boolean insertClientCert(String username, String certDir, String certPath, String keyPath, String caPath,
                                    String subject, String issuer, String serial, String createdAt, String expiresAt,
                                    String certPem, String keyPem, String caPem) {
        ensureClientCertTable();
        try (PreparedStatement ps = get_connection().prepareStatement(
                "INSERT INTO mysql_client_certs " +
                "(username, cert_dir, cert_path, key_path, ca_path, subject, issuer, serial, created_at, expires_at, cert_pem, key_pem, ca_pem) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            String[] vals = {username, certDir, certPath, keyPath, caPath, subject, issuer, serial, createdAt, expiresAt, certPem, keyPem, caPem};
            for (int i = 0; i < vals.length; i++) ps.setString(i + 1, vals[i] != null ? vals[i] : "");
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("insertClientCert error: " + e.getMessage());
            return false;
        }
    }

    /** A saved client certificate: {username, cert_pem}, or null. */
    public String[] getClientCert(int id) {
        ensureClientCertTable();
        try (PreparedStatement ps = get_connection().prepareStatement("SELECT username, cert_pem FROM mysql_client_certs WHERE id = ?")) {
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new String[]{rs.getString(1), rs.getString(2)} : null;
            }
        } catch (SQLException e) {
            LOGGER.warning("getClientCert error: " + e.getMessage());
            return null;
        }
    }

    /** Client certificate history (no private key; the certificate, which is public), most recent first. */
    public ResultSet getClientCerts() {
        ensureClientCertTable();
        try {
            PreparedStatement ps = get_connection().prepareStatement(
                "SELECT id, username, cert_dir, cert_path, key_path, ca_path, subject, issuer, serial, " +
                "created_at, expires_at, generated_at, cert_pem FROM mysql_client_certs ORDER BY id DESC");
            return ps.executeQuery();
        } catch (SQLException e) {
            LOGGER.warning("getClientCerts error: " + e.getMessage());
            return null;
        }
    }

    /**
     * The saved client certificates whose key the database still holds (the SSL page kept it in clear until 19/12/2026):
     * {id, cert_pem} each; null when the table could not be read.
     */
    public java.util.List<String[]> clientCertsWithKeys() {
        ensureClientCertTable();
        java.util.List<String[]> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = get_connection().prepareStatement(
                "SELECT id, cert_pem FROM mysql_client_certs WHERE key_pem <> '' OR key_path <> '' ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(new String[]{String.valueOf(rs.getInt(1)), rs.getString(2)});
            return out;
        } catch (SQLException e) {
            LOGGER.warning("clientCertsWithKeys error: " + e.getMessage());
            return null;
        }
    }

    /**
     * Every saved client certificate: {username, cert_pem} each (MysqlAccountCert.revokeOutside); null when the table
     * could not be read.
     */
    public java.util.List<String[]> clientCertPems() {
        ensureClientCertTable();
        java.util.List<String[]> out = new java.util.ArrayList<>();
        try (PreparedStatement ps = get_connection().prepareStatement("SELECT username, cert_pem FROM mysql_client_certs ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(new String[]{rs.getString(1), rs.getString(2)});
            return out;
        } catch (SQLException e) {
            LOGGER.warning("clientCertPems error: " + e.getMessage());
            return null;
        }
    }

    // ===================== MySQL accounts made by hand, bound to their own certificate =====================

    /**
     * Creates the table if missing: the MySQL accounts made by hand that the owner bound to a certificate of their own
     * (MysqlBoundAccounts, MYSQL-ACCOUNT-CERTS.md 3.1), with what each host required before as JSON, for the way back.
     */
    public void ensureBoundAccountTable() {
        try (PreparedStatement stmt = get_connection().prepareStatement(
                "CREATE TABLE IF NOT EXISTS mysql_bound_accounts (" +
                "username TEXT PRIMARY KEY," +
                "previous TEXT NOT NULL DEFAULT '{}'," +
                "bound_at DATETIME DEFAULT CURRENT_TIMESTAMP" +
                ");")) {
            stmt.executeUpdate();
        } catch (SQLException e) {
            LOGGER.warning("ensureBoundAccountTable error: " + e.getMessage());
        }
    }

    /** The bound accounts, user to what each host required before (JSON); null when the table could not be read. */
    public java.util.Map<String, String> boundAccounts() {
        ensureBoundAccountTable();
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        try (PreparedStatement ps = get_connection().prepareStatement("SELECT username, previous FROM mysql_bound_accounts ORDER BY username");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.put(rs.getString(1), rs.getString(2));
            return out;
        } catch (SQLException e) {
            LOGGER.warning("boundAccounts error: " + e.getMessage());
            return null;
        }
    }

    /** Keeps an account as bound; false when it already is (the primary key refuses it) or the row was not written. */
    public boolean bindAccount(String username, String previous) {
        ensureBoundAccountTable();
        try (PreparedStatement ps = get_connection().prepareStatement("INSERT INTO mysql_bound_accounts (username, previous) VALUES (?, ?)")) {
            ps.setString(1, username);
            ps.setString(2, previous);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            LOGGER.warning("bindAccount error: " + e.getMessage());
            return false;
        }
    }

    /** Removes a bound account's row; true when the table answered, whether or not the row was there. */
    public boolean unbindAccount(String username) {
        ensureBoundAccountTable();
        try (PreparedStatement ps = get_connection().prepareStatement("DELETE FROM mysql_bound_accounts WHERE username = ?")) {
            ps.setString(1, username);
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            LOGGER.warning("unbindAccount error: " + e.getMessage());
            return false;
        }
    }

    /** The statement that rebuilds the file (clearClientCertKeys); only a test changes it. */
    public static volatile String rebuild = "VACUUM";

    /**
     * The client certificates' keys out of the database (MysqlOldClientCerts, 19/12/2026): emptied with SQLite's
     * secure_delete on (the bytes freed are overwritten), then the file rebuilt (VACUUM) and the write-ahead log written
     * back and emptied, so no copy of a key stays in the files. On a connection of its own: a statement another task
     * left open on the shared one would stop VACUUM ("SQL statements in progress"). Null when all of it was done,
     * otherwise what was not: starting with "NOT emptied" when the keys are all still there. Safe to run again.
     */
    public String clearClientCertKeys() {
        ensureClientCertTable();
        Database d = database_.get(1);
        if (d == null || d.url == null) return "NOT emptied (no database)";
        try (Connection c = DriverManager.getConnection(d.url)) {
            try (Statement st = c.createStatement()) {
                st.execute("PRAGMA busy_timeout = 5000");
                st.execute("PRAGMA secure_delete = ON");
                st.executeUpdate("UPDATE mysql_client_certs SET key_pem = '', key_path = '' WHERE key_pem <> '' OR key_path <> ''");
            } catch (SQLException e) {
                LOGGER.warning("clearClientCertKeys error: " + e.getMessage());
                return "NOT emptied (" + e.getMessage() + ")";
            }
            java.util.List<String> left = new java.util.ArrayList<>();
            try (Statement st = c.createStatement()) {
                st.execute(rebuild);
            } catch (SQLException e) {
                left.add("the file not rebuilt (" + e.getMessage() + ")");
            }
            // Always, even when VACUUM failed: until the log is written back, the main file keeps its pages of before.
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                // busy = 1: another connection's read kept the log from being written back whole
                if (rs.next() && rs.getInt(1) != 0) left.add("the write-ahead log not yet written back (in use)");
            } catch (SQLException e) {
                left.add("the write-ahead log not written back (" + e.getMessage() + ")");
            }
            return left.isEmpty() ? null : "emptied, " + String.join(", ", left);
        } catch (SQLException e) {
            return "NOT emptied (" + e.getMessage() + ")";
        }
    }

    public String getMysqlDescriptionByDatabase(String databaseName) {
        if (!mysqlUsersLocal()) {
            for (org.json.JSONObject r : mysqlUserRows())
                if (r.optString("database_name").equals(databaseName) && !r.optString("description").isEmpty()) return r.optString("description");
            return "";
        }
        try (PreparedStatement ps = this.database_.get(1).connection.prepareStatement(
                    "SELECT description FROM mysql_users WHERE database_name = ? AND description IS NOT NULL AND description != '' LIMIT 1"
            )) {
            ps.setString(1, databaseName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getString("description");
            }
        } catch (SQLException e) {
            LOGGER.warning("Error getting MySQL description: " + e.getMessage());
        }
        return "";
    }

    /** The MySQL root password: in root's secrets file, not in the database. */
    public boolean updateMySQLPassword(String newPassword) {
        try {
            org.daemoxcp.web.security.PanelSecrets.setMysqlRootPassword(newPassword);
            return true;
        } catch (RuntimeException e) {
            LOGGER.warning("MySQL root password not saved: " + e.getMessage());
            return false;
        }
    }

    /** Whether the user and database pair is in the panel's list. */
    public boolean mysqlUserExists(String username, String databaseName) throws SQLException {
        if (!mysqlUsersLocal()) {
            for (org.json.JSONObject r : mysqlUserRows())
                if (r.optString("username").equals(username) && r.optString("database_name").equals(databaseName)) return true;
            return false;
        }
        ensureMysqlUsersTable();
        try (PreparedStatement ps = this.database_.get(1).connection.prepareStatement(
                "SELECT 1 FROM mysql_users WHERE username = ? AND database_name = ?")) {
            ps.setString(1, username);
            ps.setString(2, databaseName);
            try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
        }
    }

    /** The MySQL user of a database in the list (the most recent, if there were more than one), or null. */
    public String mysqlUserOfDatabase(String databaseName) throws SQLException {
        if (!mysqlUsersLocal()) {
            for (org.json.JSONObject r : mysqlUserRows()) if (r.optString("database_name").equals(databaseName)) return r.optString("username");
            return null;
        }
        ensureMysqlUsersTable();
        try (PreparedStatement ps = this.database_.get(1).connection.prepareStatement(
                "SELECT username FROM mysql_users WHERE database_name = ? ORDER BY created_at DESC, id DESC LIMIT 1")) {
            ps.setString(1, databaseName);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
        }
    }

    public boolean deleteMysqlUser(String username, String databaseName) {
        if (!mysqlUsersWritable()) return false;
        try {
            PreparedStatement preparedStatement = this.database_.get(1).connection.prepareStatement(
                    "DELETE FROM mysql_users WHERE username = ? AND database_name = ?"
            );
            preparedStatement.setString(1, username);
            preparedStatement.setString(2, databaseName);

            int result = preparedStatement.executeUpdate();
            return result > 0;
        } catch (SQLException e) {
            LOGGER.warning("Error deleting MySQL user: " + e.getMessage());
            return false;
        }
    }

    /**
     * Clear all MySQL users from SQLite (used when MySQL is reinstalled)
     */
    public boolean clearAllMysqlUsers() {
        if (!mysqlUsersLocal()) {
            // The table is the work part's: the console asks for it to be emptied at the panel's next start (WorkPart).
            return org.daemoxcp.web.system.WorkPart.askToClearMysqlUsers();
        }
        try {
            PreparedStatement preparedStatement = this.database_.get(1).connection.prepareStatement(
                    "DELETE FROM mysql_users"
            );
            preparedStatement.executeUpdate();
            LOGGER.info("All MySQL users cleared from panel database");
            return true;
        } catch (SQLException e) {
            LOGGER.warning("Error clearing MySQL users: " + e.getMessage());
            return false;
        }
    }
    public boolean updateMysqlUserPassword(String username, String databaseName, String newPassword) {
        if (!mysqlUsersWritable()) return false;
        try {
            PreparedStatement preparedStatement = this.database_.get(1).connection.prepareStatement(
                    "UPDATE mysql_users SET password = ? WHERE username = ? AND database_name = ?"
            );
            preparedStatement.setString(1, org.daemoxcp.web.security.DataCrypto.encrypt(newPassword));
            preparedStatement.setString(2, username);
            preparedStatement.setString(3, databaseName);

            int result = preparedStatement.executeUpdate();
            return result > 0;
        } catch (SQLException e) {
            LOGGER.warning("Error updating MySQL user password: " + e.getMessage());
            return false;
        }
    }

    /** The site that uses an account (its folder's name; empty for none): true when its row was there. */
    public boolean setMysqlUserSite(String username, String site) {
        if (!mysqlUsersWritable()) return false;
        try (PreparedStatement ps = get_connection().prepareStatement("UPDATE mysql_users SET site = ? WHERE username = ?")) {
            ps.setString(1, site == null ? "" : site);
            ps.setString(2, username);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("Error setting a MySQL user's site: " + e.getMessage());
            return false;
        }
    }

    /**
     * The site of an account that has none, as the update from FreeBSD Web Panel found it (SitesBeforeUpdate): true when
     * given. One with a site already keeps it: only its owner changes it, on the databases page.
     */
    public boolean setMysqlUserSiteIfNone(String username, String site) {
        if (!mysqlUsersWritable()) return false;
        try (PreparedStatement ps = get_connection().prepareStatement(
                "UPDATE mysql_users SET site = ? WHERE username = ? AND (site IS NULL OR site = '')")) {
            ps.setString(1, site);
            ps.setString(2, username);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("Error giving a MySQL user of before its site: " + e.getMessage());
            return false;
        }
    }

    /** A site deleted: the accounts it used no longer have a site. How many; -1 on an error. */
    public int clearMysqlUsersSite(String site) {
        if (!mysqlUsersWritable()) return -1;
        try (PreparedStatement ps = get_connection().prepareStatement("UPDATE mysql_users SET site = '' WHERE site = ?")) {
            ps.setString(1, site);
            return ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.warning("Error clearing a site from the MySQL users: " + e.getMessage());
            return -1;
        }
    }

    public boolean updateMysqlUserDescription(String username, String databaseName, String newDescription) {
        if (!mysqlUsersWritable()) return false;
        try {
            PreparedStatement preparedStatement = this.database_.get(1).connection.prepareStatement(
                    "UPDATE mysql_users SET description = ? WHERE username = ? AND database_name = ?"
            );
            preparedStatement.setString(1, newDescription);
            preparedStatement.setString(2, username);
            preparedStatement.setString(3, databaseName);

            int result = preparedStatement.executeUpdate();
            return result > 0;
        } catch (SQLException e) {
            LOGGER.warning("Error updating MySQL user description: " + e.getMessage());
            return false;
        }
    }

    /** How many MySQL users the panel made, or null when they could not be read (never 0 in its place). */
    public Integer countMysqlUsers() {
        if (!mysqlUsersLocal()) {
            java.util.List<org.json.JSONObject> rows = mysqlUserRowsRead();
            return rows == null ? null : rows.size();
        }
        // The table made on first use, as mysqlUserRowsRead: a table not made yet is no user, not an unread count.
        ensureMysqlUsersTable();
        try (PreparedStatement preparedStatement = this.database_.get(1).connection.prepareStatement(
                    "SELECT COUNT(*) as count FROM mysql_users");
             ResultSet rs = preparedStatement.executeQuery()) {
            if (rs.next()) {
                return rs.getInt("count");
            }
        } catch (SQLException e) {
            LOGGER.warning("Error counting MySQL users: " + e.getMessage());
        }
        return null;
    }

    /** How many databases the panel's MySQL users have, or null when they could not be read (never 0 in its place). */
    public Integer countMysqlDatabases() {
        if (!mysqlUsersLocal()) {
            java.util.List<org.json.JSONObject> rows = mysqlUserRowsRead();
            if (rows == null) return null;
            java.util.Set<String> dbs = new java.util.HashSet<>();
            for (org.json.JSONObject r : rows) dbs.add(r.optString("database_name"));
            return dbs.size();
        }
        // The table made on first use, as mysqlUserRowsRead: a table not made yet is no user, not an unread count.
        ensureMysqlUsersTable();
        try (PreparedStatement preparedStatement = this.database_.get(1).connection.prepareStatement(
                    "SELECT COUNT(DISTINCT database_name) as count FROM mysql_users");
             ResultSet rs = preparedStatement.executeQuery()) {
            if (rs.next()) {
                return rs.getInt("count");
            }
        } catch (SQLException e) {
            LOGGER.warning("Error counting MySQL databases: " + e.getMessage());
        }
        return null;
    }

    // ============== PANEL ADMIN METHODS ==============

    /** The panel's own tables, and the sign-in's database with its tables (AuthDatabase, auth.db). */
    public void ensureAuthTablesExist() {
        this.database_.get(1).ensureAuthTablesExist();
        org.daemoxcp.web.security.AuthDatabase.connection();
    }

    /** The sign-in's database: the administrators are there since 26/11/2026 (AuthDatabase). */
    private static Connection auth() {
        return org.daemoxcp.web.security.AuthDatabase.connection();
    }

    /**
     * Get admin by username
     */
    public ResultSet getAdminByUsername(String username) {
        try {
            PreparedStatement stmt = auth().prepareStatement(
                    "SELECT * FROM panel_admin WHERE username = ?");
            stmt.setString(1, username);
            return stmt.executeQuery();
        } catch (SQLException e) {
            LOGGER.warning("Error getting admin: " + e.getMessage());
            return null;
        }
    }

    /**
     * Get admin by ID
     */
    public ResultSet getAdminById(int adminId) {
        try {
            PreparedStatement stmt = auth().prepareStatement(
                    "SELECT * FROM panel_admin WHERE id = ?");
            stmt.setInt(1, adminId);
            return stmt.executeQuery();
        } catch (SQLException e) {
            LOGGER.warning("Error getting admin by id: " + e.getMessage());
            return null;
        }
    }

    // ============== LANGUAGE METHODS ==============

    /** The language saved by the administrator (it, en), or null if they never chose one. */
    public String getAdminLanguage(String username) {
        return org.daemoxcp.web.security.AuthStore.adminLanguage(username);
    }

    /** The panel's language: that of the first administrator who chose one (the console's, ConsoleLanguage), or null. */
    public String getPanelLanguage() {
        try (PreparedStatement p = auth().prepareStatement(
                "SELECT language FROM panel_admin WHERE language IS NOT NULL ORDER BY id LIMIT 1");
             ResultSet rs = p.executeQuery()) {
            if (rs.next()) {
                String language = rs.getString("language");
                return org.daemoxcp.web.i18n.I18n.LANGUAGES.contains(language) ? language : null;
            }
        } catch (SQLException e) {
            // No table yet (a panel not installed): no language.
        }
        return null;
    }

    /** Saves the chosen language: only one of the panel's languages. */
    public boolean setAdminLanguage(String username, String language) {
        return org.daemoxcp.web.security.AuthStore.setAdminLanguage(username, language);
    }

    // ===================== kafka_connectors, kafka_presets: the work part's since stage 4 of ROOT-REDUCTION.md =====================

    /** Whether this database is where Kafka's connectors and presets live: the work part's (as ownsCloudflare). */
    public volatile boolean ownsKafka = false;

    /** The root part, once the tables are the work part's: their rows as stored, asked to it; null when it does not answer. */
    public static volatile java.util.function.Function<String, org.json.JSONArray> kafkaFromWorkPart = null;

    /** True when this process reads and writes Kafka's tables itself; otherwise the work part has them. */
    public boolean kafkaLocal() {
        return ownsKafka || (kafkaFromWorkPart == null && (org.daemoxcp.web.system.WorkTables.here(get_connection(), "kafka_presets")
                || org.daemoxcp.web.system.WorkTables.here(get_connection(), "kafka_connectors")));
    }

    /** The work part creates its tables on first use; the root part's database never gets new ones. */
    public void ensureKafkaTables() {
        if (!ownsKafka) return;
        try (Statement st = get_connection().createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS kafka_connectors (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                        "connector_name TEXT NOT NULL UNIQUE," +
                        "description TEXT DEFAULT ''," +
                        "topic_prefix TEXT DEFAULT ''," +
                        "database_name TEXT DEFAULT ''," +
                        "created_at DATETIME DEFAULT CURRENT_TIMESTAMP" +
                        ");");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS kafka_presets (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                        "preset_name TEXT NOT NULL UNIQUE," +
                        "description TEXT DEFAULT ''," +
                        "conn_type TEXT DEFAULT 'local'," +
                        "base_name TEXT DEFAULT ''," +
                        "db_host TEXT DEFAULT 'localhost'," +
                        "db_port TEXT DEFAULT '3306'," +
                        "db_user TEXT DEFAULT ''," +
                        "db_password TEXT DEFAULT ''," +
                        "db_name TEXT DEFAULT ''," +
                        "topic_prefix TEXT DEFAULT ''," +
                        "ssl_mode TEXT DEFAULT 'disabled'," +
                        "snapshot_mode TEXT DEFAULT 'initial'," +
                        "max_request_size INTEGER DEFAULT 20971520," +
                        "buffer_memory INTEGER DEFAULT 41943040," +
                        "batch_size INTEGER DEFAULT 32768," +
                        "table_include_list TEXT DEFAULT ''," +
                        "table_exclude_list TEXT DEFAULT ''," +
                        "heartbeat_interval INTEGER DEFAULT 5000," +
                        "poll_interval INTEGER DEFAULT 100," +
                        "include_schema_changes INTEGER DEFAULT 1," +
                        "created_at DATETIME DEFAULT CURRENT_TIMESTAMP," +
                        "updated_at DATETIME DEFAULT CURRENT_TIMESTAMP" +
                        ");");
        } catch (SQLException e) {
            LOGGER.warning("ensureKafkaTables error: " + e.getMessage());
        }
        clearLocalPresetPasswords();
    }

    private boolean localPresetPasswordsCleared;

    /**
     * Once per process, on the presets already saved (security review 01/12/2026, F11): a preset for this machine keeps
     * no password (saveKafkaPreset), and one saved by an earlier version may hold a site user's password, which the
     * server added to the form by itself. Removed: its connector logs in with a user of its own.
     */
    private synchronized void clearLocalPresetPasswords() {
        if (localPresetPasswordsCleared) return;
        localPresetPasswordsCleared = true;
        java.util.List<Integer> ids = new java.util.ArrayList<>();
        try (Statement st = get_connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT id, db_host FROM kafka_presets WHERE db_password IS NOT NULL AND db_password <> ''")) {
            while (rs.next()) {
                String h = rs.getString(2);
                if (h == null || h.isBlank() || org.daemoxcp.web.system.DebeziumUser.isLocal(h.trim())) ids.add(rs.getInt(1));
            }
            for (int id : ids) {
                try (PreparedStatement p = get_connection().prepareStatement("UPDATE kafka_presets SET db_password = '' WHERE id = ?")) {
                    p.setInt(1, id);
                    p.executeUpdate();
                }
            }
            if (!ids.isEmpty()) LOGGER.info("[clearLocalPresetPasswords] DONE: the stored password of " + ids.size()
                    + " presets for this machine removed (their connectors log in with a user of their own)");
        } catch (SQLException e) {
            localPresetPasswordsCleared = false;
            LOGGER.warning("[clearLocalPresetPasswords] the passwords of this machine's presets not checked: " + e.getMessage());
        }
    }

    /** The rows of one of Kafka's tables as stored: from here, or from the work part. */
    public java.util.List<org.json.JSONObject> kafkaRows(String table) {
        java.util.List<org.json.JSONObject> out = new java.util.ArrayList<>();
        if (!kafkaLocal()) {
            java.util.function.Function<String, org.json.JSONArray> remote = kafkaFromWorkPart;
            org.json.JSONArray rows = remote == null ? null : remote.apply(table);
            if (rows != null) for (int i = 0; i < rows.length(); i++) out.add(rows.getJSONObject(i));
            return out;
        }
        ensureKafkaTables();
        if (!table.equals("kafka_connectors") && !table.equals("kafka_presets")) return out;
        try (Statement st = get_connection().createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM " + table + " ORDER BY id")) {
            java.sql.ResultSetMetaData md = rs.getMetaData();
            while (rs.next()) {
                org.json.JSONObject r = new org.json.JSONObject();
                for (int c = 1; c <= md.getColumnCount(); c++) {
                    String v = rs.getString(c);
                    if (md.getColumnName(c).equals("id")) r.put("id", rs.getInt(c));
                    else r.put(md.getColumnName(c), v == null ? "" : v);
                }
                out.add(r);
            }
        } catch (SQLException e) {
            LOGGER.warning("Error reading " + table + ": " + e.getMessage());
        }
        return out;
    }

    /** Why a write of the root part's is refused once Kafka's tables are the work part's. */
    static final String KAFKA_MOVED = "Kafka's connectors and presets are the work part's";

    public boolean insertKafkaConnector(String connectorName, String description, String topicPrefix, String databaseName) {
        // The root part's connector creation (until it moves too): the row written by the work part, which checks it.
        if (!kafkaLocal()) return org.daemoxcp.web.system.WorkPart.kafkaConnectorRow("put", new org.json.JSONObject()
                .put("connector_name", connectorName).put("description", description == null ? "" : description)
                .put("topic_prefix", topicPrefix == null ? "" : topicPrefix).put("database_name", databaseName == null ? "" : databaseName));
        ensureKafkaTables();
        try {
            PreparedStatement stmt = this.database_.get(1).connection.prepareStatement(
                "INSERT OR REPLACE INTO kafka_connectors (connector_name, description, topic_prefix, database_name) VALUES (?, ?, ?, ?)");
            stmt.setString(1, connectorName);
            stmt.setString(2, description);
            stmt.setString(3, topicPrefix);
            stmt.setString(4, databaseName);
            return stmt.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("insertKafkaConnector error: " + e.getMessage());
            return false;
        }
    }

    /** Only where the table is local (the work part's handlers, or the root part before the move). */
    public ResultSet getKafkaConnectors() {
        if (!kafkaLocal()) return null;
        ensureKafkaTables();
        try {
            PreparedStatement stmt = this.database_.get(1).connection.prepareStatement(
                "SELECT connector_name, description, topic_prefix, database_name FROM kafka_connectors");
            return stmt.executeQuery();
        } catch (SQLException e) {
            LOGGER.warning("getKafkaConnectors error: " + e.getMessage());
            return null;
        }
    }

    public boolean updateKafkaConnectorDescription(String connectorName, String description) {
        if (!kafkaLocal()) { LOGGER.warning(KAFKA_MOVED); return false; }
        ensureKafkaTables();
        try {
            PreparedStatement stmt = this.database_.get(1).connection.prepareStatement(
                "UPDATE kafka_connectors SET description = ? WHERE connector_name = ?");
            stmt.setString(1, description);
            stmt.setString(2, connectorName);
            return stmt.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("updateKafkaConnectorDescription error: " + e.getMessage());
            return false;
        }
    }

    public boolean deleteKafkaConnector(String connectorName) {
        // The root part's connector deletion (until it moves too): the row removed by the work part.
        if (!kafkaLocal()) return org.daemoxcp.web.system.WorkPart.kafkaConnectorRow("delete",
                new org.json.JSONObject().put("connector_name", connectorName));
        ensureKafkaTables();
        try {
            PreparedStatement stmt = this.database_.get(1).connection.prepareStatement(
                "DELETE FROM kafka_connectors WHERE connector_name = ?");
            stmt.setString(1, connectorName);
            return stmt.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("deleteKafkaConnector error: " + e.getMessage());
            return false;
        }
    }

    // ============ KAFKA PRESETS (preinserimenti connettore) ============

    /**
     * Saves/updates a Debezium connector preset (upsert by preset_name).
     * If db_password arrives empty on an existing preset, the one already saved is kept (this allows editing the other
     * fields without retyping it), but only for the same host, port and user it was typed for: a password goes to no
     * other server than its own (security review 01/12/2026, F11: a preset saved for this machine with a site's user,
     * then saved again with another machine's host, kept the site user's password and the connector sent it there).
     * A preset for this machine keeps no password at all: its connector logs in with a user of its own.
     */
    public boolean saveKafkaPreset(org.json.JSONObject p) {
        if (!kafkaLocal()) { LOGGER.warning(KAFKA_MOVED); return false; }
        ensureKafkaTables();
        try {
            PreparedStatement stmt = this.database_.get(1).connection.prepareStatement(
                "INSERT INTO kafka_presets (preset_name, description, base_name, db_host, db_port, " +
                "db_user, db_password, db_name, topic_prefix, ssl_mode, table_include_list, table_exclude_list, updated_at) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP) " +
                "ON CONFLICT(preset_name) DO UPDATE SET " +
                "description=excluded.description, base_name=excluded.base_name, " +
                "db_host=excluded.db_host, db_port=excluded.db_port, db_user=excluded.db_user, " +
                "db_password=CASE WHEN ?=1 THEN '' WHEN excluded.db_password='' AND excluded.db_host=kafka_presets.db_host " +
                "AND excluded.db_port=kafka_presets.db_port AND excluded.db_user=kafka_presets.db_user " +
                "THEN kafka_presets.db_password ELSE excluded.db_password END, " +
                "db_name=excluded.db_name, topic_prefix=excluded.topic_prefix, ssl_mode=excluded.ssl_mode, " +
                "table_include_list=excluded.table_include_list, table_exclude_list=excluded.table_exclude_list, " +
                "updated_at=CURRENT_TIMESTAMP");
            // The values as KafkaPresets.presetError accepted them: written as they are, never trimmed or filled in.
            stmt.setString(1, p.getString("presetName"));
            stmt.setString(2, p.optString("description", ""));
            stmt.setString(3, p.optString("baseName", ""));
            String presetHost = p.getString("dbHost");
            boolean local = org.daemoxcp.web.system.DebeziumUser.isLocal(presetHost);
            stmt.setString(4, presetHost);
            stmt.setString(5, p.getString("dbPort"));
            stmt.setString(6, p.getString("dbUser"));
            // None ever kept for this machine's MySQL (F11), whoever calls: its connector logs in with a user of its own.
            String presetPassword = local ? "" : p.optString("dbPassword", "");
            // Empty means "keep the saved one" (see the CASE): it stays empty, it is not encrypted.
            stmt.setString(7, presetPassword.isEmpty() ? "" : org.daemoxcp.web.security.DataCrypto.encrypt(presetPassword));
            stmt.setString(8, p.getString("dbName"));
            stmt.setString(9, p.optString("topicPrefix", ""));
            stmt.setString(10, p.getString("sslMode"));
            stmt.setString(11, p.optString("tableIncludeList", ""));
            stmt.setString(12, p.optString("tableExcludeList", ""));
            stmt.setInt(13, local ? 1 : 0);
            stmt.executeUpdate();
            return true;
        } catch (SQLException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "A Kafka preset was not saved", e);
            return false;
        }
    }

    /**
     * The presets, never with their passwords (only whether one is kept), with every other field so the edit form can
     * be filled in again; also what the export writes. Null when they cannot be read (until 06/12/2026 an empty list).
     */
    public org.json.JSONArray listKafkaPresets() {
        if (!kafkaLocal()) { LOGGER.warning(KAFKA_MOVED); return null; }
        ensureKafkaTables();
        org.json.JSONArray arr = new org.json.JSONArray();
        try (ResultSet rs = this.database_.get(1).connection.prepareStatement(
                "SELECT * FROM kafka_presets ORDER BY preset_name COLLATE NOCASE").executeQuery()) {
            while (rs.next()) {
                arr.put(presetRowToJson(rs, false));
            }
        } catch (SQLException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "The Kafka presets were not read", e);
            return null;
        }
        return arr;
    }

    /** The presets' names, or null when they cannot be read: how many there are, and whether one is there. */
    public java.util.List<String> kafkaPresetNames() {
        org.json.JSONArray all = listKafkaPresets();
        if (all == null) return null;
        java.util.List<String> names = new java.util.ArrayList<>();
        for (int i = 0; i < all.length(); i++) names.add(all.getJSONObject(i).optString("presetName"));
        return names;
    }

    /**
     * Preset complete with password: for server-side use ONLY (connector creation).
     * Returns null if not found.
     */
    public org.json.JSONObject getKafkaPreset(String presetName) {
        // The root part's connector creation from a preset (until it moves too): the work part's row, checked.
        if (!kafkaLocal()) {
            for (org.json.JSONObject r : kafkaRows("kafka_presets"))
                if (r.optString("preset_name").equals(presetName)) return presetJsonFromRow(r, true);
            return null;
        }
        ensureKafkaTables();
        try {
            PreparedStatement stmt = this.database_.get(1).connection.prepareStatement(
                "SELECT * FROM kafka_presets WHERE preset_name = ?");
            stmt.setString(1, presetName);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return presetRowToJson(rs, true);
            }
        } catch (SQLException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "A Kafka preset was not read", e);
        }
        return null;
    }

    /** Deletes a preset: 1 deleted, 0 none of that name, -1 not done (until 06/12/2026 the last two were the same). */
    public int deleteKafkaPreset(String presetName) {
        if (!kafkaLocal()) { LOGGER.warning(KAFKA_MOVED); return -1; }
        ensureKafkaTables();
        try (PreparedStatement stmt = this.database_.get(1).connection.prepareStatement(
                "DELETE FROM kafka_presets WHERE preset_name = ?")) {
            stmt.setString(1, presetName);
            return stmt.executeUpdate() > 0 ? 1 : 0;
        } catch (SQLException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "A Kafka preset was not deleted", e);
            return -1;
        }
    }

    /** presetRowToJson for a row as stored, sent by the work part (WorkTables checked it). */
    static org.json.JSONObject presetJsonFromRow(org.json.JSONObject r, boolean includePassword) {
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("id", r.optInt("id"));
        o.put("presetName", r.optString("preset_name"));
        o.put("description", r.optString("description"));
        o.put("baseName", r.optString("base_name"));
        o.put("dbHost", r.optString("db_host"));
        o.put("dbPort", r.optString("db_port"));
        o.put("dbUser", r.optString("db_user"));
        o.put("dbName", r.optString("db_name"));
        o.put("topicPrefix", r.optString("topic_prefix"));
        o.put("sslMode", r.optString("ssl_mode"));
        o.put("tableIncludeList", r.optString("table_include_list"));
        o.put("tableExcludeList", r.optString("table_exclude_list"));
        o.put("updatedAt", r.optString("updated_at"));
        String pw = r.optString("db_password");
        o.put("hasPassword", !pw.isEmpty());
        o.put("local", presetForThisMachine(r.optString("db_host")));
        if (includePassword) o.put("dbPassword", pw.isEmpty() ? "" : org.daemoxcp.web.security.DataCrypto.reveal(pw));
        return o;
    }

    /**
     * A preset for this machine's MySQL (05/12/2026). It keeps no password (F11), and needs none: the panel reads this
     * MySQL as root through its socket, and the connector gets a MySQL user of its own. The page must not ask for one.
     */
    private static boolean presetForThisMachine(String host) {
        return host != null && org.daemoxcp.web.system.DebeziumUser.isLocal(host.trim());
    }

    private static long parseLong(String s) {
        try { return s == null || s.isEmpty() ? 0 : Long.parseLong(s); } catch (NumberFormatException e) { return 0; }
    }

    private org.json.JSONObject presetRowToJson(ResultSet rs, boolean includePassword) throws SQLException {
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("id", rs.getInt("id"));
        o.put("presetName", rs.getString("preset_name"));
        o.put("description", rs.getString("description"));
        o.put("baseName", rs.getString("base_name"));
        o.put("dbHost", rs.getString("db_host"));
        o.put("dbPort", rs.getString("db_port"));
        o.put("dbUser", rs.getString("db_user"));
        o.put("dbName", rs.getString("db_name"));
        o.put("topicPrefix", rs.getString("topic_prefix"));
        o.put("sslMode", rs.getString("ssl_mode"));
        o.put("tableIncludeList", rs.getString("table_include_list"));
        o.put("tableExcludeList", rs.getString("table_exclude_list"));
        o.put("updatedAt", rs.getString("updated_at"));
        String pw = rs.getString("db_password");
        o.put("hasPassword", pw != null && !pw.isEmpty());
        o.put("local", presetForThisMachine(rs.getString("db_host")));
        if (includePassword) o.put("dbPassword", pw != null ? org.daemoxcp.web.security.DataCrypto.reveal(pw) : "");
        return o;
    }

    public org.json.JSONObject getMysqlSslConfigDb() {
        org.json.JSONObject cfg = new org.json.JSONObject();
        try (ResultSet rs = get_data_config()) {
            if (rs.next()) {
                String ph = rs.getString("mysql_public_host");
                String sm = rs.getString("mysql_ssl_mode");
                String ct = rs.getString("mysql_ssl_cert_type");
                String dom = rs.getString("mysql_ssl_domain");
                String port = rs.getString("mysql_ssl_port");
                cfg.put("publicHost", ph != null ? ph : "");
                cfg.put("sslMode", sm != null ? sm : "required");
                cfg.put("verifyServer", rs.getInt("mysql_ssl_verify_server"));
                cfg.put("requireClient", rs.getInt("mysql_ssl_require_client"));
                cfg.put("certType", ct != null ? ct : "selfsigned");
                cfg.put("domain", dom != null ? dom : "");
                cfg.put("port", port != null ? port : "3306");
            }
        } catch (Exception e) {
            LOGGER.warning("getMysqlSslConfigDb error: " + e.getMessage());
        }
        return cfg;
    }

    public boolean updateMysqlSslConfigDb(String publicHost, String sslMode, int verifyServer, int requireClient, String certType, String domain, String port) {
        try {
            PreparedStatement ps = this.database_.get(1).connection.prepareStatement(
                "UPDATE config SET mysql_public_host=?, mysql_ssl_mode=?, mysql_ssl_verify_server=?, mysql_ssl_require_client=?, mysql_ssl_cert_type=?, mysql_ssl_domain=?, mysql_ssl_port=? WHERE id=1");
            ps.setString(1, publicHost);
            ps.setString(2, sslMode);
            ps.setInt(3, verifyServer);
            ps.setInt(4, requireClient);
            ps.setString(5, certType);
            ps.setString(6, domain);
            ps.setString(7, port);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("updateMysqlSslConfigDb error: " + e.getMessage());
            return false;
        }
    }

    public void closeAll() {
        for (Database db : this.database_.values()) {
            db.closeConnections();
        }
        org.daemoxcp.web.security.AuthDatabase.close();
    }

    // ===================== Cloudflare accounts =====================

    public static class CloudflareAccount {
        public int id;
        public String label;
        public String email;
        public String apiToken;
        public String verifiedAt;
        public String createdAt;
    }

    /** Last DB error on the Cloudflare operations (for diagnostics on the UI side). */
    public String lastCloudflareError = null;

    /**
     * Whether this database is where the Cloudflare accounts live: the work part's (ROOT-REDUCTION.md, stage 1). The
     * root part's never is, whatever the mode: it never creates the table, and reads an old one only until the accounts
     * have moved. Then it has none at all: whatever needs Cloudflare asks the work part, which holds the tokens
     * (CloudflareDns, SITES-OUT-OF-ROOT.md stage 6b; until 05/12/2026 root asked for the accounts and used their tokens).
     */
    public volatile boolean ownsCloudflare = false;

    /**
     * The root part, once the accounts are the work part's (set at its start): it reads and writes none, even if a table
     * of them appears here again (written by hand, an older jar).
     */
    public static volatile boolean cloudflareMoved = false;

    /** True if this database has the cf_accounts table (the root part before the move). */
    public boolean cloudflareTableHere() {
        try (ResultSet rs = get_connection().getMetaData().getTables(null, null, "cf_accounts", null)) {
            return rs.next();
        } catch (SQLException | RuntimeException e) {
            return false;
        }
    }

    /** True when this process reads and writes the accounts itself; otherwise the work part has them. */
    private boolean cloudflareLocal() {
        return ownsCloudflare || (!cloudflareMoved && cloudflareTableHere());
    }

    /**
     * Creates the table if missing (auto-heal). If it already exists with a different schema
     * (earlier versions), it adds the missing columns via ALTER TABLE — the
     * "duplicate column" errors are ignored. The columns are added as
     * nullable/with a default to be compatible with tables that already have rows.
     */
    public void ensureCloudflareTable() {
        // The root part of a separated panel never creates it: an old table only gets its columns, to be moved whole.
        if (!ownsCloudflare && !cloudflareTableHere()) return;
        if (ownsCloudflare) try (PreparedStatement stmt = get_connection().prepareStatement(
                "CREATE TABLE IF NOT EXISTS cf_accounts (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "label TEXT DEFAULT ''," +
                "email TEXT DEFAULT ''," +
                "api_token TEXT DEFAULT ''," +
                "verified_at DATETIME," +
                "created_at DATETIME DEFAULT CURRENT_TIMESTAMP" +
                ");")) {
            stmt.executeUpdate();
        } catch (SQLException e) {
            lastCloudflareError = "ensureTable: " + e.getMessage();
            LOGGER.warning("ensureCloudflareTable error: " + e.getMessage());
        }
        // Migration: add the missing columns to an already existing table.
        String[] alters = {
                "ALTER TABLE cf_accounts ADD COLUMN label TEXT DEFAULT ''",
                "ALTER TABLE cf_accounts ADD COLUMN email TEXT DEFAULT ''",
                "ALTER TABLE cf_accounts ADD COLUMN api_token TEXT DEFAULT ''",
                "ALTER TABLE cf_accounts ADD COLUMN verified_at DATETIME",
                "ALTER TABLE cf_accounts ADD COLUMN created_at DATETIME"
        };
        for (String alter : alters) {
            try (PreparedStatement ps = get_connection().prepareStatement(alter)) {
                ps.executeUpdate();
            } catch (SQLException ignored) { /* column already present */ }
        }
    }

    /**
     * The Cloudflare accounts. A database that does not answer is an exception (a 500, the page says it), never no
     * account: until 18/12/2026 it was none, and the Cloudflare page said "no accounts", a site's deletion proposed no
     * DNS record to remove and said nothing, and a certificate was refused for "no account".
     */
    public java.util.List<CloudflareAccount> listCloudflareAccounts() {
        if (!cloudflareLocal()) return new java.util.ArrayList<>();
        ensureCloudflareTable();
        java.util.List<CloudflareAccount> out = new java.util.ArrayList<>();
        try (PreparedStatement stmt = get_connection().prepareStatement(
                "SELECT * FROM cf_accounts ORDER BY id ASC");
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) out.add(mapCloudflareAccount(rs));
        } catch (SQLException e) {
            LOGGER.warning("listCloudflareAccounts error: " + e.getMessage());
            throw new IllegalStateException("the Cloudflare accounts could not be read");
        }
        return out;
    }

    public CloudflareAccount getCloudflareAccount(int id) {
        if (!cloudflareLocal()) return null;
        ensureCloudflareTable();
        try (PreparedStatement stmt = get_connection().prepareStatement(
                "SELECT * FROM cf_accounts WHERE id = ?")) {
            stmt.setInt(1, id);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return mapCloudflareAccount(rs);
            }
        } catch (SQLException e) {
            LOGGER.warning("getCloudflareAccount error: " + e.getMessage());
        }
        return null;
    }

    /** Inserts an already verified account; returns the id or -1. */
    public int addCloudflareAccount(String label, String email, String apiToken) {
        lastCloudflareError = null;
        if (!cloudflareLocal()) { lastCloudflareError = MOVED; return -1; }
        ensureCloudflareTable();
        if (get_connection() == null) { lastCloudflareError = "null DB connection"; return -1; }
        String sql = "INSERT INTO cf_accounts (label, email, api_token, verified_at) " +
                "VALUES (?, ?, ?, CURRENT_TIMESTAMP)";
        try (PreparedStatement stmt = get_connection().prepareStatement(sql,
                java.sql.Statement.RETURN_GENERATED_KEYS)) {
            stmt.setString(1, label);
            stmt.setString(2, email == null ? "" : email);
            stmt.setString(3, org.daemoxcp.web.security.DataCrypto.encrypt(apiToken));
            int affected = stmt.executeUpdate();
            try (ResultSet keys = stmt.getGeneratedKeys()) {
                if (keys.next()) return keys.getInt(1);
            }
            // INSERT succeeded but no generated key: fetch the last rowid
            if (affected > 0) {
                try (PreparedStatement q = get_connection().prepareStatement("SELECT last_insert_rowid()");
                     ResultSet rs = q.executeQuery()) {
                    if (rs.next()) return rs.getInt(1);
                }
            }
            lastCloudflareError = "INSERT without generated id (affected=" + affected + ")";
        } catch (SQLException e) {
            lastCloudflareError = e.getMessage();
            LOGGER.warning("addCloudflareAccount error: " + e.getMessage());
        }
        return -1;
    }

    /** Updates label/email and, if newToken is not null/blank, the token too (marks it verified). */
    public boolean updateCloudflareAccount(int id, String label, String email, String newToken) {
        if (!cloudflareLocal()) { lastCloudflareError = MOVED; return false; }
        ensureCloudflareTable();
        try {
            if (newToken != null && !newToken.isBlank()) {
                try (PreparedStatement stmt = get_connection().prepareStatement(
                        "UPDATE cf_accounts SET label=?, email=?, api_token=?, verified_at=CURRENT_TIMESTAMP WHERE id=?")) {
                    stmt.setString(1, label);
                    stmt.setString(2, email == null ? "" : email);
                    stmt.setString(3, org.daemoxcp.web.security.DataCrypto.encrypt(newToken));
                    stmt.setInt(4, id);
                    return stmt.executeUpdate() > 0;
                }
            } else {
                try (PreparedStatement stmt = get_connection().prepareStatement(
                        "UPDATE cf_accounts SET label=?, email=? WHERE id=?")) {
                    stmt.setString(1, label);
                    stmt.setString(2, email == null ? "" : email);
                    stmt.setInt(3, id);
                    return stmt.executeUpdate() > 0;
                }
            }
        } catch (SQLException e) {
            LOGGER.warning("updateCloudflareAccount error: " + e.getMessage());
            return false;
        }
    }

    /** Why the root part does not write the accounts. */
    static final String MOVED = "the Cloudflare accounts are the work part's";

    public boolean deleteCloudflareAccount(int id) {
        if (!cloudflareLocal()) { lastCloudflareError = MOVED; return false; }
        ensureCloudflareTable();
        try (PreparedStatement stmt = get_connection().prepareStatement(
                "DELETE FROM cf_accounts WHERE id = ?")) {
            stmt.setInt(1, id);
            return stmt.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.warning("deleteCloudflareAccount error: " + e.getMessage());
            return false;
        }
    }

    private CloudflareAccount mapCloudflareAccount(ResultSet rs) throws SQLException {
        CloudflareAccount a = new CloudflareAccount();
        a.id = rs.getInt("id");
        a.label = rs.getString("label");
        a.email = rs.getString("email");
        a.apiToken = org.daemoxcp.web.security.DataCrypto.reveal(rs.getString("api_token"));
        a.verifiedAt = rs.getString("verified_at");
        a.createdAt = rs.getString("created_at");
        return a;
    }
}