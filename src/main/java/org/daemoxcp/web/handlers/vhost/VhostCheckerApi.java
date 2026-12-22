package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * Complete VirtualHost Checker and Fixer API
 * GET  - Scans all vhosts and returns issues
 * POST - Fixes all identified issues (an empty JSON object, the X-CSRF-Token header), with an audit line
 *
 * <p>Until 05/12/2026 the token was compared with equals, an answer had no charset, and an error put its own text on
 * the page; now each is as in SiteApi (SITES-OUT-OF-ROOT.md stage 6a). Since stage 6c the page runs in the work part,
 * and root checks, fixes and writes the line (SiteChecker).
 */
public class VhostCheckerApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(VhostCheckerApi.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            // Checked and fixed by root, which writes the fix's line (SiteChecker): this page runs in the work part.
            if ("GET".equals(exchange.getRequestMethod())) {
                JSONObject scan = org.daemoxcp.web.system.WorkOps.call("sites_check", new JSONObject());
                if (scan.optBoolean("noFolder"))
                    SiteApi.fail(exchange, 404, "server.vhost.check.noDir");
                else SiteApi.send(exchange, 200, scan);
                return;
            }
            if (!SiteApi.csrf(exchange, sessionId)) return;
            // The page sends an empty object: anything else is refused, never read whole.
            JSONObject request = ExchangeHelpers.request(exchange, SiteAudit.MAX_BODY);
            if (request == null) return;
            if (!request.isEmpty()) {
                SiteApi.fail(exchange, 400, "server.common.badRequest");
                return;
            }
            SiteApi.send(exchange, 200, org.daemoxcp.web.system.WorkOps.call("sites_fix", new JSONObject()));
        }, "GET", "POST");
    }
}
