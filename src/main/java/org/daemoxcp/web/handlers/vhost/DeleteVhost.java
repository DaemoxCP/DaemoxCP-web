package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * /delete_vhost: delete a virtual host, and only that. Since SITES-OUT-OF-ROOT.md stage 6c the page runs in the work
 * part: here are the session, the CSRF token and the shape of the request; root deletes (VirtualHost) and writes the line
 * (SiteOps), its answer going to the page in the pages' shape (SiteApi.relay).
 *
 * <pre>
 * GET  ?vhostname=&lt;name&gt;          preview: what is removed, what stays, which DNS records exist on Cloudflare.
 *                                 Changes nothing.
 * POST {"vhost"}, X-CSRF-Token    delete: nginx configuration into the archive, nginx -t (if it fails everything is
 *                                 put back), reload, then the site's DNS records and its user.
 * </pre>
 *
 * The site's folder is not touched. Before, this route deleted it, with a GET without session or CSRF and with the name
 * taken from the query as it was: "vhostname=.." deleted /home. Until 06/12/2026 the token came in the body and went
 * back in the answer, and a refusal was {@code {"success": false, "message"}} (PAGES-SHAPE.md section 17).
 */
public class DeleteVhost implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(DeleteVhost.class.getName());

    /** The largest body: a name. */
    static final int MAX_BODY = 20000;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                String vhost = SiteApi.param(exchange.getRequestURI().getRawQuery(), "vhostname");
                SiteApi.relay(exchange, WorkOps.call("site_delete_preview", new JSONObject().put("vhost", vhost == null ? "" : vhost)));
                return;
            }
            if (!SiteApi.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            // The name a string, as it came (root checks it); another type is refused, never made into one (rule r4).
            if (!(request.opt("vhost") instanceof String vhost)) {
                SiteApi.fail(exchange, 400, "server.vhost.domainRequired");
                return;
            }
            // What to remove from Cloudflare is decided by the server: the page sends no records, and whether to sync is
            // decided by the virtual host's setting, not by the request.
            SiteApi.relay(exchange, WorkOps.call("site_delete", new JSONObject().put("vhost", vhost)));
        }, "GET", "POST");
    }
}
