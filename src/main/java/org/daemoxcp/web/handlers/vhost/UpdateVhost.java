package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * A site's form saved (/modify_virtualhost): its aliases and its certificate, {@code POST} with the X-CSRF-Token header.
 * Since SITES-OUT-OF-ROOT.md stage 6c the page runs in the work part: the session, the token and the size of the body
 * are checked here, and root checks the values, installs them and writes the line (SiteUpdate, through SiteOps), its
 * answer going to the page in the pages' shape (SiteApi.relay). Before the session and the token were asked, anyone who
 * reached the panel could rewrite the nginx configuration and the certificates of a site, with whatever name they
 * wanted. Until 06/12/2026 the token came in the body and a refusal was {@code {"error": true, "message", "statusCode",
 * "timestamp"}}, the method asked before the session (PAGES-SHAPE.md section 17).
 */
public class UpdateVhost implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(UpdateVhost.class.getName());

    /** The largest body: the certificates can be large, never without a bound. */
    static final int MAX_BODY = 100000;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!SiteApi.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            // The body as it came: root reads what the change needs and checks every value (SiteUpdate).
            SiteApi.relay(exchange, WorkOps.call("site_update", request));
        }, "POST");
    }
}
