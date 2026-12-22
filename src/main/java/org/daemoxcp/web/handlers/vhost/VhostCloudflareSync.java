package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * Whether deleting a site removes its Cloudflare records too: {@code GET} the switch of every site,
 * {@code POST {"vhost", "enabled"}} with the X-CSRF-Token header one site's, with an audit line (SITES-OUT-OF-ROOT.md
 * stage 6a). Until 06/12/2026 the token came in the body and went back in the answer, and a refusal was
 * {@code {"success": false, "message"}} (PAGES-SHAPE.md section 17).
 */
public class VhostCloudflareSync implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(VhostCloudflareSync.class.getName());

    /** The largest body: a name and a switch. */
    static final int MAX_BODY = 2000;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        // Read and saved by root, which writes the line (SITES-OUT-OF-ROOT.md stage 6c): this page runs in the work part,
        // which has neither the sites' folder nor the panel's database.
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                JSONObject states = org.daemoxcp.web.system.WorkOps.call("sites_sync", new JSONObject()).getJSONObject("sync");
                SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("cloudflareSync", states));
                return;
            }
            if (!SiteApi.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            if (!(request.opt("vhost") instanceof String vhost) || vhost.isEmpty()) {
                SiteApi.fail(exchange, 400, "server.vhost.domainRequired");
                return;
            }
            if (!(request.opt("enabled") instanceof Boolean enabled)) {
                SiteApi.fail(exchange, 400, "server.vhost.syncMissing");
                return;
            }
            JSONObject a = org.daemoxcp.web.system.WorkOps.call("site_sync", new JSONObject().put("domain", vhost).put("enabled", enabled));
            if (!SiteApi.exists(exchange, a)) return;
            if (!a.optBoolean("saved")) {
                SiteApi.fail(exchange, 500, "server.vhost.syncNotSaved");
                return;
            }
            LOGGER.info("Cloudflare sync on deletion of " + vhost + ": "
                    + (enabled ? "on" : "off") + " (" + Main.sessionsManager.getUsername(sessionId) + ")");
            SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("vhost", vhost).put("enabled", enabled));
        }, "GET", "POST");
    }
}
