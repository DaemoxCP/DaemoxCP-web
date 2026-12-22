package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * A site's certificate card (VHOST-OVERHAUL.md stage 4): the certificate in use (its end, its issuer, its names), whether
 * Let's Encrypt renews it and its last try. GET reads it ({@code ?domain=}), every site's ({@code ?all=1}) or follows a
 * job ({@code ?jobId=}); POST, with the X-CSRF-Token header: {@code issue} (the certificate from Let's Encrypt now,
 * renewed by the panel from then on), {@code stop} (no longer renewed: the certificate stays until it ends),
 * {@code install_acme} (acme.sh's package, system.manage with a recent confirmation, the package turn). An order is a job
 * the page follows; its log is on disk too, root's.
 *
 * <p>Since SITES-OUT-OF-ROOT.md stage 6c the page runs in the work part: root reads the card, orders, stops, installs
 * and writes the lines (SiteCertificate, through SiteOps), each change only for the request whose action root checked.
 * What root refused (acme.sh not installed, another order or package job running) is a 409, the server's state not one
 * for it (SiteApi.relay). Until 06/12/2026 those refusals were a 200, another method had no Allow, no name was a 404
 * (PAGES-SHAPE.md section 17).
 */
public class VhostCertificateApi implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(VhostCertificateApi.class.getName());
    private static final int MAX_BODY = 4096;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) get(exchange);
            else post(exchange, sessionId);
        }, "GET", "POST");
    }

    private static void get(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        // jobId, as the root part's gate names a job's id ("job" is a 64-hex token there): another name never reaches here.
        String job = SiteApi.param(query, "jobId");
        if (job != null) {
            JSONObject j = WorkOps.call("site_cert_job", new JSONObject().put("job", job)).optJSONObject("job");
            if (j == null) SiteApi.fail(exchange, 404, "server.acme.noJob");
            else SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("job", j));
            return;
        }
        if ("1".equals(SiteApi.param(query, "all"))) {
            // The Sites list: each site's certificate, its end and whether Let's Encrypt renews it.
            JSONObject sites = WorkOps.call("sites_certs", new JSONObject()).getJSONObject("sites");
            SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("sites", sites));
            return;
        }
        String domain = SiteApi.named(exchange, SiteApi.param(query, "domain"));
        if (domain == null) return;
        JSONObject a = WorkOps.call("site_cert_state", new JSONObject().put("domain", domain));
        if (!SiteApi.exists(exchange, a)) return;
        SiteApi.send(exchange, 200, a.getJSONObject("state"));
    }

    private static void post(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.csrf(exchange, sessionId)) return;
        JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
        if (request == null) return;
        // The action a string, or none (an action that is not one is said once the name is known).
        String action = request.opt("action") instanceof String a ? a : "";
        if (action.equals("install_acme")) {
            SiteApi.relay(exchange, 200, WorkOps.call("acme_install", new JSONObject()).getJSONObject("result"), 409);
            return;
        }
        // The name as it came, never trimmed (rule r4); a name that is no site's is said first, whatever the action.
        if (!(request.opt("domain") instanceof String domain) || domain.isEmpty()) {
            SiteApi.fail(exchange, 400, "server.vhost.domainRequired");
            return;
        }
        String op = switch (action) {
            case "issue" -> "site_cert_issue";
            case "stop" -> "site_cert_stop";
            default -> "site_cert_state";
        };
        JSONObject a = WorkOps.call(op, new JSONObject().put("domain", domain));
        if (!SiteApi.exists(exchange, a)) return;
        if (op.equals("site_cert_state")) {
            SiteApi.fail(exchange, 400, "server.common.invalidAction");
            return;
        }
        SiteApi.relay(exchange, 200, a.getJSONObject("result"), 409);
    }
}
