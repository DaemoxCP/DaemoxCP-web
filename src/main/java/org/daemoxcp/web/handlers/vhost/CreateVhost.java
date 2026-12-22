package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * A new site (VHOST-OVERHAUL.md stage 5): {@code POST} with the X-CSRF-Token header, the making a job the page follows
 * ({@code GET ?jobId=}); {@code GET ?form=1} what the form offers (the PHP choices, whether acme.sh is installed). Since
 * SITES-OUT-OF-ROOT.md stage 6c the page runs in the work part: the session, the token and the size of the body are
 * checked here, and root checks what was asked, makes the site and writes its line (SiteMaking, through SiteOps); its
 * answer goes to the page in the pages' shape (SiteApi.relay).
 *
 * <p>Until 06/12/2026 the token came in the body and went back in the answer, a refusal was {@code {"error": true,
 * "message"}} and the panel's own one {@code {"Error", "Message"}}, the method was asked before the session
 * (PAGES-SHAPE.md section 17).
 */
public class CreateVhost implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(CreateVhost.class.getName());

    /** The largest body: the certificates can be large, never without a bound. */
    static final int MAX_BODY = 100000;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                get(exchange);
                return;
            }
            if (!SiteApi.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            // The body as it came: root reads what the making needs and checks every value (SiteMaking).
            SiteApi.relay(exchange, WorkOps.call("site_make", request));
        }, "GET", "POST");
    }

    /** A making followed ({@code ?jobId=}), or what the form offers ({@code ?form=1}): root's answer. */
    private static void get(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        // jobId, as the root part's gate names a job's id ("job" is a 64-hex token there).
        String id = SiteApi.param(query, "jobId");
        if (id != null) {
            JSONObject j = WorkOps.call("site_make_job", new JSONObject().put("job", id)).optJSONObject("job");
            if (j == null) SiteApi.fail(exchange, 404, "server.vhost.noJob");
            else SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("job", j));
            return;
        }
        if ("1".equals(SiteApi.param(query, "form"))) {
            SiteApi.send(exchange, 200, WorkOps.call("site_form", new JSONObject()));
            return;
        }
        SiteApi.fail(exchange, 400, "server.common.badRequest");
    }
}
