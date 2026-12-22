package org.daemoxcp.web.handlers.ssl;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.handlers.vhost.SiteApi;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * Every site's certificate and key root's only again (SiteKeys), in one click: {@code POST} with no body and the
 * X-CSRF-Token header, with an audit line. nginx's master reads them as root; a key nginx cannot read is Cloudflare's
 * error 525.
 *
 * <p>Until 05/12/2026 an answer had no charset, an error put its own text on the page, and nginx's reload had no time
 * bound; now each is as in SiteApi, the reload is NginxControl's (SITES-OUT-OF-ROOT.md stage 6a). Since stage 6c the page
 * runs in the work part, and root does the work and writes the line (SiteOps).
 */
public class FixAllSslPermissionsApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(FixAllSslPermissionsApi.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!SiteApi.csrf(exchange, sessionId) || !SiteApi.noBody(exchange)) return;

            // Done by root, which writes the line (SiteOps "sites_keys"): this page runs in the work part (stage 6c).
            JSONObject a = org.daemoxcp.web.system.WorkOps.call("sites_keys", new JSONObject());
            if (a.optBoolean("noFolder")) {
                SiteApi.fail(exchange, 404, "server.vhost.check.noDir");
                return;
            }
            JSONArray fixed = new JSONArray(), failed = new JSONArray();
            for (Object d : a.getJSONArray("fixed")) fixed.put(new JSONObject().put("domain", d).put("action", I18n.tr("server.vhost.fix.perms")));
            for (Object d : a.getJSONArray("failed")) failed.put(new JSONObject().put("domain", d).put("error", I18n.tr("server.diag.permsFailed")));
            boolean reloaded = a.getBoolean("reloaded");

            SiteApi.send(exchange, 200, new JSONObject().put("success", true)
                    .put("fixed", fixed).put("fixed_count", fixed.length())
                    .put("failed", failed).put("failed_count", failed.length())
                    .put("nginx_reloaded", reloaded)
                    .put("message", I18n.trn("server.diag.permsFixed", fixed.length(), java.util.Map.of())));
        }, "POST");
    }
}
