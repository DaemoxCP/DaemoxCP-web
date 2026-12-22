package org.daemoxcp.web.handlers.account;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.WebConfig;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Set;
import java.util.logging.Logger;

/**
 * GET /api/theme: the theme of the session's administrator ("auto", "light" or "dark"). POST {theme}, the session's CSRF
 * token in the X-CSRF-Token header: saved for that administrator. A personal view of the panel, which changes nothing
 * of the machine: no line in the audit log.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method was refused in English without Allow,
 * the body was read with no bound, the token came in the body, a request without a theme saved "auto", and the answers
 * had no charset and could be kept by the browser.
 */
public class ThemeApi implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(ThemeApi.class.getName());

    /** The longest body: one word. Beyond it 413, never read further. */
    static final int MAX_BODY = 256;

    /** The themes the page knows; the value goes back inside the pages, so nothing else is ever saved. */
    static final Set<String> THEMES = Set.of("auto", "light", "dark");

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            String username = admin(sessionId);
            if ("GET".equals(exchange.getRequestMethod())) {
                String theme = AuthStore.adminTheme(username);
                ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true)
                        .put("theme", THEMES.contains(theme) ? theme : "auto"));
                return;
            }
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject req = ExchangeHelpers.request(exchange, MAX_BODY);
            if (req == null) return;
            if (!(req.opt("theme") instanceof String theme) || !THEMES.contains(theme)) {
                ExchangeHelpers.fail(exchange, 400, "server.common.badData");
                return;
            }
            if (!AuthStore.setAdminTheme(username, theme)) {
                ExchangeHelpers.fail(exchange, 500, "server.common.saveFailed");
                return;
            }
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("theme", theme));
        }, "GET", "POST");
    }

    /**
     * The session's administrator; for a session of before the names, the one of the old configuration ("" when there is
     * none, which no administrator's row has: read as "auto", never saved).
     */
    static String admin(String sessionId) {
        String username = Main.sessionsManager.getUsername(sessionId);
        return username != null ? username : WebConfig.legacyUsername();
    }
}
