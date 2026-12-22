package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * The system user of each site. GET: how each site's PHP runs (user, socket, owner of the folder); ?action=php&site=...
 * one site's PHP version. POST with the X-CSRF-Token header: {action: "isolate", vhost} creates the site's user and pool
 * and moves its PHP there; {action: "isolate_all"} the same for every non-isolated site; {action: "php_version", vhost,
 * phpChoice} the site's PHP moved to another version, a job the page follows ({action: "php_version_status", jobId}).
 *
 * <p>Since SITES-OUT-OF-ROOT.md stage 6c the page runs in the work part: root reads, isolates, moves the PHP and writes
 * the lines (SiteOps, SiteUser, SitePhpVersion), its answers going to the page in the pages' shape (SiteApi.relay): an
 * isolation that did not finish 500 with its steps, a PHP choice refused 400, a job no one has 404. Until 06/12/2026
 * those were a 200, the token came in the body and went back in every answer, and the query's last value was taken
 * (PAGES-SHAPE.md section 17).
 */
public class VhostUsers implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(VhostUsers.class.getName());

    /** The largest body: an action, a name, a choice. */
    static final int MAX_BODY = 2000;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) get(exchange);
            else post(exchange, sessionId);
        }, "GET", "POST");
    }

    private static void get(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        // ?action=php&site=...: one site's PHP version (PHP-JAILS.md stage 2).
        if ("php".equals(SiteApi.param(query, "action"))) {
            String site = SiteApi.named(exchange, SiteApi.param(query, "site"));
            if (site == null) return;
            JSONObject a = WorkOps.call("site_php_state", new JSONObject().put("domain", site));
            if (!SiteApi.exists(exchange, a)) return;
            SiteApi.send(exchange, 200, a.getJSONObject("state"));
            return;
        }
        SiteApi.send(exchange, 200, WorkOps.call("sites_users", new JSONObject()));
    }

    private static void post(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.csrf(exchange, sessionId)) return;
        JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
        if (request == null) return;
        // Done by root, which writes the lines with who asked (SiteOps): this page runs in the work part.
        String action = request.opt("action") instanceof String a ? a : "";
        switch (action) {
            case "isolate" -> {
                String vhost = named(exchange, request, "vhost");
                if (vhost == null) return;
                JSONObject a = WorkOps.call("site_isolate", new JSONObject().put("domain", vhost));
                if (SiteApi.exists(exchange, a)) SiteApi.relay(exchange, 200, a.getJSONObject("result"), 500);
            }
            case "isolate_all" -> SiteApi.relay(exchange, 200, WorkOps.call("sites_isolate", new JSONObject()), 500);
            // The site's PHP version (PHP-JAILS.md stage 2): a job the page follows; a choice not one of the server's, 400.
            case "php_version" -> {
                String vhost = named(exchange, request, "vhost");
                if (vhost == null) return;
                if (!(request.opt("phpChoice") instanceof String choice)) {
                    SiteApi.fail(exchange, 400, "server.sitePhp.badChoice");
                    return;
                }
                JSONObject a = WorkOps.call("site_php", new JSONObject().put("domain", vhost).put("choice", choice));
                if (SiteApi.exists(exchange, a)) SiteApi.relay(exchange, 200, a.getJSONObject("result"), 400);
            }
            case "php_version_status" -> {
                if (!(request.opt("jobId") instanceof String job) || job.isEmpty()) {
                    SiteApi.fail(exchange, 404, "server.php.ext.noJob");
                    return;
                }
                SiteApi.relay(exchange, 200, WorkOps.call("site_php_status", new JSONObject().put("job", job)), 404);
            }
            default -> SiteApi.fail(exchange, 400, "server.common.invalidAction");
        }
    }

    /** A site's name the body gives, a string as it came (root checks it); otherwise null, 400 answered (rule r4). */
    private static String named(HttpExchange exchange, JSONObject request, String key) throws IOException {
        return SiteApi.named(exchange, request.opt(key) instanceof String s ? s : null);
    }
}
