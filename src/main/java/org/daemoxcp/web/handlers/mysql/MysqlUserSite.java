package org.daemoxcp.web.handlers.mysql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.MysqlAccounts;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.SecurityUtils;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The site that uses a MySQL account (MYSQL-ACCOUNT-CERTS.md stage 2, 19/12/2026), from the databases page:
 * <ul>
 *   <li>GET: the panel's sites to choose from ({"success": true, "sites": [...]}), the names of the Sites list;</li>
 *   <li>POST {username, database, site}, the session's CSRF token in the X-CSRF-Token header: the account given to that
 *       site, or to none ({@code ""}: from outside or by hand). Only a user the panel made for that database. Root makes
 *       its certificate for the new use first and revokes the one before (the site it was given to had its key); the
 *       list says the new site only after. In the audit log (MYSQL_USER_SITE).</li>
 * </ul>
 */
public class MysqlUserSite implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(MysqlUserSite.class.getName());

    /** The longest body: two names and a site's name. Beyond it 413, never read further. */
    static final int MAX_BODY = 1024;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                JSONArray sites;
                try {
                    sites = WorkOps.call("mysql_sites", new JSONObject()).getJSONArray("sites");
                } catch (IOException e) {
                    LOGGER.warning("The panel's sites not read for the databases page: " + e.getMessage());
                    ExchangeHelpers.fail(exchange, 500, "server.db.site.listFailed");
                    return;
                }
                ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("sites", sites));
                return;
            }
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject req = ExchangeHelpers.request(exchange, MAX_BODY);
            if (req == null) return;
            String username = req.optString("username", ""), database = req.optString("database", "");
            Object siteValue = req.opt("site");
            if (!(siteValue instanceof String site) || !SecurityUtils.isValidDbName(username) || !SecurityUtils.isValidDbName(database)) {
                ExchangeHelpers.fail(exchange, 400, "server.common.missingData");
                return;
            }
            if (!site.isEmpty() && !org.daemoxcp.web.security.SafeNames.site(site)) {
                ExchangeHelpers.fail(exchange, 400, "server.db.site.unknown");
                return;
            }
            if (!Main.dbManager.mysqlUserExists(username, database)) {
                ExchangeHelpers.fail(exchange, 404, "server.db.notPanelUser");
                return;
            }
            boolean done;
            try {
                done = MysqlAccounts.setSite(username, site.isEmpty() ? null : site);
            } catch (MysqlAccounts.UnknownSite e) {
                ExchangeHelpers.fail(exchange, 400, "server.db.site.unknown");
                return;
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "MySQL user's site not changed", e);
                ExchangeHelpers.fail(exchange, 500, "server.db.site.failed");
                return;
            }
            if (!done) {
                // A connector of before still logs in with it, or MySQL has no such account.
                ExchangeHelpers.fail(exchange, 409, "server.db.site.notMoved");
                return;
            }
            if (!Main.dbManager.setMysqlUserSite(username, site)) {
                ExchangeHelpers.fail(exchange, 500, "server.db.site.failed");
                return;
            }
            ExchangeHelpers.audit(exchange, sessionId, "MYSQL_USER_SITE", "database=" + database + " user=" + username
                    + " site=" + (site.isEmpty() ? "none" : site));
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("site", site)
                    .put("message", site.isEmpty() ? I18n.tr("server.db.site.cleared", Map.of("user", username))
                            : I18n.tr("server.db.site.set", Map.of("user", username, "site", site))));
        }, "GET", "POST");
    }
}
