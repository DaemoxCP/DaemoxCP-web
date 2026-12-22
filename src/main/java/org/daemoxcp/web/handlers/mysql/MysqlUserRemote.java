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
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * POST /mysql_user_remote {username, database, open}, the session's CSRF token in the X-CSRF-Token header: a site's
 * MySQL user to this machine only, or open from outside (only from the MySQL page's list), from the switch on the
 * databases page (SiteMysqlHost, 29/11/2026, M6). Only a user the panel made for that database; one that owns stored
 * objects is not moved, and the page says why. Every change in the audit log (MYSQL_USER_OPEN, MYSQL_USER_LOCAL), with the
 * database, the user and the host as the other lines of the databases' pages ("%": from outside, only from the MySQL
 * page's list).
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method was refused in English before the Host
 * and the session were looked at, and the token came in the body.
 */
public class MysqlUserRemote implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(MysqlUserRemote.class.getName());

    /** The longest body: two names and a switch. Beyond it 413, never read further. */
    static final int MAX_BODY = 1024;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject req = ExchangeHelpers.request(exchange, MAX_BODY);
            if (req == null) return;
            String username = req.optString("username", ""), database = req.optString("database", "");
            Object openValue = req.opt("open");
            if (!(openValue instanceof Boolean) || !SecurityUtils.isValidDbName(username) || !SecurityUtils.isValidDbName(database)) {
                ExchangeHelpers.fail(exchange, 400, "server.common.missingData");
                return;
            }
            boolean open = (Boolean) openValue;
            // Only a user the panel made for that database, checked before MySQL is touched.
            if (!Main.dbManager.mysqlUserExists(username, database)) {
                ExchangeHelpers.fail(exchange, 404, "server.db.notPanelUser");
                return;
            }
            JSONObject r;
            try {
                Main.dbManager.add_mysql_connection(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword());
                Connection root = Main.dbManager.get_mysql_connection();
                if (root == null) {
                    ExchangeHelpers.fail(exchange, 500, "server.db.connectionFailed");
                    return;
                }
                // What the account requires at its new host: MysqlAccounts' rule, its certificate made by root first.
                r = org.daemoxcp.web.system.SiteMysqlHost.set(root, username, open,
                        o -> org.daemoxcp.web.system.MysqlAccounts.require(username, o, null));
            } catch (Exception e) {
                LOGGER.log(Level.SEVERE, "MySQL user's host not changed", e);
                ExchangeHelpers.fail(exchange, 500, "server.db.remote.failed");
                return;
            }
            if (!r.optBoolean("success")) {
                ExchangeHelpers.failText(exchange, 409, I18n.tr(r.getString("errorKey"), Map.of("n", String.valueOf(r.optInt("n")))));
                return;
            }
            if (r.optBoolean("changed"))
                ExchangeHelpers.audit(exchange, sessionId, open ? "MYSQL_USER_OPEN" : "MYSQL_USER_LOCAL",
                        "database=" + database + " user=" + username + " host=" + r.getString("host"));
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("host", r.getString("host"))
                    .put("message", I18n.tr(open ? "server.db.remote.opened" : "server.db.remote.closed", Map.of("user", username))));
        }, "POST");
    }
}
