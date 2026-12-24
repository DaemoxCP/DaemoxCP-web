package org.daemoxcp.web.handlers.system;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.system.PanelInfo;
import org.daemoxcp.web.system.ReleaseCheck;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.WebConfig;
import org.json.JSONObject;

import java.io.IOException;
import java.time.Instant;
import java.util.logging.Logger;

/**
 * The Home's card about the panel itself, the same as DaemoxCP Mail's (23/12/2026). Two reads, each with its own
 * permission in Routes:
 * <ul>
 *   <li>GET /api/panel_info: since when it has been running, whether whoever asks can see the rest, and, for them, a new
 *       release (ReleaseCheck's last answer, without the network). With home.view;</li>
 *   <li>GET /api/panel_details ({@link Details}): version, commit, the jar's fingerprint, Java, the system, the process.
 *       With system.view: it is asked only when the card is opened.</li>
 * </ul>
 */
public class PanelCard implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(PanelCard.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            boolean details = AuthStore.adminByUsername(Main.sessionsManager.getUsername(sessionId))
                    .map(a -> AuthStore.may(a, "system.view")).orElse(false);
            JSONObject r = PanelInfo.uptime(Instant.now(), details);
            if (details) r.put("release", ReleaseCheck.available());
            ExchangeHelpers.json(exchange, 200, r);
        }, "GET");
    }

    /** GET /api/panel_details: what the panel runs with. Changes nothing. */
    public static class Details implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            ExchangeHelpers.serve(exchange, LOGGER, sessionId ->
                    ExchangeHelpers.json(exchange, 200, PanelInfo.details(WebConfig.panelPort())), "GET");
        }
    }
}
