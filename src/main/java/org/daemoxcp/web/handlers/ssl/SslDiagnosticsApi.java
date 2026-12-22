package org.daemoxcp.web.handlers.ssl;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.handlers.vhost.SiteApi;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * Complete SSL Diagnostics API
 * Runs comprehensive checks on nginx, certificates, and SSL configuration: {@code GET}, optionally {@code ?domain=<site>}.
 *
 * <p>Until 05/12/2026 the commands had no time bound (their output read before the wait), an error became JSON put
 * together by hand with its own text, nginx "not running" read as running, and an EC key was never its certificate's.
 * Now the answers are as in SiteApi, the commands bounded, the certificates read in Java (SITES-OUT-OF-ROOT.md 6a).
 * Since stage 6c the page runs in the work part, and root makes the diagnosis (SslDiagnostics).
 */
public class SslDiagnosticsApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(SslDiagnosticsApi.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            // An optional site: one the panel has, root's answer (until 05/12/2026 any text, taken raw, gave an empty list).
            String specificDomain = ExchangeHelpers.param(exchange.getRequestURI().getRawQuery(), "domain");
            JSONObject args = new JSONObject();
            if (specificDomain != null) {
                if (SiteApi.named(exchange, specificDomain) == null) return;
                args.put("domain", specificDomain);
            }
            JSONObject answer = org.daemoxcp.web.system.WorkOps.call("ssl_diagnostics", args);
            if (!SiteApi.exists(exchange, answer)) return;
            SiteApi.send(exchange, 200, answer.getJSONObject("report"));
        }, "GET");
    }
}
