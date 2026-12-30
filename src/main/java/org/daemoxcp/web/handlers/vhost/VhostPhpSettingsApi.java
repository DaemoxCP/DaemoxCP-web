package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.logging.Logger;

/**
 * A site's PHP error settings: one of the panel's profiles (SiteConfig.PHP_ERRORS), its file drawn again with it.
 * {@code GET /vhost_php_api?domain=<site>} reads it; {@code POST {"action": "set_preset", "domain", "preset"}} with the
 * X-CSRF-Token header sets it.
 *
 * <p>Until 05/12/2026 a name that is no site's passed with the shape of a domain only, and a profile was set on it; a
 * missing profile became "production"; another method had no answer at all; the body was read whole whatever its size;
 * the query was decoded twice. Each value is now taken as it came and refused when it is not right (rule r4).
 *
 * <p>Since SITES-OUT-OF-ROOT.md stage 6c it runs in the work part: the profile is read and set by root (WorkOps
 * "site_state" and "site_setting", SiteOps), which checks the site and the profile again, draws the file and writes
 * the audit line. Until 06/12/2026 the token came in the body and went back in every answer, and a refusal was
 * {@code {"success": false, "message"}} (PAGES-SHAPE.md section 17).
 */
public class VhostPhpSettingsApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(VhostPhpSettingsApi.class.getName());

    // The panel's profiles of PHP's error settings.
    private static final Map<String, String> PHP_PRESETS = org.daemoxcp.web.system.SiteConfig.PHP_ERRORS;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) get(exchange);
            else post(exchange, sessionId);
        }, "GET", "POST");
    }

    private static void get(HttpExchange exchange) throws IOException {
        String domain = SiteApi.named(exchange, SiteApi.param(exchange.getRequestURI().getRawQuery(), "domain"));
        if (domain == null) return;
        JSONObject s = WorkOps.call("site_state", new JSONObject().put("domain", domain));
        if (!SiteApi.exists(exchange, s)) return;
        SiteApi.send(exchange, 200, new JSONObject().put("success", true)
                .put("settings", settingsOf(s.getString("phpErrors"))).put("own", s.getJSONArray("own")).put("presets", new JSONArray(PHP_PRESETS.keySet())));
    }

    private static void post(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.csrf(exchange, sessionId)) return;
        JSONObject request = ExchangeHelpers.request(exchange, SiteAudit.MAX_BODY);
        if (request == null) return;
        if (!"set_preset".equals(request.opt("action"))) {
            SiteApi.fail(exchange, 400, "server.common.invalidAction");
            return;
        }
        if (!(request.opt("domain") instanceof String domain) || domain.isEmpty()) {
            SiteApi.fail(exchange, 400, "server.vhost.domainRequired");
            return;
        }
        if (!(request.opt("preset") instanceof String preset) || !PHP_PRESETS.containsKey(preset)) {
            SiteApi.fail(exchange, 400, "server.vhost.php.presetInvalid");
            return;
        }
        // The site's file drawn again with the profile (SiteConfig, root's): refused by nginx, put back as it was.
        JSONObject a = WorkOps.call("site_setting", new JSONObject().put("domain", domain).put("value", preset));
        if (!SiteApi.exists(exchange, a)) return;
        if (!a.optBoolean("ok")) {
            LOGGER.warning("PHP error settings of " + domain + " not set: " + a.optString("why"));
            SiteApi.failText(exchange, 500, I18n.tr("server.vhost.php.presetFailed") + " " + SiteApi.withoutPaths(org.daemoxcp.web.system.SiteConfig.said(a.optString("why"))));
            return;
        }
        SiteApi.send(exchange, 200, new JSONObject().put("success", true)
                .put("message", I18n.tr("server.vhost.php.presetApplied", Map.of("preset", preset))));
    }

    /** A site's PHP error settings: the profile (one of the panel's, as root keeps it), and its values for the page. */
    private static JSONObject settingsOf(String preset) {
        JSONObject settings = new JSONObject().put("preset", preset);
        for (String pair : PHP_PRESETS.get(preset).split("\\\\n")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2) settings.put(kv[0].strip(), kv[1].strip());
        }
        return settings;
    }
}
