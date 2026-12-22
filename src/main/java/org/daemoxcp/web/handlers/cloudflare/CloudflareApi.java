package org.daemoxcp.web.handlers.cloudflare;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.cloudflare.CloudflareManager;
import org.daemoxcp.web.db.DatabaseManager.CloudflareAccount;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The Cloudflare accounts' page (/cloudflare_api, in the work part, which holds the tokens): GET lists them, the token
 * masked; a POST with "action" tests a token ("test", a reading), adds an account ("add"), changes one ("update") or
 * deletes one ("delete"). Their fields: "test" token; "add" label, email and token; "update" account_id, label,
 * email and token only when it changes; "delete" account_id.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md (06/12/2026): the Host, the session, 405 with Allow, the CSRF token from
 * the header, the body bounded, a refusal with its status in the panel's language. Every value is refused when it is
 * not one, never trimmed or cleaned (rule r4); a change writes its line, never the token. Until then the token came in
 * the body, every value was trimmed, another method was refused in English, a database error's text reached the page,
 * a token Cloudflare refused was said with status 200, and no change wrote a line.
 */
public class CloudflareApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(CloudflareApi.class.getName());

    /** A label, an e-mail address and a token, with the JSON around them: far below this. */
    static final int MAX_BODY = 4096;

    // As the page's fields have them (cloudflare.html's pattern attributes, CloudflareApiTest compares them); the
    // address is rule r4's profile email (InputProfiles), which the page's field takes from the same place.
    /** A name to tell the accounts apart: letters and digits at its edges, one space at most between words, 1-60. */
    static final Pattern LABEL = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._\\-]| (?=[A-Za-z0-9._\\-])){0,59}");
    /** A Cloudflare API token: its own characters (WorkCloudflare takes the same from the move). */
    static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_\\-]{20,200}");

    /** Cloudflare's API; another only for a test's own client, which answers as Cloudflare does. */
    static volatile CloudflareManager cloudflare = org.daemoxcp.web.webserver.SSLWebServer.CF;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("accounts", accounts()));
                return;
            }
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            switch (request.opt("action") instanceof String a ? a : "") {
                case "test" -> test(exchange, request);
                case "add" -> add(exchange, sessionId, request);
                case "update" -> update(exchange, sessionId, request);
                case "delete" -> delete(exchange, sessionId, request);
                default -> ExchangeHelpers.fail(exchange, 400, "server.cf.badAction");
            }
        }, "GET", "POST");
    }

    private static JSONArray accounts() {
        JSONArray accounts = new JSONArray();
        for (CloudflareAccount a : Main.dbManager.listCloudflareAccounts())
            accounts.put(new JSONObject()
                    .put("id", a.id)
                    .put("label", a.label == null ? "" : a.label)
                    .put("email", a.email == null ? "" : a.email)
                    .put("token_masked", CloudflareManager.maskToken(a.apiToken))
                    .put("verified_at", a.verifiedAt == null ? "" : a.verifiedAt)
                    .put("created_at", a.createdAt == null ? "" : a.createdAt));
        return accounts;
    }

    /** A token asked of Cloudflare: whether it is valid and active, in Cloudflare's words made printable. */
    private static void test(HttpExchange exchange, JSONObject request) throws IOException {
        String token = token(request);
        if (token == null) {
            ExchangeHelpers.fail(exchange, 400, "server.cf.badToken");
            return;
        }
        var check = cloudflare.verifyToken(token);
        ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("valid", check.valid)
                .put("message", plain(check.message)));
    }

    private static void add(HttpExchange exchange, String sessionId, JSONObject request) throws IOException {
        String label = label(request), email = email(request), token = token(request);
        if (refused(exchange, label, email) || refusedToken(exchange, token)) return;
        int id = Main.dbManager.addCloudflareAccount(label, email, token);
        if (id <= 0) {
            LOGGER.warning("A Cloudflare account not saved: " + Main.dbManager.lastCloudflareError);
            ExchangeHelpers.fail(exchange, 500, "server.cf.saveError");
            return;
        }
        ExchangeHelpers.audit(exchange, sessionId, "CLOUDFLARE_ACCOUNT_ADDED", "id=" + id + " label=" + label);
        ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.cf.added"))
                .put("account_id", id));
    }

    /** A token absent or empty keeps the account's own; another is checked as a new one's. */
    private static void update(HttpExchange exchange, String sessionId, JSONObject request) throws IOException {
        CloudflareAccount before = account(exchange, request);
        if (before == null) return;
        String label = label(request), email = email(request);
        if (refused(exchange, label, email)) return;
        Object t = request.opt("token");
        boolean newToken = t != null && !"".equals(t);
        String token = newToken ? token(request) : null;
        if (newToken && refusedToken(exchange, token)) return;
        if (!Main.dbManager.updateCloudflareAccount(before.id, label, email, token)) {
            ExchangeHelpers.fail(exchange, 500, "server.cf.saveError");
            return;
        }
        String was = before.label == null ? "" : before.label;
        ExchangeHelpers.audit(exchange, sessionId, "CLOUDFLARE_ACCOUNT_CHANGED", "id=" + before.id + " label=" + plain(was)
                + (was.equals(label) ? "" : " -> " + label) + (email.equals(before.email == null ? "" : before.email) ? "" : " email changed")
                + (newToken ? " token changed" : ""));
        ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.cf.changed")));
    }

    private static void delete(HttpExchange exchange, String sessionId, JSONObject request) throws IOException {
        CloudflareAccount before = account(exchange, request);
        if (before == null) return;
        if (!Main.dbManager.deleteCloudflareAccount(before.id)) {
            ExchangeHelpers.fail(exchange, 500, "server.cf.deleteError");
            return;
        }
        ExchangeHelpers.audit(exchange, sessionId, "CLOUDFLARE_ACCOUNT_DELETED", "id=" + before.id + " label="
                + plain(before.label == null ? "" : before.label));
        ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.cf.deleted")));
    }

    /** The account the request names (account_id, a number as the page sends it); null with 400 or 404 answered. */
    private static CloudflareAccount account(HttpExchange exchange, JSONObject request) throws IOException {
        if (!(request.opt("account_id") instanceof Integer id) || id < 1) {
            ExchangeHelpers.fail(exchange, 400, "server.cf.badId");
            return null;
        }
        CloudflareAccount a = Main.dbManager.getCloudflareAccount(id);
        if (a == null) ExchangeHelpers.fail(exchange, 404, "server.cf.notFound");
        return a;
    }

    /** True when the label or the e-mail address is not one, 400 answered. */
    private static boolean refused(HttpExchange exchange, String label, String email) throws IOException {
        if (label == null) ExchangeHelpers.fail(exchange, 400, "server.cf.badLabel");
        else if (email == null) ExchangeHelpers.fail(exchange, 400, "server.cf.badEmail");
        else return false;
        return true;
    }

    /** True when the token is not one (400) or Cloudflare does not take it (400, with its words). */
    private static boolean refusedToken(HttpExchange exchange, String token) throws IOException {
        if (token == null) {
            ExchangeHelpers.fail(exchange, 400, "server.cf.badToken");
            return true;
        }
        var check = cloudflare.verifyToken(token);
        if (check.valid) return false;
        ExchangeHelpers.failText(exchange, 400, I18n.tr("server.cf.tokenRefused", Map.of("message", plain(check.message))));
        return true;
    }

    static String label(JSONObject request) {
        return request.opt("label") instanceof String s && LABEL.matcher(s).matches() ? s : null;
    }

    /** The address, or "" when none is given; null when what is given is not one. */
    static String email(JSONObject request) {
        Object e = request.opt("email");
        if (e == null || "".equals(e)) return "";
        return e instanceof String s && org.daemoxcp.web.security.InputProfiles.EMAIL.fits(s) ? s : null;
    }

    static String token(JSONObject request) {
        return request.opt("token") instanceof String s && TOKEN.matcher(s).matches() ? s : null;
    }

    /** Text from elsewhere (Cloudflare's words, a label saved before these rules) as the page may show it. Pure. */
    static String plain(String s) {
        String t = s == null ? "" : s.replaceAll("[^\\x20-\\x7E]", "?");
        return t.length() > 200 ? t.substring(0, 200) + "..." : t;
    }
}
