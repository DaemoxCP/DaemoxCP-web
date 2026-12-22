package org.daemoxcp.web.handlers.kafka;

import java.sql.ResultSet;
import java.util.Map;
import org.daemoxcp.web.i18n.I18n;

/**
 * The MySQL side of a connector: the panel's root connection over TLS, the source's requirements (binlog, the
 * user's grants) and the tables with a primary key.
 *
 * <p>Split out of {@link KafkaEventStream} (CLASS-SPLIT.md, stage 3).
 */
final class ConnectorMysql {

    private ConnectorMysql() {}

    // MYSQL_SSL_DIR: single constant at the SSLWebServer class level (defined at the top),
    // so all the certificate paths derive from a single source.

    /** Returns the root MySQL password stored in the panel config. */
    private static String getLocalRootPassword() {
        // From the secrets file, in the root part and in the work part alike (the work part has no panel configuration).
        return org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
    }

    /**
     * Canonical "privileged" MySQL connection of the panel.
     *
     * HOW IT MUST WORK: any operation that MUST succeed regardless of how locked down the
     * application accounts are (table validation, size queries, SQL import,
     * Debezium setup, ...) goes through here.
     *
     * HOW IT WORKS: it connects to this machine's MySQL as **root** over MySQL's Unix socket, once the
     * process listening there is known to be MySQL's user (MysqlLocal). root@localhost is exempt from
     * the REQUIRE X509 the "require client certificate" toggle puts on the application users, and the
     * socket counts as secure transport, so this connection ALWAYS works.
     *
     * Until the security review of 01/12/2026 it went over TCP to 127.0.0.1:3306 accepting any server
     * certificate: whoever held the port while MySQL was down got the root password.
     */
    static java.sql.Connection getLocalRootConnection(String database) throws java.sql.SQLException {
        return org.daemoxcp.web.db.MysqlLocal.root(getLocalRootPassword(), database);
    }

    /**
     * The MySQL a connector will read, as the panel looks at it before making anything (26/11/2026): this machine's as
     * root (the connector's own user does not exist yet), another machine's with the form's user over TLS, never
     * this machine's in its place. Before, the table list of a remote MySQL came from this machine's MySQL.
     */
    private static java.sql.Connection connectorMysql(String host, int port, String user, String password, String database,
                                                      String sslMode) throws java.sql.SQLException {
        if (org.daemoxcp.web.system.DebeziumUser.isLocal(host)) return getLocalRootConnection(database);
        String url = remoteUrl(host, port, database, sslMode);
        // Never in clear to another machine, whatever reached here (connectorParamsError refuses it first).
        if (url == null) throw new java.sql.SQLException("SSL: a MySQL on another machine is reached only over TLS, not with " + sslMode);
        return java.sql.DriverManager.getConnection(url, user, password);
    }

    /**
     * The JDBC URL of another machine's MySQL for the panel's own look before a connector is made, with the TLS of the
     * mode the administrator chose: the same Debezium will use (security review 01/12/2026, F11). Before, it was TLS
     * without any check of the certificate whatever the mode, and with allowPublicKeyRetrieval: someone in the middle
     * answered with a certificate of his own, asked for caching_sha2's full exchange and got the replication user's
     * password in clear inside his own TLS, with verify_ca chosen too. Now verify_ca and verify_identity check the
     * server's certificate against the CAs Java trusts (as Debezium does with no trust store of its own) before the
     * password leaves; required encrypts without checking who answers, and the page says so. Never
     * allowPublicKeyRetrieval: over TLS it is not needed. Null for a mode without TLS. Pure.
     */
    static String remoteUrl(String host, int port, String database, String sslMode) {
        String mode = switch (sslMode == null ? "" : sslMode) {
            case "required" -> "REQUIRED";
            case "verify_ca" -> "VERIFY_CA";
            case "verify_identity" -> "VERIFY_IDENTITY";
            default -> null;
        };
        if (mode == null) return null;
        // Ten seconds to answer.
        return "jdbc:mysql://" + org.daemoxcp.web.system.DebeziumUser.hostFor(host) + ":" + port + "/" + database
                + "?sslMode=" + mode + "&allowPublicKeyRetrieval=false&connectTimeout=10000&socketTimeout=60000";
    }

