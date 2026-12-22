package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;

/**
 * What the sites' APIs share (SITES-OUT-OF-ROOT.md stage 6a), in one place so that none of them goes its own way again:
 * until 05/12/2026 each had its own copy, and the copies differed (an answer without its charset, a token compared with
 * equals, a body read whole whatever its size, another method left without an answer, an exception's text on the page).
 * What every page shares is ExchangeHelpers' (PAGES-SHAPE.md): these delegate to it; the sites' own are below.
 *
 * <p>The answers are JSON with their charset and never cached; a refusal is {@code {"success": false, "error": text}},
 * the field the sites' pages read.
 */
public final class SiteApi {

    private SiteApi() {}

    /** An answer, never cached (ExchangeHelpers.json, the pages' one way). */
    public static void send(HttpExchange ex, int status, JSONObject body) throws IOException {
        ExchangeHelpers.json(ex, status, body);
    }

    /** A refusal with the text of a language key. */
    public static void fail(HttpExchange ex, int status, String key) throws IOException {
        ExchangeHelpers.fail(ex, status, key);
    }

    /** A refusal with a text already made. */
    public static void failText(HttpExchange ex, int status, String text) throws IOException {
        ExchangeHelpers.failText(ex, status, text);
    }

    /** This request's session, or null after answering 401. The session's time is moved on. */
    public static String session(HttpExchange ex) throws IOException {
        return ExchangeHelpers.session(ex);
    }

    /** Whether the method is one of these; otherwise 405 with the methods allowed, answered. */
    public static boolean only(HttpExchange ex, String... methods) throws IOException {
        return ExchangeHelpers.only(ex, methods);
    }

    /** Whether the X-CSRF-Token header is the session's, compared in constant time; otherwise 403, answered. */
    public static boolean csrf(HttpExchange ex, String sessionId) throws IOException {
        return ExchangeHelpers.csrf(ex, sessionId);
    }

    /**
     * The JSON object of the body, read up to SiteAudit.MAX_BODY; beyond it null, 413 answered. A body that is not a
     * JSON object throws JSONException, which each API answers with 400.
     */
    public static JSONObject body(HttpExchange ex) throws IOException {
        JSONObject request = ExchangeHelpers.jsonBody(ex, SiteAudit.MAX_BODY);
        if (request == null) fail(ex, 413, "server.common.tooLarge");
        return request;
    }

    /** A request with no body at all: anything sent is refused (400, answered), never read whole. */
    public static boolean noBody(HttpExchange ex) throws IOException {
        if (ex.getRequestBody().readNBytes(1).length == 0) return true;
        fail(ex, 400, "server.common.badRequest");
        return false;
    }

    /**
     * The name a request gives, when it gives one; otherwise null, 400 answered. Whether a site has it is root's answer
     * ({@link #exists}): the pages that run in the work part ask root (SITES-OUT-OF-ROOT.md stage 6c).
     */
    public static String named(HttpExchange ex, String domain) throws IOException {
        if (domain != null && !domain.isEmpty()) return domain;
        fail(ex, 400, "server.vhost.domainRequired");
        return null;
    }

    /** Whether root's answer is about a site the panel has ({@code "exists": true}); otherwise false, 404 answered. */
    public static boolean exists(HttpExchange ex, JSONObject rootAnswer) throws IOException {
        if (rootAnswer.optBoolean("exists")) return true;
        fail(ex, 404, "server.vhost.notFound");
        return false;
    }

    /**
     * The raw query's first {@code name}, decoded once, never trimmed (rule r4: " site" is refused by what reads it,
     * never taken as "site"); null when it is not there or not a valid escape (ExchangeHelpers.param).
     */
    public static String param(String rawQuery, String name) {
        return ExchangeHelpers.param(rawQuery, name);
    }

    /**
     * Root's answer to the page ({@code {"status", "body"}}, SiteOps.reply) in the pages' shape: see the other relay.
     */
    public static void relay(HttpExchange ex, JSONObject rootReply) throws IOException {
        relay(ex, rootReply.getInt("status"), rootReply.getJSONObject("body"), 500);
    }

    /**
     * What root did, in the pages' shape (PAGES-SHAPE.md): a success (a 2xx whose {@code success} is not false) as root
     * made it; anything else a refusal {@code {"success": false, "error": text}} with root's status, or {@code refused}
     * when root said it with a 2xx (its results carry no status of their own: a busy turn 409, a choice refused 400, a
     * failure 500). The text is root's {@code error} (every refusal of root's has one since 06/12/2026; until then some
     * said it as {@code message}, read here too until that day), else the panel's "internal error"; root's other fields stay (a
     * deletion's records, the sites isolated and not). No answer of root's carries a CSRF token
     * (until 06/12/2026 the pages' did, and this removed it): the session's stays the same, the page keeps the one it has.
     */
    public static void relay(HttpExchange ex, int status, JSONObject body, int refused) throws IOException {
        JSONObject out = new JSONObject(body.toString());
        boolean ok = status >= 200 && status < 300 && !Boolean.FALSE.equals(body.opt("success"));
        if (ok) {
            if (!out.has("success")) out.put("success", true);
            send(ex, status, out);
            return;
        }
        String text = body.opt("error") instanceof String e && !e.isEmpty() ? e : org.daemoxcp.web.i18n.I18n.tr("server.common.internalError");
        out.put("success", false).put("error", text);
        send(ex, status >= 200 && status < 300 ? refused : status, out);
    }

    /** Why root did not do it, for the page: the reason without the paths in it (rule r19), the log has it whole. */
    public static String withoutPaths(String why) {
        return org.daemoxcp.web.webserver.SSLWebServer.withoutPaths(why);
    }

    /** The site named by {@code domain}, if the panel has it; otherwise null, 400 or 404 answered. */
    public static String site(HttpExchange ex, String domain) throws IOException {
        if (domain == null || domain.isEmpty()) {
            fail(ex, 400, "server.vhost.domainRequired");
            return null;
        }
        if (!org.daemoxcp.web.system.VirtualHost.exists(domain)) {
            fail(ex, 404, "server.vhost.notFound");
            return null;
        }
        return domain;
    }
}
