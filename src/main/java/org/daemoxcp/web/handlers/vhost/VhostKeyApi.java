package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * A site's private key, on request (SITES-OUT-OF-ROOT.md stage 6a): the edit page no longer carries it. Only to who
 * manages sites, after a recent confirmation of who they are every time (Access.confirmingEvery, in Routes), with an
 * audit line; never kept by the browser. {@code GET /api/vhost_key?vhostname=<site>}. Until 06/12/2026 a refusal was
 * {@code {"success": false, "message"}} and no name a 404 (PAGES-SHAPE.md section 17).
 */
public class VhostKeyApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(VhostKeyApi.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            String site = SiteApi.named(exchange, SiteApi.param(exchange.getRequestURI().getRawQuery(), "vhostname"));
            if (site == null) return;
            // Read by root, which writes the line: only the site this request asked for, only once for it, only a site
            // the panel has (SITES-OUT-OF-ROOT.md stage 6c). This page runs in the work part, which has no key.
            JSONObject a = org.daemoxcp.web.system.WorkOps.call("site_key", new JSONObject().put("domain", site));
            if (!SiteApi.exists(exchange, a)) return;
            if (!a.has("key")) {
                SiteApi.fail(exchange, 404, "server.vhost.keyMissing");
                return;
            }
            SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("site", site).put("key", a.getString("key")));
        }, "GET");
    }
}
