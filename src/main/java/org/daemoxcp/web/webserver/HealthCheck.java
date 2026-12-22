package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Simple health check endpoint - no authentication required.
 * Use this to test if SSL is working: curl -k https://your-host:2096/health
 */
public class HealthCheck implements HttpHandler {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(HealthCheck.class.getName());
    @Override
    public void handle(HttpExchange exchange) throws IOException {
        LOGGER.fine("Health check request from: " + exchange.getRemoteAddress());

        String response = "{\"status\":\"ok\",\"timestamp\":" + System.currentTimeMillis() + "}";
        byte[] responseBytes = response.getBytes(StandardCharsets.UTF_8);

        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(200, responseBytes.length);

        try (OutputStream os = exchange.getResponseBody()) {
            os.write(responseBytes);
        }
    }
}
