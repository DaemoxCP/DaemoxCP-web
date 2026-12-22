package org.daemoxcp.web.handlers.mysql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.SecurityUtils;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * POST {username, database, description}, the session's CSRF token in the X-CSRF-Token header: the description of a
 * pair of the panel's list. The line MYSQL_DESCRIPTION_CHANGED says who changed which (the description is in the list).
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method was refused in English before the Host
 * and the session were looked at, the body was read whole whatever its size, the token came in the body, a description
 * with spaces at its ends was trimmed (rule r4: refused, never cleaned), a pair not in the list was said as a failure of
 * the database, the answers had no charset, and no line was written.
 */
public class UpdateMysqlDescription implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(UpdateMysqlDescription.class.getName());

    /** The longest body: two names and a description of 255 characters. Beyond it 413, never read further. */
    static final int MAX_BODY = 2048;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            String username = request.optString("username", "");
            String database = request.optString("database", "");
            String description = request.optString("description", "");
            if (username.isEmpty() || database.isEmpty()) {
                ExchangeHelpers.fail(exchange, 400, "server.common.missingData");
                return;
            }
            if (!SecurityUtils.isValidDbName(username) || !SecurityUtils.isValidDbName(database)) {
                ExchangeHelpers.fail(exchange, 400, "server.db.badNames");
                return;
            }
            // The same characters as at creation, never a space at its ends: refused, never cleaned (r4).
            if (!SecurityUtils.isValidDescription(description)) {
                ExchangeHelpers.fail(exchange, 400, "server.db.badDescription");
                return;
            }
            if (!Main.dbManager.mysqlUserExists(username, database)) {
                ExchangeHelpers.fail(exchange, 404, "server.db.notPanelUser");
                return;
            }
            if (!Main.dbManager.updateMysqlUserDescription(username, database, description)) {
                LOGGER.warning("The description of " + username + "/" + database + " was not saved");
                ExchangeHelpers.fail(exchange, 500, "server.db.descriptionFailed");
                return;
            }
            ExchangeHelpers.audit(exchange, sessionId, "MYSQL_DESCRIPTION_CHANGED", "database=" + database + " user=" + username);
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.db.descriptionSaved")));
        }, "POST");
    }
}
