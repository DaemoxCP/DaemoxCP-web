package org.daemoxcp.web.handlers.mysql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.SecurityUtils;
import org.json.JSONObject;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * POST {databaseName, username, password, description, remote}, the session's CSRF token in the X-CSRF-Token header: a
 * new MySQL database with its own user, entered in the panel's list. The line MYSQL_DB_CREATED says who made which.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method was refused in English before the Host
 * and the session were looked at, the body was read whole whatever its size, the token came in the body, a description
 * with spaces at its ends was trimmed (rule r4: refused, never cleaned), the answers had no charset, and no line was
 * written.
 */
public class CreateMysqlUserDatabase implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(CreateMysqlUserDatabase.class.getName());

    /** The longest body: four short fields and a description of 255 characters. Beyond it 413, never read further. */
    static final int MAX_BODY = 4096;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            String safeDatabaseName = request.optString("databaseName", "");
            String safeUsername = request.optString("username", "");
            String password = request.optString("password", "");
            String description = request.optString("description", "");
            // From where the user may connect: this machine only (the default), or from outside too, and then only from
            // the addresses of the MySQL page's list (SiteMysqlHost, MysqlClients, 29/11/2026).
            // A switch is true or false, or not there: "yes" or "1" is refused, never read as one of them (r4).
            Object remoteValue = request.opt("remote");
            boolean remote = Boolean.TRUE.equals(remoteValue);
            String host = org.daemoxcp.web.system.SiteMysqlHost.forNew(remote);
            // The site that uses the account (MYSQL-ACCOUNT-CERTS.md stage 2): one of the panel's, or none (from outside
            // or by hand). Its own certificate is made for it; root checks that the panel has the site.
            Object siteValue = request.opt("site");
            String site = siteValue instanceof String sv ? sv : "";

            if (safeDatabaseName.isEmpty() || safeUsername.isEmpty() || password.isEmpty()
                    || (remoteValue != null && !(remoteValue instanceof Boolean))
                    || (siteValue != null && !(siteValue instanceof String))) {
                ExchangeHelpers.fail(exchange, 400, "server.common.missingData");
                return;
            }
            if (!site.isEmpty() && !org.daemoxcp.web.security.SafeNames.site(site)) {
                ExchangeHelpers.fail(exchange, 400, "server.db.site.unknown");
                return;
            }
            // Whitelists (r4): the names go into CREATE DATABASE and CREATE USER, which take no parameters.
            if (!SecurityUtils.isValidDbName(safeDatabaseName)) {
                ExchangeHelpers.fail(exchange, 400, "server.db.badDbName");
                return;
            }
            // MySQL takes 32 characters at most for a user, 64 for a database.
            if (!SecurityUtils.isValidDbName(safeUsername) || safeUsername.length() > 32) {
                ExchangeHelpers.fail(exchange, 400, "server.db.badUserName");
                return;
            }
            // cdc_ is the connectors' own (DebeziumUser): never a site's account, whatever the case of its letters.
            if (safeUsername.toLowerCase(java.util.Locale.ROOT).startsWith("cdc_")) {
                ExchangeHelpers.fail(exchange, 400, "server.db.reservedUserName");
                return;
            }
            if (!SecurityUtils.isValidPassword(password)) {
                ExchangeHelpers.failText(exchange, 400, I18n.tr("server.login.passwordInvalid", Map.of("allowed", SecurityUtils.getPasswordAllowedChars())));
                return;
            }
            // Four pages put the description into the HTML: its characters only, never a space at its ends.
            if (!SecurityUtils.isValidDescription(description)) {
                ExchangeHelpers.fail(exchange, 400, "server.db.badDescription");
                return;
            }
            // Never one of MySQL's own databases, in any case of letters (security review 01/12/2026, F5): ALL on
            // mysql.* lets the new account rewrite every account of MySQL.
            if (org.daemoxcp.web.system.SiteMysqlHost.systemDatabase(safeDatabaseName)) {
                ExchangeHelpers.failText(exchange, 403, I18n.tr("server.db.systemDatabase", Map.of("name", safeDatabaseName)));
                return;
            }

            String dbPassword;
            try {
                // The secrets file alone (the work part has no config table: ROOT-REDUCTION.md stage 2).
                dbPassword = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
            } catch (Exception e) {
                LOGGER.log(Level.SEVERE, "Error fetching database configuration", e);
                ExchangeHelpers.fail(exchange, 500, "server.db.configError");
                return;
            }

            // MySQL connection configuration
            Main.dbManager.add_mysql_connection(dbPassword);

            try {
                Connection mysqlConnection = Main.dbManager.get_mysql_connection();

                // Check if connection was successful
                if (mysqlConnection == null) {
                    LOGGER.severe("MySQL connection failed - check root password in panel settings");
                    ExchangeHelpers.fail(exchange, 500, "server.db.connectionFailed");
                    return;
                }

                // Nothing of MySQL's is adopted (security review 01/12/2026, F5, F42, F43): an account of that name at any
                // host, or a database the panel did not make. Until then CREATE DATABASE IF NOT EXISTS took over an
                // existing database, and CREATE USER at 'localhost' succeeded beside a hand-made account at '%' or at
                // another address: the pair then entered the panel's list, and the password change and the deletion
                // acted on the hand-made account and database. A database already in the panel's list gets another user.
                if (org.daemoxcp.web.system.SiteMysqlHost.existsAnywhere(mysqlConnection, safeUsername)) {
                    ExchangeHelpers.failText(exchange, 409, I18n.tr("server.db.userExists", Map.of("name", safeUsername)));
                    return;
                }
                boolean databaseExists;
                try (java.sql.PreparedStatement q = mysqlConnection.prepareStatement(
                        "SELECT 1 FROM information_schema.SCHEMATA WHERE LOWER(SCHEMA_NAME) = LOWER(?) LIMIT 1")) {
                    q.setString(1, safeDatabaseName);
                    try (ResultSet rs = q.executeQuery()) { databaseExists = rs.next(); }
                }
                if (databaseExists && Main.dbManager.mysqlUserOfDatabase(safeDatabaseName) == null) {
                    ExchangeHelpers.failText(exchange, 409, I18n.tr("server.db.databaseExists", Map.of("name", safeDatabaseName)));
                    return;
                }

                // Use backticks for identifiers and proper escaping
                // Note: CREATE DATABASE/USER don't support PreparedStatement parameters
                // So we must validate input strictly (done above)
                // A new database: without IF NOT EXISTS, so one made in the meantime fails instead of being taken over.
                String createDbQuery = databaseExists ? null : "CREATE DATABASE `" + safeDatabaseName + "`";
                // The database's name as a grant reads it: _ and % are wildcards there (SiteMysqlHost.grantName, F5).
                String grantDatabase = org.daemoxcp.web.system.SiteMysqlHost.grantName(safeDatabaseName);

                // ACCOUNT MODEL (important to understand the rest of the subsystem):
                //  - host 'localhost' (this machine only: the socket and 127.0.0.1) or '%' (from outside too, and pf
                //    lets in only the MySQL page's list), as asked; the users made before 29/11/2026 are all '%'.
                //  - REQUIRE: what MysqlAccounts says (MYSQL-ACCOUNT-CERTS.md, 19/12/2026): its own certificate, by its
                //    subject and its CA, made by root before the account (an account of this machine always, an open one
                //    while the "require client certificate" switch is on), TLS without a certificate otherwise. The SQL
                //    import connects with the account's own certificate (SqlImportStart).
                //  - password: set via PreparedStatement (ALTER USER ... IDENTIFIED BY ?) and then kept, encrypted
                //    (DataCrypto), in the panel's table mysql_users (see further below). MySQL and the table must be kept
                //    aligned: the only place that updates both is ChangeMysqlUserPassword.
                // At most MAX_USER_CONNECTIONS at once: one site never takes every connection of MySQL (28/11/2026).
                // Asked last, once nothing else can refuse: root makes the account's certificate now.
                String require;
                try {
                    require = org.daemoxcp.web.system.MysqlAccounts.require(safeUsername, remote, site.isEmpty() ? null : site);
                } catch (org.daemoxcp.web.system.MysqlAccounts.UnknownSite e) {
                    ExchangeHelpers.fail(exchange, 400, "server.db.site.unknown");
                    return;
                } catch (IOException | RuntimeException e) {
                    LOGGER.warning("MySQL user " + safeUsername + " not created: its client certificate not made (" + e.getMessage() + ")");
                    ExchangeHelpers.fail(exchange, 500, "server.db.certNotMade");
                    return;
                }
                String createUserQuery = "CREATE USER `" + safeUsername + "`@'" + host + "' " + require
                        + " WITH MAX_USER_CONNECTIONS " + org.daemoxcp.web.system.SiteUserGrants.MAX_USER_CONNECTIONS;
                String setPasswordQuery = "ALTER USER `" + safeUsername + "`@'" + host + "' IDENTIFIED BY ?";
                String grantPrivilegesQuery = "GRANT ALL PRIVILEGES ON `" + grantDatabase + "`.* TO `" + safeUsername + "`@'" + host + "'";

                // Running the MySQL queries
                try (Statement stmt = mysqlConnection.createStatement()) {
                    if (createDbQuery != null) stmt.execute(createDbQuery);
                    stmt.execute(createUserQuery);
                }

                // Set password using PreparedStatement to prevent injection
                try (java.sql.PreparedStatement pstmt = mysqlConnection.prepareStatement(setPasswordQuery)) {
                    pstmt.setString(1, password);
                    pstmt.execute();
                }

                try (Statement stmt = mysqlConnection.createStatement()) {
                    stmt.execute(grantPrivilegesQuery);

                    // Grant stored procedure/function permissions (CREATE ROUTINE, ALTER ROUTINE, EXECUTE)
                    // Required for creating, modifying, dropping, and executing stored procedures and functions
                    try {
                        stmt.execute("GRANT CREATE ROUTINE, ALTER ROUTINE, EXECUTE ON `" + grantDatabase + "`.* TO `" + safeUsername + "`@'" + host + "'");
                        LOGGER.info("Granted stored procedure permissions (CREATE ROUTINE, ALTER ROUTINE, EXECUTE) to user: " + safeUsername);
                    } catch (SQLException routineEx) {
                        LOGGER.warning("Could not grant routine permissions to " + safeUsername + ": " + routineEx.getMessage());
                    }

                    // No REPLICATION nor RELOAD on *.* for a site's user (26/11/2026): with them the site could read
                    // every other site's rows from the binlog. A connector gets a MySQL user of its own (DebeziumUser);
                    // SiteUserGrants takes them away from the users created before.

                    stmt.execute("FLUSH PRIVILEGES");

                    // The panel's row of the pair in mysql_users, its password encrypted (DataCrypto, AES-GCM): the panel
                    // needs it for the SQL import and Debezium. NB: this row is NEVER re-verified against MySQL: the
                    // list page reads only from here (see ListMysqlUsersDatabases), so a "user OK" in the list does not
                    // prove that the password really authenticates on MySQL. If the row is not written, what was just
                    // made in MySQL goes, so as not to leave the two sides misaligned.
                    boolean savedToSqlite = Main.dbManager.insertMysqlUser(safeUsername, password, safeDatabaseName, description, site);

                    if (!savedToSqlite) {
                        // The user, and the database if it was made now (never one that was already in the list).
                        stmt.execute("DROP USER `" + safeUsername + "`@'" + host + "'");
                        if (createDbQuery != null) stmt.execute("DROP DATABASE `" + safeDatabaseName + "`");
                        stmt.execute("FLUSH PRIVILEGES");
                        throw new SQLException("Failed to save credentials to local database");
                    }
                }

                ExchangeHelpers.audit(exchange, sessionId, "MYSQL_DB_CREATED", "database=" + safeDatabaseName + " user=" + safeUsername
                        + " host=" + host + " site=" + (site.isEmpty() ? "none" : site));
                ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.db.created")));
            } catch (SQLException e) {
                LOGGER.log(Level.SEVERE, "Error creating MySQL user and database", e);
                ExchangeHelpers.fail(exchange, 500, "server.db.createFailed");
            }
        }, "POST");
    }
}
