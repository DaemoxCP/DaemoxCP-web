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
 *   GET  ?site=&amp;path=&amp;action=stat            one item: its permissions, its owner
 *   GET  ?site=&amp;path=&amp;action=find&amp;name=       the items under a folder with this in their name
 *   GET  ?site=&amp;path=&amp;action=versions        the previous versions kept of a file
 *   GET  ?site=&amp;path=&amp;action=read_version&amp;time=   the text of one of them
 *   GET  ?site=&amp;path=&amp;action=download        a file, whatever is in it
 *   GET  ?site=&amp;action=job&amp;job=              how a long change goes (FileJobs): {running} or its answer
 *   POST {action: "save", site, path, content, seen, charset}
 *   POST {action: "mkdir" | "newfile", site, path, name}
 *   POST {action: "rename", site, path, newName}
 *   POST {action: "delete", site, path}
 *   POST {action: "chmod", site, path, mode, inside, files, folders}
 *   POST {action: "move", site, path, to}
 *   POST {action: "copy" | "extract", site, path, to, name}
 *   POST {action: "upload", site, path, name, id, offset, total, replace, content}   a piece, in base64
 *   POST {action: "upload_stop", site, id}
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
    public static final Set<String> CHANGES = Set.of("save", "mkdir", "newfile", "rename", "delete", "chmod", "move", "copy", "extract",
            "upload", "upload_stop");

    /** What a GET may ask, besides a download: each is the worker's operation of the same name. */
    private static final Set<String> READS = Set.of("list", "read", "stat", "find", "versions", "read_version", "job");

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        Responses.addSecurityHeaders(exchange);
        try {
            if (!HostCheck.check_host(exchange)) { HostCheck.refuse(exchange); return; }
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
        String op = action == null ? "list" : action;
        boolean download = op.equals("download");
        if (!download && !READS.contains(op)) {
            SiteApi.fail(exchange, 400, "server.common.badRequest");
            return;
        }
        String site = SiteApi.named(exchange, SiteApi.param(query, "site"));
        if (site == null) return;
        String path = SiteApi.param(query, "path");
        JSONObject args = new JSONObject().put("domain", site).put("op", op).put("path", path == null ? "" : path);
        if (download) {
            download(exchange, args);
            return;
        }
        if (op.equals("find")) {
            String name = SiteApi.param(query, "name");
            args.put("name", name == null ? "" : name);
        }
        if (op.equals("job")) args.put("job", String.valueOf(SiteApi.param(query, "job")));
        if (op.equals("read_version")) {
            String time = SiteApi.param(query, "time");
            if (time == null || !time.matches("[0-9]{10,16}")) {
                SiteApi.fail(exchange, 400, "server.common.badRequest");
                return;
            }
            args.put("time", Long.parseLong(time));
        }
        JSONObject a = WorkOps.call("site_files_read", args);
        if (!SiteApi.exists(exchange, a)) return;
        JSONObject r = a.getJSONObject("result");
        if (op.equals("job")) {
            SiteApi.send(exchange, 200, changed(r.optString("kind"), r));
            return;
        }
        SiteApi.send(exchange, 200, r.optBoolean("success") ? r : refusal(r, "server.w.Files_API.1"));
    }

    /**
     * A file taken away, a piece at a time, each read by the site's user: always as a file to save, never as a page of
     * the panel's address, whatever is in it. Its size and its version come with the first piece; a file changed
     * meanwhile ends the answer short of the size it said, and the browser says the download failed.
     */
    private void download(HttpExchange exchange, JSONObject args) throws IOException {
        args.put("op", "chunk");
        JSONObject a = WorkOps.call("site_files_read", args);
        if (!SiteApi.exists(exchange, a)) return;
        JSONObject r = a.getJSONObject("result");
        if (!r.optBoolean("success")) {
            SiteApi.send(exchange, 404, refusal(r, "server.w.Files_API.1"));
            return;
        }
        long size = r.getLong("size");
        String seen = r.getString("version");
        exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
        exchange.getResponseHeaders().set("Content-Disposition", disposition(r.getString("name")));
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, size == 0 ? -1 : size);
        try (java.io.OutputStream out = exchange.getResponseBody()) {
            for (long sent = 0; sent < size; ) {
                byte[] piece = Base64.getDecoder().decode(r.getString("data"));
                if (piece.length == 0) throw new IOException("the file ended before its size");
                out.write(piece);
                sent += piece.length;
                if (sent >= size) break;
                r = WorkOps.call("site_files_read", args.put("offset", sent).put("seen", seen)).getJSONObject("result");
                if (!r.optBoolean("success")) throw new IOException("the file could not be read to its end: " + r.optString("code", "failed"));
            }
        }
    }

    /**
     * The header that names a downloaded file: the name with "_" for what a header cannot hold, and the name itself as
     * RFC 6266 writes it (UTF-8, percent-encoded), which every browser prefers. A name that is not UTF-8 on the disk is
     * read as Latin-1, what an old site wrote it in.
     */
    public static String disposition(String odd) {
        String name = org.daemoxcp.web.system.SiteFilesWorker.readable(odd);
        StringBuilder encoded = new StringBuilder();
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '.' || c == '-' || c == '_') encoded.append((char) c);
            else encoded.append(String.format("%%%02X", c));
        }
        return "attachment; filename=\"" + name.replaceAll("[^A-Za-z0-9._ -]", "_") + "\"; filename*=UTF-8''" + encoded;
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
            case "save" -> args.put("content", Base64.getEncoder().encodeToString(req.optString("content", "").getBytes(StandardCharsets.UTF_8)))
                    .put("seen", req.optString("seen", "")).put("charset", req.optString("charset", ""));
            case "chmod" -> args.put("mode", req.optString("mode", "")).put("inside", req.optBoolean("inside"))
                    .put("files", req.optString("files", "")).put("folders", req.optString("folders", ""));
            case "move" -> args.put("to", req.optString("to", ""));
            case "copy", "extract" -> args.put("to", req.optString("to", "")).put("name", req.optString("name", ""));
            case "upload" -> args.put("name", req.optString("name", "")).put("id", req.optString("id", "")).put("offset", req.optLong("offset", -1))
                    .put("total", req.optLong("total", -1)).put("replace", req.optBoolean("replace")).put("content", req.optString("content", ""));
            case "upload_stop" -> args.put("id", req.optString("id", ""));
            case "mkdir", "newfile" -> args.put("name", req.optString("name", ""));
            case "rename" -> args.put("name", req.optString("newName", ""));
            default -> { /* delete: the path alone */ }
        }
        JSONObject a = WorkOps.call("site_files_change", args);
        if (!SiteApi.exists(exchange, a)) return;
        SiteApi.send(exchange, 200, changed(action, a.getJSONObject("result")));
    }

    /** A change's outcome for the page: what it goes on with and a sentence, or that it is still going and its number. */
    private static JSONObject changed(String action, JSONObject r) {
        if (!r.optBoolean("success")) return refusal(r, "server.w.Files_API.8");
        if (r.has("running")) return new JSONObject().put("success", true).put("running", r.getString("running"));
        JSONObject out = new JSONObject().put("success", true);
        // What the page goes on with: the file as it is now, how far an upload is, how many items were done.
        for (String k : new String[] { "version", "received", "done", "changed", "left", "copied", "links", "files", "folders", "octal" })
            if (r.has(k)) out.put(k, r.get(k));
        String message = switch (action) {
            case "save" -> r.has("copy") ? I18n.tr("server.w.fm.savedWithBackup", java.util.Map.of("path", r.getString("copy")))
                    : r.optBoolean("copyFailed") ? I18n.tr("server.w.fm.savedNoCopy") : I18n.tr("server.w.Files_API.9");
            case "mkdir" -> I18n.tr("server.w.fm.dirCreated");
            case "newfile" -> I18n.tr("server.w.fm.fileCreated");
            case "rename" -> I18n.tr("server.w.fm.renamed");
            case "chmod" -> r.optInt("left") > 0 ? I18n.trn("server.w.fm.permsLeft", r.optInt("left"), java.util.Map.of())
                    : r.optInt("changed") == 1 ? I18n.tr("server.w.fm.permsOne") : I18n.trn("server.w.fm.perms", r.optInt("changed"), java.util.Map.of());
            case "move" -> I18n.tr("server.w.fm.moved");
            case "copy" -> r.optInt("links") > 0 ? I18n.trn("server.w.fm.copiedNoLinks", r.optInt("links"), java.util.Map.of()) : I18n.tr("server.w.fm.copied");
            case "extract" -> I18n.trn("server.w.fm.extracted", r.optLong("files"), java.util.Map.of());
            case "upload" -> r.has("copy") ? I18n.tr("server.w.fm.uploadedWithBackup") : r.optBoolean("copyFailed") ? I18n.tr("server.w.fm.savedNoCopy")
                    : I18n.tr("server.w.fm.uploaded");
            case "upload_stop" -> I18n.tr("server.w.fm.uploadStopped");
            case org.daemoxcp.web.system.FileJobs.BACKUP -> I18n.tr("server.w.fm.backupMade");
            default -> I18n.tr("server.w.fm.deleted");
        };
        return out.put("message", message);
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
            case "stale" -> "server.w.fm.stale";
            case "readOnly" -> "server.w.fm.readOnly";
            case "charset" -> "server.w.fm.charset";
            case "badMode" -> "server.w.fm.badMode";
            case "notMine" -> "server.w.fm.notMine";
            case "tooMany" -> "server.w.fm.tooMany";
            case "inItself" -> "server.w.fm.inItself";
            case "noSpace" -> "server.w.fm.noSpace";
            case "notZip" -> "server.w.fm.notZip";
            case "zipName" -> "server.w.fm.zipName";
            case "zipTaken" -> "server.w.fm.zipTaken";
            case "busy" -> "server.w.fm.busy";
            case "jobGone" -> "server.w.fm.jobGone";
            default -> "server.w.fm.failed";
        };
        // The code too, for what the page does next (a file changed meanwhile, a name already taken): a word of this list.
        return new JSONObject().put("success", false).put("error", I18n.tr(key)).put("code", key.endsWith(".failed") ? "failed" : code);
    }
}
