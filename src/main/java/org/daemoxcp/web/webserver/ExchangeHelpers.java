package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;
import org.daemoxcp.web.Main;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;

/**
 * What the pages' APIs share, in one place so that none of them goes its own way (PAGES-SHAPE.md): the answers JSON with
 * their charset and never cached (rule r15), a refusal {@code {"success": false, "error": text}}, another method 405 with
 * the methods allowed, the CSRF token in the X-CSRF-Token header compared in constant time (r14), a body read up to its
 * bound and never further, an exception said by its kind and never by its text (r19: the log has it).
 */
public class ExchangeHelpers {

    /** A page's work, given the request's session. */
    public interface Page {
        void run(String sessionId) throws Exception;
    }

    /**
     * A page's frame: the security headers, the Host (another one: 421, HostCheck.refuse), the session (401), the method (405
     * with Allow), then the page; an exception the page did not answer is 500 "Internal error", its text in the log only.
     */
    public static void serve(HttpExchange ex, java.util.logging.Logger log, Page page, String... methods) throws IOException {
        Responses.addSecurityHeaders(ex);
        try {
            if (!HostCheck.check_host(ex)) { HostCheck.refuse(ex); return; }
            String sessionId = session(ex);
            if (sessionId == null || !only(ex, methods)) return;
            page.run(sessionId);
        } catch (Exception e) {
            log.log(java.util.logging.Level.WARNING, ex.getRequestURI().getPath() + ": not answered", e);
            if (ex.getResponseCode() < 0) {
                try { fail(ex, 500, "server.common.internalError"); } catch (Exception ignored) { /* the client went away */ }
            }
        }
    }

    /** A refusal with the text of a language key. */
    public static void fail(HttpExchange ex, int status, String key) throws IOException {
        failText(ex, status, org.daemoxcp.web.i18n.I18n.tr(key));
    }

    /** A refusal with a text already made. */
    public static void failText(HttpExchange ex, int status, String text) throws IOException {
        json(ex, status, new JSONObject().put("success", false).put("error", text));
    }

    /**
     * This request's session, or null after answering 401. Its last activity is moved to now, unless the request is a
     * page's own refresh (WebSessions.BACKGROUND_HEADER).
     */
    public static String session(HttpExchange ex) throws IOException {
        String sessionId;
        try {
            sessionId = validSession(ex);
        } catch (SQLException e) {
            throw new IOException("the sessions could not be read", e);
        }
        if (sessionId == null) {
            fail(ex, 401, "server.common.unauthorized");
            return null;
        }
        if (WebSessions.activity(ex)) Main.sessionsManager.recordActivity(sessionId);
        return sessionId;
    }

    /** Whether the method is one of these; otherwise 405 with the methods allowed (RFC 9110), answered. */
    public static boolean only(HttpExchange ex, String... methods) throws IOException {
        for (String m : methods) if (m.equals(ex.getRequestMethod())) return true;
        ex.getResponseHeaders().set("Allow", String.join(", ", methods));
        fail(ex, 405, "server.common.methodNotAllowed");
        return false;
    }

    /** Whether the X-CSRF-Token header is the session's, compared in constant time; otherwise 403, answered. */
    public static boolean csrf(HttpExchange ex, String sessionId) throws IOException {
        if (Main.sessionsManager.validateCsrfToken(sessionId, ex.getRequestHeaders().getFirst("X-CSRF-Token"))) return true;
        fail(ex, 403, "server.common.invalidToken");
        return false;
    }

    /**
     * The JSON object of the body, read up to {@code maxBytes} and never further: beyond it null, 413 answered; a body
     * that is not a JSON object, null, 400 answered.
     */
    public static JSONObject request(HttpExchange ex, int maxBytes) throws IOException {
        JSONObject body;
        try {
            body = jsonBody(ex, maxBytes);
        } catch (org.json.JSONException e) {
            fail(ex, 400, "server.common.badRequest");
            return null;
        }
        if (body == null) fail(ex, 413, "server.common.tooLarge");
        return body;
    }

    /**
     * One line of the audit log for this request: the session's administrator and the request's address. In the work
     * part the line goes to root (WorkOps "audit"), which writes it with the request's own administrator and address,
     * whatever this process says, and only a line of the request's route (WorkOps.AUDIT_LINES).
     */
    public static void audit(HttpExchange ex, String sessionId, String action, String detail) {
        org.daemoxcp.web.security.AuthStore.audit(org.daemoxcp.web.Main.sessionsManager.getUsername(sessionId), action, detail,
                RequestOrigin.getRealIpAddress(ex));
    }

    /** What failed said by its kind, for a page: never the exception's text, which may hold a path (rule r19). */
    public static String failure(Exception e) {
        return org.daemoxcp.web.i18n.I18n.tr("server.common.failedKind", java.util.Map.of("kind", e.getClass().getSimpleName()));
    }

    /** The session of this request, if it is valid; otherwise null. */
    public static String validSession(HttpExchange ex) throws SQLException {
        String id = SessionCookie.token(ex);
        return Main.sessionsManager.checkExistingSession(id, RequestOrigin.getUserAgent(ex), RequestOrigin.getRealIpAddress(ex)) ? id : null;
    }

    /** A JSON response, never cached. */
    public static void json(HttpExchange ex, int status, JSONObject body) throws IOException {
        jsonText(ex, status, body.toString());
    }

    /** A list as the answer (a page that reads an array), with the same headers. */
    public static void json(HttpExchange ex, int status, org.json.JSONArray body) throws IOException {
        jsonText(ex, status, body.toString());
    }

    private static void jsonText(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    public static void sendError(HttpExchange ex, int status, String message) throws IOException {
        json(ex, status, new JSONObject().put("success", false).put("message", message));
    }

    /** The JSON body of a POST, with a cap: beyond it, null. */
    public static JSONObject jsonBody(HttpExchange ex, int maxBytes) throws IOException {
        byte[] b = ex.getRequestBody().readNBytes(maxBytes + 1);
        if (b.length > maxBytes) return null;
        return new JSONObject(new String(b, StandardCharsets.UTF_8));
    }

    /**
     * The raw query's first {@code key}, decoded once, never trimmed; null when it is not there or not a valid escape
     * (until 06/12/2026 a bad escape threw, and the page answered 500).
     */
    public static String param(String query, String key) {
        if (query == null) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                try {
                    return java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException e) {
                    return null;
                }
            }
        }
        return null;
    }
}
