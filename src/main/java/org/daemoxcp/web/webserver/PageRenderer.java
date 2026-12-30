package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.content.Layout;
import org.daemoxcp.web.i18n.I18n;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.daemoxcp.web.handlers.account.Login;

/**
 * The step shared by all HTML pages, on every request: the CSRF token, the frame (the menu with
 * only the installed services) and the texts in the language of whoever is asking.
 *
 * Before, every page replaced the token by itself, and every page carried its own copy of the
 * script that requested /stats (which, among other things, opens a connection to MySQL) only to
 * show the menu entries. Now the menu arrives already right, without a second request and
 * without entries that show up later.
 */
public final class PageRenderer {

    private static final Logger LOGGER = Logger.getLogger(PageRenderer.class.getName());

    private PageRenderer() {}

    /** The page ready for this request. sessionId is null before login. */
    public static String render(HttpExchange exchange, String html, String csrfToken, String sessionId) {
        SessionView.Info session = sessionId == null ? null : SessionView.of(exchange);
        String saved = session == null ? null : session.language();
        String lang = I18n.languageOf(exchange, saved);
        // The choice saved in the account also applies to the scripts' calls, which read the
        // cookie: if the cookie says otherwise (a new browser), it is brought into line.
        if (saved != null && !saved.equals(I18n.fromCookie(exchange.getRequestHeaders().get("Cookie")))) {
            exchange.getResponseHeaders().add("Set-Cookie", I18n.cookieHeader(saved));
        }
        exchange.getResponseHeaders().set("Content-Language", lang);
        String page = html.replace("{{CSRF_TOKEN}}", I18n.escapeHtml(csrfToken == null ? "" : csrfToken));
        page = page.replace("{{SERVER_LINE}}", I18n.escapeHtml(serverLine()));
        page = Layout.expand(page, lang, installedServices(), viewer(session));
        return I18n.render(page, lang);
    }

    /** The Home's second line: the panel's host name, when it has one, the system it runs on, the panel's version. No command is run. */
    static String serverLine() {
        String host = WebConfig.panelHost();
        String system = (System.getProperty("os.name", "") + " " + System.getProperty("os.version", "")).trim()
                + " \u00b7 " + org.daemoxcp.web.system.PanelInfo.named();
        return host == null || host.isBlank() ? system : host.trim() + " \u00b7 " + system;
    }

    /**
     * Who is looking: name, role and permissions of the session's administrator (SessionView: in the web part, as the
     * root part says). Without a session no permissions: the menu stays empty.
     */
    static Layout.Viewer viewer(SessionView.Info session) {
        return session == null ? Layout.Viewer.NOBODY : new Layout.Viewer(session.admin(), session.role(), session.permissions());
    }

    /** The language of an API request, for the messages the server writes: the same as the pages. */
    public static String languageOf(HttpExchange exchange) {
        SessionView.Info session = SessionView.of(exchange);
        return I18n.languageOf(exchange, session == null ? null : session.language());
    }

    /** The name of the session's administrator (old sessions do not have it: the one from the configuration). */
    static String adminUsername(String sessionId) {
        if (sessionId == null || Main.sessionsManager == null) return null;
        try {
            String username = Main.sessionsManager.getUsername(sessionId);
            if (username != null) return username;
            String legacy = WebConfig.legacyUsername();
            return legacy.isEmpty() ? null : legacy;
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "admin username", e);
        }
        return null;
    }

    /** The installed services, for the menu: from the configuration (WebConfig), in the web part from the root part. */
    static Set<String> installedServices() {
        return WebConfig.installedServices();
    }

    /** A valid session for this request, its token, or null (SessionView). */
    static String validSession(HttpExchange exchange) {
        SessionView.Info session = SessionView.of(exchange);
        return session == null ? null : session.token();
    }

    // ---------- /i18n/(language).js ----------

    /**
     * The scripts' dictionary: public (it holds only the interface texts, and the login page needs
     * it too) and cacheable: the address changes with the texts (?v=fingerprint).
     */
    public static final class Dictionary implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                Responses.addSecurityHeaders(exchange);
                String path = exchange.getRequestURI().getPath();
                String lang = path.startsWith("/i18n/") && path.endsWith(".js") ? path.substring(6, path.length() - 3) : "";
                if (!ExchangeHelpers.only(exchange, "GET")) return;
                if (!I18n.LANGUAGES.contains(lang)) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                byte[] body = I18n.script(lang).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/javascript; charset=UTF-8");
                exchange.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            }
        }
    }

    // ---------- POST /api/language ----------

    /**
     * Changes the language: for those logged in it is saved in the account (it follows them on every
     * browser) and in the cookie; on the login page only in the cookie. Always with the CSRF token in the X-CSRF-Token
     * header, looked at before the body: the session's one, or before login the one of the login page.
     *
     * <p>In the pages' shape since PAGES-SHAPE.md section 15 (06/12/2026): until then another method, a body that was
     * not JSON, a language not known and a wrong token were refused in English, the token came in the body, the body
     * was read before it (cut at 4 KB, so a longer one was a 400 for not being JSON), the answer could be kept by a
     * cache, and an exception left the request without an answer.
     */
    public static final class LanguageApi implements HttpHandler {
        /** The page sends a language's code: anything longer than this is not a language change. Beyond it 413. */
        static final int MAX_BODY = 1000;

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            Responses.addSecurityHeaders(exchange);
            try {
                if (!HostCheck.check_host(exchange)) { HostCheck.refuse(exchange); return; }
                if (!ExchangeHelpers.only(exchange, "POST")) return;
                String token = exchange.getRequestHeaders().getFirst("X-CSRF-Token");
                String sessionId = validSession(exchange);
                boolean tokenGood = sessionId != null ? Main.sessionsManager.validateCsrfToken(sessionId, token)
                        : Login.validatePreLoginCsrfToken(token);
                if (!tokenGood) {
                    ExchangeHelpers.fail(exchange, 403, "server.common.invalidToken");
                    return;
                }
                JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
                if (request == null) return;
                String lang = request.opt("language") instanceof String l ? l : "";
                if (!I18n.LANGUAGES.contains(lang)) {
                    ExchangeHelpers.fail(exchange, 400, "server.language.unknown");
                    return;
                }
                if (sessionId != null) {
                    if (WebSessions.activity(exchange)) Main.sessionsManager.recordActivity(sessionId);
                    String username = adminUsername(sessionId);
                    if (username != null) org.daemoxcp.web.security.AuthStore.setAdminLanguage(username, lang);
                }
                exchange.getResponseHeaders().add("Set-Cookie", I18n.cookieHeader(lang));
                ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("language", lang));
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "/api/language: not answered", e);
                if (exchange.getResponseCode() < 0) {
                    try { ExchangeHelpers.fail(exchange, 500, "server.common.internalError"); } catch (Exception ignored) { /* gone */ }
                }
            }
        }
    }
}
