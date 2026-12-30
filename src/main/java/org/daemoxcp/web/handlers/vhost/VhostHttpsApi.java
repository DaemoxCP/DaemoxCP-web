package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.SiteConfig;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * A site's response headers (VHOST-OVERHAUL.md stage 3): X-Content-Type-Options, Referrer-Policy and X-Frame-Options, on
 * by default, each of which the site can turn off, and HSTS's {@code preload}, off by default. HSTS itself is always
 * there, two years with the subdomains (the owner's rule: always and only HTTPS). GET reads them, POST (with the CSRF
 * token) draws the site's file again from them (SiteConfig: checked, nginx -t, put back if refused, reloaded).
 *
 * <p>Since SITES-OUT-OF-ROOT.md stage 6c it runs in the work part: the headers are read and changed by root (WorkOps
 * "site_state", "sites_preload" and "site_setting", SiteOps), which checks the site and the switches again, draws
 * the file and writes the audit line. Until 06/12/2026 another method had no Allow and no name was a 404
 * (PAGES-SHAPE.md section 17).
 */
public class VhostHttpsApi implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(VhostHttpsApi.class.getName());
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
        if ("1".equals(SiteApi.param(query, "all"))) {
            // The Sites list (VHOST-OVERHAUL.md stage 5): each site's HSTS preload (HSTS itself is on everywhere), root's.
            JSONObject preload = WorkOps.call("sites_preload", null).getJSONObject("sites"), sites = new JSONObject();
            for (String site : preload.keySet())
                sites.put(site, preload.isNull(site) ? JSONObject.NULL : new JSONObject().put("hstsPreload", preload.getBoolean(site)));
            SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("sites", sites));
            return;
        }
        String domain = SiteApi.named(exchange, SiteApi.param(query, "domain"));
        if (domain == null) return;
        JSONObject s = WorkOps.call("site_state", new JSONObject().put("domain", domain));
        if (!SiteApi.exists(exchange, s)) return;
        SiteApi.send(exchange, 200, answer(SiteConfig.Headers.strict(s.getJSONObject("headers"))).put("own", s.getJSONArray("own")));
    }

    /** What the page shows. */
    static JSONObject answer(SiteConfig.Headers h) {
        return new JSONObject().put("success", true).put("noSniff", h.noSniff()).put("referrerPolicy", h.referrerPolicy())
                .put("frameOptions", h.frameOptions()).put("hstsPreload", h.hstsPreload());
    }

    private static void post(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.csrf(exchange, sessionId)) return;
        JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
        if (request == null) return;
        // As it came, refused when not a site's (rule r4; until 05/12/2026 the body's name was trimmed): root says.
        if (!(request.opt("domain") instanceof String domain) || domain.isEmpty()) {
            SiteApi.fail(exchange, 400, "server.vhost.domainRequired");
            return;
        }
        SiteConfig.Headers h = SiteConfig.Headers.strict(request);
        if (h == null) {
            SiteApi.fail(exchange, 400, "server.common.badRequest");
            return;
        }
        JSONObject r = WorkOps.call("site_setting", new JSONObject().put("domain", domain).put("value", h.json()));
        if (!SiteApi.exists(exchange, r)) return;
        if (!r.optBoolean("ok")) {
            String why = r.optString("why");
            LOGGER.warning("HTTPS headers of " + domain + " not set: " + why);
            SiteApi.failText(exchange, 500, I18n.tr("server.vhost.httpsNotSet", java.util.Map.of("why", SiteApi.withoutPaths(org.daemoxcp.web.system.SiteConfig.said(why)))));
            return;
        }
        LOGGER.info("HTTPS headers of " + domain + ": " + h.switches());
        SiteApi.send(exchange, 200, answer(h).put("message", I18n.tr("server.vhost.httpsSaved")));
    }
}
