package org.daemoxcp.web.handlers.files;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.handlers.vhost.SiteApi;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.HostCheck;
import org.daemoxcp.web.webserver.Responses;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The file manager: a site's public_html, touched by the site's own user (SiteFiles, SiteFilesWorker), never by root.
 * <pre>
 *   GET  ?site=&amp;path=&amp;action=list            a folder's items
 *   GET  ?site=&amp;path=&amp;action=read            a text file's content (at most 2 MB)
 *   POST {action: "save", site, path, content}
 *   POST {action: "mkdir" | "newfile", site, path, name}
 *   POST {action: "rename", site, path, newName}
 *   POST {action: "delete", site, path}
 * </pre>
 * A POST carries the session's CSRF token in the X-CSRF-Token header.
 *
 * <p>Since SITES-OUT-OF-ROOT.md stage 6d the page runs in the work part, in the sites' APIs' shape (SiteApi): root runs
 * the worker as the site's user and writes the lines (SiteOps, "site_files_read" and "site_files_change"), each change
 * only for the request whose action root read, once. Until 06/12/2026 the page ran in root: the body read whole and only
 * then measured, the token taken from the body, an unknown action answered 200 with another page's text, an exception's
 * or the worker's own words on the page, the query decoded twice, answers without their charset and kept by the browser,
 * another method refused in English without the methods allowed, and no line for any change.
 */
public class FilesApi implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(FilesApi.class.getName());

    /**
     * The longest body: what root reads to find a request's action (Access.MAX_ACTION_BODY), a file of up to 8,000,000
     * bytes (SiteFilesWorker.MAX_WRITE) written in JSON. Beyond it 413, the body never read further.
     */
    static final int MAX_BODY = 8 * 1024 * 1024;

    /** The changes, each its own action: root runs only the one it read in the request (SiteOps). */
    public static final Set<String> CHANGES = Set.of("save", "mkdir", "newfile", "rename", "delete");

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        Responses.addSecurityHeaders(exchange);
        try {
            if (!HostCheck.check_host(exchange)) { exchange.close(); return; }
            String sessionId = SiteApi.session(exchange);
            if (sessionId == null) return;
            if (!SiteApi.only(exchange, "GET", "POST")) return;
            if ("GET".equals(exchange.getRequestMethod())) get(exchange);
            else post(exchange, sessionId);
        } catch (Exception e) {
            // The kind of error in the log, never its text on the page (rule r19).
            LOGGER.log(Level.WARNING, "Files API error", e);
            try { SiteApi.fail(exchange, 500, "server.common.internalError"); } catch (Exception ignored) { /* already answered */ }
        }
    }

    private void get(HttpExchange exchange) throws IOException {
        // The query as it came, each value decoded once (until 06/12/2026 the decoded query was decoded again: "%2541"
        // became "A").
        String query = exchange.getRequestURI().getRawQuery();
        String action = SiteApi.param(query, "action");
        String op = action == null || action.equals("list") ? "list" : action.equals("read") ? "read" : null;
        if (op == null) {
            SiteApi.fail(exchange, 400, "server.common.badRequest");
            return;
        }
        String site = SiteApi.named(exchange, SiteApi.param(query, "site"));
        if (site == null) return;
        String path = SiteApi.param(query, "path");
        JSONObject a = WorkOps.call("site_files_read", new JSONObject().put("domain", site).put("op", op).put("path", path == null ? "" : path));
        if (!SiteApi.exists(exchange, a)) return;
        JSONObject r = a.getJSONObject("result");
        SiteApi.send(exchange, 200, r.optBoolean("success") ? r : refusal(r, "server.w.Files_API.1"));
    }

    private void post(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.csrf(exchange, sessionId)) return;
        JSONObject req;
        try {
            req = ExchangeHelpers.jsonBody(exchange, MAX_BODY);
        } catch (org.json.JSONException e) {
            SiteApi.fail(exchange, 400, "server.common.badRequest");
            return;
        }
        if (req == null) {
            SiteApi.fail(exchange, 413, "server.common.tooLarge");
            return;
        }
        String action = req.optString("action", "");
        if (!CHANGES.contains(action)) {
            // Until 06/12/2026: 200, with the Cloudflare page's text for an unknown action.
            SiteApi.fail(exchange, 400, "server.common.badRequest");
            return;
        }
        String site = SiteApi.named(exchange, req.optString("site", ""));
        if (site == null) return;
        // The values as they came, never trimmed (rule r4): the worker refuses what is not a name or a path of the site.
        JSONObject args = new JSONObject().put("domain", site).put("path", req.optString("path", ""));
        switch (action) {
            case "save" -> args.put("content", Base64.getEncoder().encodeToString(req.optString("content", "").getBytes(StandardCharsets.UTF_8)));
            case "mkdir", "newfile" -> args.put("name", req.optString("name", ""));
            case "rename" -> args.put("name", req.optString("newName", ""));
            default -> { /* delete: the path alone */ }
        }
        JSONObject a = WorkOps.call("site_files_change", args);
        if (!SiteApi.exists(exchange, a)) return;
        JSONObject r = a.getJSONObject("result");
        if (!r.optBoolean("success")) {
            SiteApi.send(exchange, 200, refusal(r, "server.w.Files_API.8"));
            return;
        }
        String message = switch (action) {
            case "save" -> r.has("copy") ? I18n.tr("server.w.fm.savedWithBackup", java.util.Map.of("path", r.getString("copy")))
                    : r.optBoolean("copyFailed") ? I18n.tr("server.w.fm.savedNoCopy") : I18n.tr("server.w.Files_API.9");
            case "mkdir" -> I18n.tr("server.w.fm.dirCreated");
            case "newfile" -> I18n.tr("server.w.fm.fileCreated");
            case "rename" -> I18n.tr("server.w.fm.renamed");
            default -> I18n.tr("server.w.fm.deleted");
        };
        SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("message", message));
    }

    /**
     * The worker's refusal for the page: the sentence for its code ({@code noSite} for a site that is not valid or has no
     * public_html), never the worker's own words, which may hold a path or an exception's text (rule r19): the log has
     * them.
     */
    static JSONObject refusal(JSONObject r, String noSite) {
        String code = r.optString("code", "failed");
        String key = switch (code) {
            case "site" -> noSite;
            case "outside" -> "server.w.Files_API.2";
            case "notFile" -> "server.w.Files_API.3";
            case "tooBig" -> "server.w.Files_API.4";
            case "binary" -> "server.w.Files_API.5";
            case "notDir" -> "server.w.Files_API.6";
            case "tooLarge" -> "server.common.tooLarge";
            case "badName" -> "server.w.Files_API.10";
            case "notFolder" -> "server.w.Files_API.11";
            case "exists" -> "server.w.Files_API.12";
            case "nameTaken" -> "server.w.Files_API.13";
            case "noItem" -> "server.w.fm.noItem";
            case "isRoot" -> "server.w.fm.noRoot";
            case "link" -> "server.w.fm.link";
            case "denied" -> "server.w.fm.denied";
            case "changed" -> "server.w.fm.changed";
            case "tooDeep" -> "server.w.fm.tooDeep";
            case "timeout" -> "server.w.fm.timeout";
            default -> "server.w.fm.failed";
        };
        return new JSONObject().put("success", false).put("error", I18n.tr(key));
    }
}
