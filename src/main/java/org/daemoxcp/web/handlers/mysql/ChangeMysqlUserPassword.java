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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * POST {username, database, newPassword}, the session's CSRF token in the X-CSRF-Token header: a new password for the
 * MySQL user the panel made for that database, in MySQL and in the panel's row. The line MYSQL_PASSWORD_CHANGED says who
 * changed which (never the password).
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method was refused in English before the Host
 * and the session were looked at, the body was read whole whatever its size, the token came in the body, the answers had
 * no charset, and no line was written.
 */
public class ChangeMysqlUserPassword implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(ChangeMysqlUserPassword.class.getName());

    /** The longest body: two names and a password of at most 128 characters. Beyond it 413, never read further. */
    static final int MAX_BODY = 2048;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            String username = request.optString("username", "");
            String database = request.optString("database", "");
            String newPassword = request.optString("newPassword", "");
            if (username.isEmpty() || database.isEmpty() || newPassword.isEmpty()) {
                ExchangeHelpers.fail(exchange, 400, "server.common.missingData");
                return;
            }
            // Whitelists (r4): the user's name goes into ALTER USER, which takes no parameter for it.
            if (!SecurityUtils.isValidDbName(username)) {
                ExchangeHelpers.fail(exchange, 400, "server.dbDelete.badUserName");
                return;
            }
            if (!SecurityUtils.isValidDbName(database)) {
                ExchangeHelpers.fail(exchange, 400, "server.dbDelete.badDbName");
                return;
            }
            if (!SecurityUtils.isValidPassword(newPassword)) {
                ExchangeHelpers.failText(exchange, 400, I18n.tr("server.login.passwordInvalid", Map.of("allowed", SecurityUtils.getPasswordAllowedChars())));
                return;
            }

            // Only a user the panel made for that database, checked BEFORE MySQL is touched: until 28/11/2026 the
            // ALTER USER ran first and the list was read after, so any account `x`@'%' got the new password and the
            // page said "error" (measured on the VM with an account made by hand).
            if (!Main.dbManager.mysqlUserExists(username, database)) {
                ExchangeHelpers.fail(exchange, 404, "server.db.notPanelUser");
                return;
            }

            // The MySQL root password: the secrets file alone (the work part has no config table: ROOT-REDUCTION.md stage 2).
            String dbPassword = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();

            try {
                // Connection to MySQL
                Main.dbManager.add_mysql_connection(dbPassword);
                Connection mysqlConnection = Main.dbManager.get_mysql_connection();
                if (mysqlConnection == null) {
                    ExchangeHelpers.fail(exchange, 500, "server.db.connectionFailed");
                    return;
                }

                // DOUBLE WRITE (the only place that keeps the two sides aligned):
                //  a) MySQL: ALTER USER ...@<its host> IDENTIFIED BY ? (just below)
                //  b) the panel's table: updateMysqlUserPassword (further below), encrypted
                // If you change the password ONLY on MySQL (e.g. by hand) the panel's row stays old and
                // the panel shows/uses a password that no longer authenticates: always use this path.
                // Use PreparedStatement for password to prevent injection
                // Its own account: of 'localhost' and '%', the one with the grant on this database (SiteMysqlHost.ofPair,
                // security review 01/12/2026, F42). Until then '%' came first, so a name the panel had adopted beside a
                // hand-made account at '%' had its password changed on the hand-made one.
                String host;
                try {
                    host = org.daemoxcp.web.system.SiteMysqlHost.ofPair(mysqlConnection, username, database);
                } catch (IllegalStateException twoAccounts) {
                    ExchangeHelpers.failText(exchange, 409, I18n.tr("server.db.twoAccounts", Map.of("name", username)));
                    return;
                }
                if (host == null) throw new SQLException("the MySQL user has no account on 'localhost' or '%'");
                String alterUserQuery = "ALTER USER `" + username + "`@'" + host + "' IDENTIFIED BY ?";

                try (java.sql.PreparedStatement pstmt = mysqlConnection.prepareStatement(alterUserQuery)) {
                    pstmt.setString(1, newPassword);
                    pstmt.execute();
                }

                try (Statement stmt = mysqlConnection.createStatement()) {
                    stmt.execute("FLUSH PRIVILEGES");

                    // The password in the panel's row (encrypted)
                    boolean updated = Main.dbManager.updateMysqlUserPassword(username, database, newPassword);

                    if (!updated) {
                        throw new SQLException("Failed to update password in local database");
                    }

                    ExchangeHelpers.audit(exchange, sessionId, "MYSQL_PASSWORD_CHANGED", "database=" + database + " user=" + username);
                    ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.db.passwordChanged")));
                }
            } catch (SQLException e) {
                LOGGER.log(Level.SEVERE, "Error changing MySQL user password", e);
                ExchangeHelpers.fail(exchange, 500, "server.db.passwordFailed");
            }
        }, "POST");
    }
}
