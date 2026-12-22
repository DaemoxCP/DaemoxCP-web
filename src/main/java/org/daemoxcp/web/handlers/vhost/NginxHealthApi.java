package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * nginx's health: {@code GET} the diagnosis, {@code POST} (no body, the X-CSRF-Token header) the repair, with an audit
 * line. Endpoint: /api/nginx_health. Since SITES-OUT-OF-ROOT.md stage 6c the page runs in the work part, and root
 * diagnoses and repairs (NginxHealth).
 *
 * <p>The repair of the file is NginxRepair's: one step, the file of before kept beside it, put back when nginx refuses
 * the result. Until 05/12/2026 it was written here in place up to three times and left refused; the token was compared
 * with equals, the answers had no charset, nginx -t and the restarts had no time bound (the output was read before
 * the wait), and an error put its own text on the page. Until 06/12/2026 "success" said nginx's health too (a problem
 * found was a 200 with {@code "success": false}); now the diagnosis says it in "healthy", and a repair not complete is a
 * 500 (PAGES-SHAPE.md section 17).
 */
public class NginxHealthApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(NginxHealthApi.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            // Diagnosed and repaired by root, which writes the repair's line (SiteOps): this page runs in the work part.
            if ("GET".equals(exchange.getRequestMethod())) {
                SiteApi.send(exchange, 200, org.daemoxcp.web.system.WorkOps.call("nginx_state", new JSONObject()));
                return;
            }
            if (!SiteApi.csrf(exchange, sessionId) || !SiteApi.noBody(exchange)) return;
            // The session's token stays the same (until 06/12/2026 it was sent back here): the page keeps the one it has.
            // Not repaired (a step failed, or the diagnosis after still finds something): a failure (500) with what was
            // done and what was not, never a 200 whose "success" is false (until 06/12/2026).
            JSONObject r = org.daemoxcp.web.system.WorkOps.call("nginx_repair", new JSONObject());
            boolean repaired = r.optBoolean("repaired");
            r.remove("repaired");
            if (repaired) SiteApi.send(exchange, 200, r.put("success", true));
            else SiteApi.send(exchange, 500, r.put("success", false).put("error", I18n.tr("server.health.fix.notAll")));
        }, "GET", "POST");
    }
}
