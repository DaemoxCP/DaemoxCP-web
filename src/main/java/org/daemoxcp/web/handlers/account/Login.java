package org.daemoxcp.web.handlers.account;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.content.PanelContent;
import org.daemoxcp.web.webserver.PageRenderer;
import org.daemoxcp.web.webserver.HostCheck;
import org.daemoxcp.web.webserver.Responses;
import org.daemoxcp.web.webserver.SecurityUtils;
import org.daemoxcp.web.webserver.SessionView;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.logging.Level;
import java.util.logging.Logger;

public class Login implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(Login.class.getName());
    private static final String DASHBOARD_PATH = "/home"; // Replace with your dashboard path
    /**
     * The sign-in page's one-time tokens, oldest first, at most MAX_PRE_LOGIN_TOKENS. Anyone can ask for one (every
     * load of the sign-in page): until 01/12/2026 they went in a map with no limit, scanned whole at every new token,
     * so a flood of page loads grew the memory and the time of each load without end (security review, F41). Now the
     * expired ones and, when full, the oldest leave from the head: a new token costs the same however many there are.
     */
    private static final java.util.LinkedHashMap<String, Long> preLoginCsrfTokens = new java.util.LinkedHashMap<>();
    public static final int MAX_PRE_LOGIN_TOKENS = 10_000;
    /** The sign-in tokens' clock (the tests move it). */
    public static volatile java.util.function.LongSupplier tokenClock = System::currentTimeMillis;
    private static final long CSRF_TOKEN_EXPIRY_MS = 300000; // 5 minutes

    /**
     * Where the sign-in page's token comes from: here, or in the web part the root part (stage 6), which checks it
     * when the sign-in arrives. Without an answer the page goes out without one, and the sign-in says to reload.
     */
    public static volatile java.util.function.Supplier<String> tokenSource = Login::generatePreLoginCsrfToken;

    /**
     * Generates and stores a pre-login CSRF token.
     */
    public static String generatePreLoginCsrfToken() {
        long now = tokenClock.getAsLong();
        String token = SecurityUtils.generateCsrfToken();
        synchronized (preLoginCsrfTokens) {
            var oldest = preLoginCsrfTokens.entrySet().iterator();
            while (oldest.hasNext()) {
                long made = oldest.next().getValue();
                if (now - made <= CSRF_TOKEN_EXPIRY_MS && preLoginCsrfTokens.size() < MAX_PRE_LOGIN_TOKENS) break;
                oldest.remove();
            }
            preLoginCsrfTokens.put(token, now);
        }
        return token;
    }

    /** How many sign-in tokens are kept (the tests). */
    public static int preLoginTokens() {
        synchronized (preLoginCsrfTokens) { return preLoginCsrfTokens.size(); }
    }

    /**
     * Validates and consumes a pre-login CSRF token.
     */
    public static boolean validatePreLoginCsrfToken(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        Long timestamp;
        synchronized (preLoginCsrfTokens) { timestamp = preLoginCsrfTokens.remove(token); }
        if (timestamp == null) {
            return false;
        }
        // Check if token is not expired
        return tokenClock.getAsLong() - timestamp < CSRF_TOKEN_EXPIRY_MS;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        // Add security headers
        Responses.addSecurityHeaders(exchange);

        try {
            if (!HostCheck.check_host(exchange)) {
                HostCheck.refuse(exchange);
                return;
            }
            // A valid session goes to the panel (SessionView: in the web part, as the root part says).
            if (SessionView.of(exchange) != null) {
                redirectToDashboard(exchange);
                return;
            }

            // No valid session: the sign-in page, with its token. It lives as files of its own (Pages, CLASS-SPLIT.md
            // stage 2): drawn here, not read from admin_pages/, and served with the strict policy.
            String csrfToken = tokenSource.get();
            String htmlContent = PageRenderer.render(exchange, PanelContent.getIndexHtml(), csrfToken, null);

            byte[] responseBytes = htmlContent.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, responseBytes.length);

            try (OutputStream os = exchange.getResponseBody()) {
                os.write(responseBytes);
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.SEVERE, "Error drawing the sign-in page", e);
            sendErrorResponse(exchange, 500, "Error drawing the sign-in page");
        }
    }

    private void redirectToDashboard(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Location", DASHBOARD_PATH);
        exchange.sendResponseHeaders(302, -1);
        exchange.getResponseBody().close();
    }

    private void sendErrorResponse(HttpExchange exchange, int statusCode, String message) throws IOException {
        byte[] responseBytes = message.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(statusCode, responseBytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(responseBytes);
        }
    }
}
