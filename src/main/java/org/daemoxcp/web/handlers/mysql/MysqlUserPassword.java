package org.daemoxcp.web.handlers.mysql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.MysqlHash;
import org.daemoxcp.web.system.SiteMysqlHost;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.SecurityUtils;
import org.json.JSONObject;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * "Reveal" of the databases page (29/12/2026): POST {username, database}, the session's CSRF token in the X-CSRF-Token
 * header, gives the password the panel keeps for a MySQL user it made, one user at a time.
 * <ul>
 *   <li>Every request is confirmed first, with a passkey or a code (Access.confirmingEvery), as in DaemoxCP Mail for a
 *       mailbox's. Until 10/10/2026 the list itself had every password in it, for whoever was signed in, and the panel's
 *       database had them in clear.</li>
 *   <li>The line MYSQL_PASSWORD_REVEALED (never the password) is written before the password is given: without it, none is.</li>
 *   <li>The panel's copy is compared with what MySQL has for the account (MysqlHash): one changed by hand is said, an old
 *       password is not shown.</li>
 * </ul>
 */
public class MysqlUserPassword implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(MysqlUserPassword.class.getName());

    /** The longest body: two names. Beyond it 413, never read further. */
    static final int MAX_BODY = 1024;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            String username = request.optString("username", ""), database = request.optString("database", "");
            if (!SecurityUtils.isValidDbName(username) || !SecurityUtils.isValidDbName(database)) {
                ExchangeHelpers.fail(exchange, 400, "server.common.missingData");
                return;
            }
            if (!Main.dbManager.mysqlUserExists(username, database)) {
                ExchangeHelpers.fail(exchange, 404, "server.db.reveal.notPanelUser");
                return;
            }
            String kept;
            try {
                kept = Main.dbManager.mysqlUserPassword(username, database);
            } catch (IllegalStateException e) {
                LOGGER.log(Level.WARNING, "The copy of a MySQL user's password not readable", e);
                kept = "";
            }
            if (kept.isEmpty()) {
                ExchangeHelpers.fail(exchange, 404, "server.db.reveal.noCopy");
                return;
            }
            boolean current;
            try {
                Main.dbManager.add_mysql_connection(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword());
                Connection mysql = Main.dbManager.get_mysql_connection();
                if (mysql == null) {
                    ExchangeHelpers.fail(exchange, 500, "server.db.connectionFailed");
                    return;
                }
                current = current(mysql, username, database, kept);
            } catch (IllegalStateException twoAccounts) {
                ExchangeHelpers.failText(exchange, 409, I18n.tr("server.db.twoAccounts", Map.of("name", username)));
                return;
            } catch (SQLException e) {
                LOGGER.log(Level.WARNING, "A MySQL user's password not compared with MySQL's", e);
                ExchangeHelpers.fail(exchange, 500, "server.db.reveal.notCompared");
                return;
            }
            if (!current) {
                ExchangeHelpers.fail(exchange, 409, "server.db.reveal.changedByHand");
                return;
            }
            if (!ExchangeHelpers.audit(exchange, sessionId, "MYSQL_PASSWORD_REVEALED", "database=" + database + " user=" + username)) {
                ExchangeHelpers.fail(exchange, 500, "server.db.reveal.notWritten");
                return;
            }
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("password", kept));
        }, "POST");
    }

    /** True if the password kept is the one MySQL has for the account the panel made for this pair. */
    static boolean current(Connection mysql, String username, String database, String kept) throws SQLException {
        String host = SiteMysqlHost.ofPair(mysql, username, database);
        if (host == null) return false;
        try (PreparedStatement p = mysql.prepareStatement("SELECT plugin, authentication_string FROM mysql.user WHERE User = ? AND Host = ?")) {
            p.setString(1, username);
            p.setString(2, host);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() && MysqlHash.matches(kept, rs.getString(1), rs.getString(2));
            }
        }
    }
}
