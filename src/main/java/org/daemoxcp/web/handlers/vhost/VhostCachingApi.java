package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * A site's static files cached by the browser or not: {@code GET ?domain=} reads it from the site's settings (SiteConfig),
 * {@code POST {"domain", "enabled", "days"}} with the X-CSRF-Token header changes it.
 *
 * <p>Until 05/12/2026 the query was decoded twice, the name trimmed, a missing or wrong "enabled" turned the caching off,
 * the days were brought into 1-365 or made 30, the body was read whole whatever its size, another method got an English
 * text without its Allow, and an unexpected error put its own text on the page; now each value is refused when it is not
 * right (rule r4), the rest is as in SiteApi, and the change has its audit line (SITES-OUT-OF-ROOT.md stage 6a).
 *
 * <p>Since stage 6c it runs in the work part: the setting is read and changed by root (WorkOps "site_state" and
 * "site_setting", SiteOps), which checks the site and the days again, draws the file and writes the audit line.
 */
public class VhostCachingApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(VhostCachingApi.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) read(exchange);
            else change(exchange, sessionId);
        }, "GET", "POST");
    }

    private void read(HttpExchange exchange) throws IOException {
        // The query as it came, decoded once.
        String domain = SiteApi.named(exchange, ExchangeHelpers.param(exchange.getRequestURI().getRawQuery(), "domain"));
        if (domain == null) return;
        // From the site's settings, which its file is drawn from (SiteConfig), not from the file's text: root's.
        JSONObject s = org.daemoxcp.web.system.WorkOps.call("site_state", new JSONObject().put("domain", domain));
        if (!SiteApi.exists(exchange, s)) return;
        int cachingDays = s.getInt("cachingDays");
        boolean enabled = cachingDays > 0;
        SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("enabled", enabled).put("days", enabled ? cachingDays : 30).put("own", s.getJSONArray("own")));
    }

    private void change(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.csrf(exchange, sessionId)) return;
        JSONObject request = ExchangeHelpers.request(exchange, SiteAudit.MAX_BODY);
        if (request == null) return;
        String domain = SiteApi.named(exchange, request.opt("domain") instanceof String d ? d : null);
        if (domain == null) return;
        // "enabled" a JSON boolean, the days a whole number from 1 to 365 when on and absent when off: anything else is
        // refused, never made into a value it was not.
        if (!(request.opt("enabled") instanceof Boolean enabled)) {
            SiteApi.fail(exchange, 400, "server.vhost.cacheInvalid");
            return;
        }
        int days = 0;
        if (enabled) {
            if (!(request.opt("days") instanceof Integer d) || d < 1 || d > 365) {
                SiteApi.fail(exchange, 400, "server.vhost.cacheDaysInvalid");
                return;
            }
            days = d;
        } else if (request.has("days")) {
            SiteApi.fail(exchange, 400, "server.vhost.cacheDaysInvalid");
            return;
        }
        JSONObject r = org.daemoxcp.web.system.WorkOps.call("site_setting", new JSONObject().put("domain", domain).put("value", days));
        if (!SiteApi.exists(exchange, r)) return;
        if (!r.optBoolean("ok")) {
            String why = r.optString("why");
            LOGGER.warning("Caching of " + domain + " not changed: " + why);
            SiteApi.failText(exchange, 500, I18n.tr("server.vhost.cacheNotSet", java.util.Map.of("why", SiteApi.withoutPaths(org.daemoxcp.web.system.SiteConfig.said(why)))));
            return;
        }
        LOGGER.info("Caching " + (enabled ? "enabled (" + days + "d)" : "disabled") + " for " + domain);
        SiteApi.send(exchange, 200, new JSONObject().put("success", true)
                .put("message", enabled ? I18n.tr("server.vhost.cacheOn", java.util.Map.of("days", days)) : I18n.tr("server.vhost.cacheOff")));
    }
}
