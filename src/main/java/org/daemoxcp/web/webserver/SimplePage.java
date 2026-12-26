package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A page of the panel, generated each time from PanelContent: one class for every page instead of a copy of the same
 * handler for each (stage 2 of PRIVILEGE-SEPARATION.md, 27/11/2026, put the other 18 here). It needs only a valid
 * session (the route's guard checks the permission), its data comes from the APIs: so the web part draws it,
 * without the panel's database (the cookie's name and the menu's services from WebConfig).
 */
public class SimplePage implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(SimplePage.class.getName());
    private final java.util.function.Supplier<String> page;

    /** The page (it lives as files of its own, Pages): served with the strict policy, as every answer is. */
    public SimplePage(java.util.function.Supplier<String> page) {
        this.page = page;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        Responses.addSecurityHeaders(exchange);
        try {
            if (!HostCheck.check_host(exchange)) { HostCheck.refuse(exchange); return; }
            // A page the menu does not have on this server, because its service is not installed: not there by its address
            // either. Until 26/12/2026 /kafka opened on a server without Kafka, every one of its numbers an error.
            String service = org.daemoxcp.web.content.Layout.serviceOf(exchange.getRequestURI().getPath());
            if (service != null && WebConfig.configured() && !WebConfig.installedServices().contains(service)) {
                SSLWebServer.pageNotFound(exchange);
                return;
            }
            // In the web part, as the root part says (SessionView, stage 6); its expiry moves on there.
            SessionView.Info session = SessionView.of(exchange);
            if (session == null) {
                exchange.getResponseHeaders().set("Location", "/index");
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            String content = PageRenderer.render(exchange, page.get(), session.csrf(), session.token());
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error serving page " + exchange.getRequestURI().getPath(), e);
            exchange.sendResponseHeaders(500, -1);
        }
    }
}