    static String checkMysqlRequirements(String host, int port, String user, String password, String database, String sslMode) {
        boolean local = org.daemoxcp.web.system.DebeziumUser.isLocal(host);
        java.sql.Connection conn = null;
        try {
            // Test 1: Can we connect?
            KafkaEventStream.LOGGER.info("Testing MySQL connection: " + (local ? "this machine, as root" : org.daemoxcp.web.system.DebeziumUser.hostFor(host)
                    + ":" + port + " as " + user + ", TLS " + sslMode));
            conn = connectorMysql(host, port, user, password, database, sslMode);
            KafkaEventStream.LOGGER.info("MySQL connection successful");

            // Test 2: Check if binlog is enabled
            try (java.sql.Statement stmt = conn.createStatement();
                 java.sql.ResultSet rs = stmt.executeQuery("SHOW VARIABLES LIKE 'log_bin'")) {
                if (rs.next()) {
                    String logBin = rs.getString("Value");
                    if (!"ON".equalsIgnoreCase(logBin)) {
                        return I18n.tr("server.kafka.mysql.binlogOff");
                    }
                }
            }
            KafkaEventStream.LOGGER.info("Binlog is enabled");

            // Test 3: Check binlog format (must be ROW)
            try (java.sql.Statement stmt = conn.createStatement();
                 java.sql.ResultSet rs = stmt.executeQuery("SHOW VARIABLES LIKE 'binlog_format'")) {
                if (rs.next()) {
                    String format = rs.getString("Value");
                    if (!"ROW".equalsIgnoreCase(format)) {
                        return I18n.tr("server.kafka.mysql.binlogFormat", Map.of("format", String.valueOf(format)));
                    }
                }
            }
            KafkaEventStream.LOGGER.info("Binlog format is ROW");

            // Test 4: Check server_id
            try (java.sql.Statement stmt = conn.createStatement();
                 java.sql.ResultSet rs = stmt.executeQuery("SHOW VARIABLES LIKE 'server_id'")) {
                if (rs.next()) {
                    int serverId = rs.getInt("Value");
                    if (serverId == 0) {
                        return I18n.tr("server.kafka.mysql.serverId");
                    }
                }
            }
            KafkaEventStream.LOGGER.info("Server ID is set");

            // Test 5: Check REPLICATION privileges
            boolean hasReplication = false;
            try (java.sql.Statement stmt = conn.createStatement();
                 java.sql.ResultSet rs = stmt.executeQuery("SHOW GRANTS FOR CURRENT_USER()")) {
                StringBuilder grants = new StringBuilder();
                while (rs.next()) {
                    String grant = rs.getString(1);
                    grants.append(grant).append("; ");
                    if (grant.contains("REPLICATION SLAVE") || grant.contains("REPLICATION CLIENT") ||
                        grant.contains("ALL PRIVILEGES ON *.*") || grant.contains("SUPER")) {
                        hasReplication = true;
                    }
                }
                KafkaEventStream.LOGGER.info("User grants: " + grants);
            }

            // Without REPLICATION the connector cannot read the binlog. It is no longer granted to the user of the
            // form: on this machine the connector has a user of its own with it (made with it, after this check: here
            // the grants read are root's); a MySQL elsewhere is its administrator's to set up.
            if (!local && !hasReplication) return I18n.tr("server.kafka.mysql.noReplication", Map.of("user", user));

            // Test 6: Check if database exists
            try (java.sql.PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
                stmt.setString(1, database);
                java.sql.ResultSet rs = stmt.executeQuery();
                if (rs.next() && rs.getInt(1) == 0) {
                    return I18n.tr("server.kafka.mysql.noDatabase", Map.of("name", database));
                }
            }
            KafkaEventStream.LOGGER.info("Database exists");

            return null; // All checks passed

        } catch (java.sql.SQLException e) {
            KafkaEventStream.LOGGER.warning("MySQL preflight check failed: MySQL error " + e.getErrorCode() + ", state " + e.getSQLState()
                    + ": " + e.getMessage());
            return refusal(e, user, host, port, database);
        } finally {
            if (conn != null) {
                try { conn.close(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * What a failed look at MySQL says to the page: its kind, never the driver's text (rule r19), which goes to the log.
     * Access denied (1045, 1044), a database that is not there (1049), TLS that did not come about, MySQL not reached
     * (SQLState 08), otherwise MySQL's error code and state. Pure.
     */
    static String refusal(java.sql.SQLException e, String user, String host, int port, String database) {
        int code = e.getErrorCode();
        String state = e.getSQLState() == null ? "" : e.getSQLState();
        if (code == 1045 || code == 1044) return I18n.tr("server.kafka.mysql.denied", Map.of("user", user));
        if (code == 1049) return I18n.tr("server.kafka.mysql.dbNotFound", Map.of("name", database));
        for (Throwable t = e; t != null; t = t.getCause())
            if (t instanceof javax.net.ssl.SSLException || String.valueOf(t.getMessage()).contains("SSL")) return I18n.tr("server.kafka.mysql.ssl");
        if (state.startsWith("08")) return I18n.tr("server.kafka.mysql.noConnect", Map.of("host", host, "port", port));
        return I18n.tr("server.kafka.mysql.error", Map.of("code", code, "state", state.isEmpty() ? "-" : state));
    }

    /**
     * The tables of the database with a primary key, the only ones Debezium captures; null when they could not be read
     * (until 06/12/2026 an empty list, and the page said there was no table with a primary key).
     */
    static java.util.List<String> getTablesWithPrimaryKey(String host, int port, String user, String password, String database,
                                                         String sslMode) {
        java.util.List<String> tables = new java.util.ArrayList<>();
        // This machine's as root (past REQUIRE X509 on the user accounts), another machine's with the form's user: its
        // tables, the ones that user can read (connectorMysql).
        try (java.sql.Connection conn = connectorMysql(host, port, user, password, database, sslMode)) {
            String query = """
                SELECT DISTINCT t.TABLE_NAME
                FROM information_schema.TABLES t
                INNER JOIN information_schema.TABLE_CONSTRAINTS tc
                    ON t.TABLE_SCHEMA = tc.TABLE_SCHEMA AND t.TABLE_NAME = tc.TABLE_NAME
                WHERE t.TABLE_SCHEMA = ? AND t.TABLE_TYPE = 'BASE TABLE' AND tc.CONSTRAINT_TYPE = 'PRIMARY KEY'
                ORDER BY t.TABLE_NAME
            """;
            try (java.sql.PreparedStatement pstmt = conn.prepareStatement(query)) {
                pstmt.setString(1, database);
                try (java.sql.ResultSet rs = pstmt.executeQuery()) {
                    while (rs.next()) {
                        tables.add(rs.getString("TABLE_NAME"));
                    }
                }
            }
        } catch (java.sql.SQLException e) {
            KafkaEventStream.LOGGER.warning("The tables with a primary key not read: MySQL error " + e.getErrorCode() + ": " + e.getMessage());
            return null;
        }
        return tables;
    }
}
