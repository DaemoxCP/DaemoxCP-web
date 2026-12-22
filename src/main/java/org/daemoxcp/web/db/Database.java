package org.daemoxcp.web.db;
import java.sql.*;

public class Database {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(Database.class.getName());
    Connection connection;
    Connection connection_mysql;
    /** Where it was opened: a task that needs a connection of its own (DatabaseManager.clearClientCertKeys) opens it there. */
    final String url;

    /** The root part's database: the panel's settings, and the areas not yet moved to the work part. */
    public static final String ROOT_URL = "jdbc:sqlite:database/daemoxcp-web.db";

    public Database() {
        this(ROOT_URL);
    }

    /** A database at that URL: the work part opens its own (ROOT-REDUCTION.md, stage 1). */
    public Database(String url) {
        this.url = url;
        Connection conn = null;
        try {
            // create a connection to the database
            conn = DriverManager.getConnection(url);
            if (conn != null) {
                // WAL: readers do not block writers. The panel and the console command
                // (--access-code) use the same file from two processes: without WAL a read
                // still open in the panel is enough to make writing the code fail.
                try (Statement st = conn.createStatement()) {
                    st.execute("PRAGMA journal_mode=WAL");
                    st.execute("PRAGMA busy_timeout=5000");
                }
                renameProductColumns(conn);
            }
            this.connection = conn;
        } catch (SQLException e) {
            LOGGER.warning("The panel's database not opened: " + e.getMessage());
        }
    }

