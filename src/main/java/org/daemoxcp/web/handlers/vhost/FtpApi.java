package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.logging.Logger;

/**
 * The FTP server and the sites' FTP users. GET reads them, or follows a job ({@code ?jobId=}); POST, with the X-CSRF-Token header: {@code turn_on},
 * {@code turn_off} (the server: system.manage), {@code add_user}, {@code change_user}, {@code new_password},
 * {@code remove_user} (a site's: files.manage). Each change with a recent confirmation of who asks it. In the work part:
 * root reads, does and writes the line (SiteFtp).
 */
public class FtpApi implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(FtpApi.class.getName());
    /** A user's addresses, fifty with their labels, are in it. */
    private static final int MAX_BODY = 16 << 10;
    private static final Map<String, String> SERVER = Map.of("turn_on", "ftp_on", "turn_off", "ftp_off", "start_again", "ftp_users_again"),
            USERS = Map.of("add_user", "ftp_user_add", "change_user", "ftp_user_change", "new_password", "ftp_user_password", "remove_user", "ftp_user_remove");

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) get(exchange);
            else post(exchange, sessionId);
        }, "GET", "POST");
    }

    private static void get(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery(), job = SiteApi.param(query, "jobId");
        if (job != null) {
            JSONObject j = WorkOps.call("ftp_job", new JSONObject().put("job", job)).optJSONObject("job");
            if (j == null) SiteApi.fail(exchange, 404, "server.ftp.err.noJob");
            else SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("job", j));
            return;
        }
        SiteApi.send(exchange, 200, WorkOps.call("ftp_state", new JSONObject()));
    }

    private static void post(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.csrf(exchange, sessionId)) return;
        JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
        if (request == null) return;
        String action = request.opt("action") instanceof String a ? a : "";
        if (SERVER.containsKey(action)) {
            SiteApi.relay(exchange, 200, WorkOps.call(SERVER.get(action), request).getJSONObject("result"), 409);
            return;
        }
        if (!USERS.containsKey(action)) {
            SiteApi.fail(exchange, 400, "server.common.invalidAction");
            return;
        }
        if (!(request.opt("domain") instanceof String domain) || domain.isEmpty()) {
            SiteApi.fail(exchange, 400, "server.vhost.domainRequired");
            return;
        }
        JSONObject a = WorkOps.call(USERS.get(action), request);
        if (SiteApi.exists(exchange, a)) SiteApi.relay(exchange, 200, a.getJSONObject("result"), 400);
    }
}
