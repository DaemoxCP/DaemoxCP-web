package org.daemoxcp.web.handlers.system;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.CronEdits;
import org.daemoxcp.web.system.CronManagement;
import org.daemoxcp.web.system.CronMoves;
import org.daemoxcp.web.system.CronRuns;
import org.daemoxcp.web.system.CronVersions;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.logging.Logger;

/**
 * The crontabs (CronManagement), in the root part. Reads are GET, changes are POST with the CSRF token in the header:
 *  GET  `?action=list | text&user= | explain&when= | versions&user= | version&user=&file=`
 *       `| history&user= | run_status&id=`
 *  POST `{action: save | toggle | delete | variables | text | restore | run | stop | move | move_all, ...}`
 * Every change carries the crontab version read by the page: if it has changed, 409.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md (06/12/2026): the Host, the session, 405 with Allow, the token from the
 * header, the body bounded, a refusal with its status in the panel's language. Every value must be of the type the page
 * sends (a string, a JSON integer, a boolean, an object, a list), never turned into one; every change done writes its
 * line in the audit log. Until then the token came in the body (and went back in every answer), "1" was taken for 1 and
 * "true" for true, and only a move wrote a line.
 */
public class CronApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(CronApi.class.getName());

    /** The text of a crontab goes up to 64 KB, and in JSON every newline doubles. */
    static final int MAX_BODY = 200_000;

    /** The line each change writes when it is done. */
    static final Map<String, String> LINES = Map.ofEntries(
            Map.entry("save", "CRON_JOB_SAVED"), Map.entry("toggle", "CRON_JOB_SWITCHED"), Map.entry("delete", "CRON_JOB_DELETED"),
            Map.entry("variables", "CRON_VARIABLES_SAVED"), Map.entry("text", "CRON_TEXT_SAVED"), Map.entry("restore", "CRON_VERSION_RESTORED"),
            Map.entry("run", "CRON_JOB_RUN"), Map.entry("stop", "CRON_RUN_STOPPED"));

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                read(exchange, sessionId);
                return;
            }
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            change(exchange, sessionId, request);
        }, "GET", "POST");
    }

    private static void read(HttpExchange exchange, String sessionId) throws IOException {
        String q = exchange.getRequestURI().getRawQuery();
        String action = ExchangeHelpers.param(q, "action");
        String user = ExchangeHelpers.param(q, "user");
        CronManagement.Reply r = switch (action == null ? "" : action) {
            case "list" -> CronManagement.listOf();
            case "text" -> CronManagement.text(user);
            case "explain" -> CronManagement.explain(ExchangeHelpers.param(q, "when"));
            case "versions" -> CronVersions.versions(user);
            case "version" -> CronVersions.version(user, ExchangeHelpers.param(q, "file"));
            case "history" -> org.daemoxcp.web.system.CronHistory.history(user);
            case "run_status" -> CronRuns.runStatus(sessionId, ExchangeHelpers.param(q, "id"));
            default -> null;
        };
        if (r == null) ExchangeHelpers.fail(exchange, 400, "server.common.unknownRequest");
        else ExchangeHelpers.json(exchange, r.status(), r.body());
    }

    private static void change(HttpExchange exchange, String sessionId, JSONObject request) throws IOException {
        String action = request.opt("action") instanceof String a ? a : "";
        if (!LINES.containsKey(action) && !"move".equals(action) && !"move_all".equals(action)) {
            ExchangeHelpers.fail(exchange, 400, "server.common.unknownRequest");
            return;
        }
        // Every value as the page sends it: absent where the action has none, otherwise of its own type.
        String user = text(request, "user"), version = text(request, "version"), file = text(request, "file"), id = text(request, "id");
        Object index = request.opt("index");
        String bad = !"move_all".equals(action) && !"stop".equals(action) && user == null ? "user"
                : request.has("version") && version == null ? "version"
                : request.has("file") && file == null ? "file"
                : request.has("id") && id == null ? "id"
                : index != null && !(index instanceof Integer) ? "index"
                : request.has("job") && request.optJSONObject("job") == null ? "job"
                : request.has("variables") && request.optJSONArray("variables") == null ? "variables"
                : request.has("text") && !(request.opt("text") instanceof String) ? "text"
                : null;
        if (bad != null) {
            ExchangeHelpers.failText(exchange, 400, I18n.tr("server.cronJobs.badField", Map.of("field", bad)));
            return;
        }
        String who = Main.sessionsManager.getUsername(sessionId);
        int at = index instanceof Integer i ? i : Integer.MIN_VALUE;
        CronManagement.Reply r = switch (action) {
            // Without `index` it is a new job.
            case "save" -> index != null && at < 0 ? null
                    : CronEdits.save(who, user, version, index == null ? -1 : at, request.has("job") ? request.getJSONObject("job") : new JSONObject());
            // "off" only true or false: absent, "true" or 1 is refused (below), never turned into one.
            case "toggle" -> request.opt("off") instanceof Boolean off ? CronEdits.toggle(who, user, version, at, off) : null;
            case "delete" -> CronEdits.delete(who, user, version, at);
            case "variables" -> CronEdits.variables(who, user, version, request.optJSONArray("variables"));
            case "text" -> CronEdits.saveText(who, user, version, request.opt("text") instanceof String t ? t : null);
            case "restore" -> CronVersions.restore(who, user, version, file == null ? "" : file);
            case "run" -> CronRuns.run(sessionId, who, user, version, at);
            case "stop" -> CronRuns.stop(sessionId, id == null ? "" : id);
            // Moving a job changes the privileges it will run with: its line says whether it was done.
            case "move" -> CronMoves.move(who, user, version, at);
            default -> CronMoves.moveAll(who);
        };
        if (r == null) {
            ExchangeHelpers.failText(exchange, 400, I18n.tr("server.cronJobs.badField", Map.of("field", "save".equals(action) ? "index" : "off")));
            return;
        }
        JSONObject body = r.body();
        if ("move".equals(action) || "move_all".equals(action)) {
            ExchangeHelpers.audit(exchange, sessionId, "CRON_MOVED_TO_SITE", "from=" + (user == null ? "" : user) + " to=" + body.optString("to")
                    + " site=" + body.optString("site") + " moved=" + body.optInt("done", body.optBoolean("success") ? 1 : 0)
                    + " success=" + body.optBoolean("success"));
        } else if (r.status() >= 200 && r.status() < 300 && !body.has("unchanged")) {
            // The status decides (a refusal is never 2xx, CronManagement.error), as for the page.
            ExchangeHelpers.audit(exchange, sessionId, LINES.get(action), detail(action, user, at, request, id, body));
        }
        ExchangeHelpers.json(exchange, r.status(), body);
    }

    /** What the line says: whose crontab and which job, never a command or a value (they may hold a password). */
    static String detail(String action, String user, int at, JSONObject request, String id, JSONObject answer) {
        return switch (action) {
            case "save" -> "user=" + user + (at == Integer.MIN_VALUE ? " new" : " index=" + at);
            case "toggle" -> "user=" + user + " index=" + at + " off=" + request.getBoolean("off");
            case "delete" -> "user=" + user + " index=" + at;
            // A run that could not start says why in its "error" (CronRuns.run), which is empty when it started.
            case "run" -> "user=" + user + " index=" + at + " started=" + answer.optString("error").isEmpty();
            case "restore" -> "user=" + user + " version=" + request.optString("file");
            case "stop" -> "run=" + (id == null ? "" : id.substring(0, Math.min(12, id.length())));
            default -> "user=" + user;
        };
    }

    /** The value named, when it is a string; null when it is absent or of another type. */
    static String text(JSONObject request, String name) {
        return request.opt(name) instanceof String s ? s : null;
    }
}