    /**
     * The configuration columns with the product's earlier name (web_panel_*, until 17/11/2026) take the current
     * one (panel_*): one at a time, only if the old one is there and the new one is not (ALTER TABLE RENAME COLUMN).
     */
    static void renameProductColumns(Connection conn) {
        String[] columns = {"port", "ip", "ssl_cert", "ssl_cert_key", "ssl_origin_cert", "sessions_prefix", "username",
                "password", "mysql_password"};
        try {
            java.util.Set<String> have = new java.util.HashSet<>();
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(config)")) {
                while (rs.next()) have.add(rs.getString("name"));
            }
            for (String c : columns) {
                String old = "web_panel_" + c, now = "panel_" + c;
                if (!have.contains(old) || have.contains(now)) continue;
                try (Statement st = conn.createStatement()) {
                    st.execute("ALTER TABLE config RENAME COLUMN " + old + " TO " + now);
                }
                LOGGER.info("[renameProductColumns] DONE: config." + old + " -> " + now);
            }
        } catch (SQLException e) {
            LOGGER.warning("[renameProductColumns] LEFT: the config columns were not renamed: " + e.getMessage());
        }
    }

    /**
     * A connection to this server's MySQL as root, which the caller closes: over MySQL's socket, checked first to be
     * MySQL's (MysqlLocal; security review 01/12/2026, F17 and the others: before it went over TCP to "localhost" with
     * any server certificate accepted).
     */
    Connection newMysqlRootConnection(String password) throws SQLException {
        return MysqlLocal.root(password, "");
    }

    /** The shared root connection to this server's MySQL, the same way. */
    public void database_mysql(String password) {
        Connection conn = null;
        try {
            conn = MysqlLocal.root(password, "");
            LOGGER.info("MySQL connection established successfully.");
            this.connection_mysql = conn;
        } catch (SQLException e) {
            LOGGER.warning("MySQL Connection Error: " + e.getMessage());
        }
    }

    /** Whether the table exists; the ResultSet is closed right away, otherwise it blocks DROP TABLE on the same connection. */
    static boolean tableExists(DatabaseMetaData meta, String name) throws SQLException {
        try (ResultSet r = meta.getTables(null, null, name, new String[]{"TABLE"})) {
            return r.next();
        }
    }

    public Integer check_tables() {
        Integer count = 0;
        try {
            DatabaseMetaData meta = this.connection.getMetaData();
            if (tableExists(meta, "config")) {
                count++;
            }

            if (tableExists(meta, "mysql_users")) {
                count++;
            }

            // The administrators and their passkeys are in the sign-in's database since 26/11/2026 (AuthDatabase).
            return count;
        } catch (Exception ex) {
            LOGGER.warning("The panel's tables not counted: " + ex.getMessage());
        }
        return count;
    }

    public boolean create_tables() {
        try {
            // Creating the config table
            PreparedStatement preparedStatement = connection.prepareStatement("CREATE TABLE config (\n" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "panel_port text," +
                    "panel_ip text," +
                    "panel_ssl_cert text," +
                    "panel_ssl_cert_key text," +
                    "panel_ssl_origin_cert text," +
                    "panel_sessions_prefix text," +
                    "panel_username text," +
                    "panel_password text," +
                    "panel_mysql_password text," +
                    "nginx_installed INTEGER DEFAULT 0," +
                    "php_installed INTEGER DEFAULT 0," +
                    "mysql_installed INTEGER DEFAULT 0," +
                    "kafka_installed INTEGER DEFAULT 0" +
                    ");");
            preparedStatement.executeUpdate();

            // Creating the mysql_users table
            PreparedStatement mysqlUsersStatement = connection.prepareStatement("CREATE TABLE mysql_users (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "username TEXT NOT NULL," +
                    "password TEXT NOT NULL," +
                    "database_name TEXT NOT NULL," +
                    "description TEXT DEFAULT ''," +
                    "site TEXT DEFAULT ''," +
                    "created_at DATETIME DEFAULT CURRENT_TIMESTAMP" +
                    ");");
            mysqlUsersStatement.executeUpdate();

            // The administrators and their passkeys: in the sign-in's database (AuthDatabase), since 26/11/2026.

            return true;
        } catch (SQLException e) {
            LOGGER.warning("The panel's tables not created: " + e.getMessage());
            return false;
        }
    }

    // Method to close the connections
    public void closeConnections() {
        try {
            if (this.connection != null) {
                this.connection.close();
            }
            if (this.connection_mysql != null) {
                this.connection_mysql.close();
            }
        } catch (SQLException e) {
            LOGGER.warning("Error closing connections: " + e.getMessage());
        }
    }

    /**
     * Ensure all required tables exist (for migration from older versions)
     */
    public void ensureAuthTablesExist() {
        try {
            DatabaseMetaData meta = this.connection.getMetaData();

            // panel_admin and passkeys: in the sign-in's database (AuthDatabase), since 26/11/2026.

            // kafka_connectors and kafka_presets: not here since 29/11/2026. Their owner creates them
            // (DatabaseManager.ensureKafkaTables): the work part (ROOT-REDUCTION.md, stage 4).

            // cf_accounts: not here since 29/11/2026. Its owner creates it (DatabaseManager.ensureCloudflareTable): the work
            // part, or this process when the panel runs as one process; the root part of a separated panel never does, the
            // accounts are the work part's (ROOT-REDUCTION.md, stage 1).

        } catch (SQLException e) {
            LOGGER.warning("Error ensuring auth tables: " + e.getMessage());
        }

        // Migrate config table: add MySQL SSL columns if missing
        String[] sslAlters = {
            "ALTER TABLE config ADD COLUMN mysql_public_host TEXT DEFAULT ''",
            "ALTER TABLE config ADD COLUMN mysql_ssl_mode TEXT DEFAULT 'required'",
            "ALTER TABLE config ADD COLUMN mysql_ssl_verify_server INTEGER DEFAULT 0",
            "ALTER TABLE config ADD COLUMN mysql_ssl_require_client INTEGER DEFAULT 0",
            "ALTER TABLE config ADD COLUMN mysql_ssl_cert_type TEXT DEFAULT 'selfsigned'",
            "ALTER TABLE config ADD COLUMN mysql_ssl_domain TEXT DEFAULT ''",
            "ALTER TABLE config ADD COLUMN mysql_ssl_port TEXT DEFAULT '3306'"
        };
        for (String alter : sslAlters) {
            try { this.connection.prepareStatement(alter).executeUpdate(); }
            catch (SQLException ignored) {} // column already exists
        }

        // The administrator's language column: in the sign-in's database (AuthDatabase).
    }
}