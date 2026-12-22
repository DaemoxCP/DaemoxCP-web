package org.daemoxcp.web.handlers.mysql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Deletion of a database and of its user, with the DeleteDatabase confirmation, the session's CSRF token in the
 * X-CSRF-Token header for the POSTs:
 *  POST `{action:"preview", database, username}`: what is lost, and the confirmation's token;
 *  POST `{action:"delete", database, username, token, typed, passkeyRequest, passkeyCredential, copy}`:
 *       starts copy and deletion, answers 202 with the job; the line MYSQL_DB_DELETION_STARTED says who asked which;
 *  GET  `?job=ID`: how far the job has got (only for the session that started it).
 * The earlier request, without `action`, no longer deletes anything.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 the token came in the body and no line was written.
 */
public class DeleteMysqlUser implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(DeleteMysqlUser.class.getName());
    /** Confirmation tokens and job identifiers: 32 random bytes in hexadecimal. */
    private static final java.util.regex.Pattern HEX = java.util.regex.Pattern.compile("[0-9a-f]{64}");

    /**
     * Whether a passkey can confirm here (the panel reached by its name): decided by the root part when this runs in the
     * work part (WorkOps, ROOT-REDUCTION.md stage 2), from the request's own Host there.
     */
    static boolean passkeyPossible(String hostHeader) throws IOException {
        if (org.daemoxcp.web.util.Shell.inWorkPart())
            return org.daemoxcp.web.system.WorkOps.call("passkey_possible", null).optBoolean("possible");
        return org.daemoxcp.web.security.PasskeyService.rpId(hostHeader) != null;
    }

    /** The passkey's challenge for this session: started by the root part, which has the sessions, in the work part. */
    static JSONObject passkeyChallenge(HttpExchange exchange, String sessionId, String panelUser, String hostHeader) throws Exception {
        if (org.daemoxcp.web.util.Shell.inWorkPart()) {
            JSONObject a = org.daemoxcp.web.system.WorkOps.call("passkey_challenge", null);
            return new JSONObject().put("request", a.getString("request")).put("options", a.getJSONObject("options"));
        }
        org.daemoxcp.web.security.PasskeyService.Started st = org.daemoxcp.web.security.PasskeyService.startStepUp(
                org.daemoxcp.web.security.AuthStore.adminByUsername(panelUser).orElseThrow(), sessionId,
                org.daemoxcp.web.security.PasskeyService.rpId(hostHeader),
                org.daemoxcp.web.security.PasskeyService.origin(exchange instanceof com.sun.net.httpserver.HttpsExchange, hostHeader));
        return new JSONObject().put("request", st.requestId()).put("options", new JSONObject(st.optionsJson()));
    }

    /** The longest body: the names, the confirmation and a passkey's signature. Beyond it 413, never read further. */
    static final int MAX_BODY = 16384;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                String id = ExchangeHelpers.param(exchange.getRequestURI().getRawQuery(), "job");
                if (id == null || !HEX.matcher(id).matches()) {
                    ExchangeHelpers.fail(exchange, 400, "server.db.noJob");
                    return;
                }
                org.daemoxcp.web.system.DeleteDatabase.Reply r = org.daemoxcp.web.system.DeleteDatabase.status(sessionId, id);
                ExchangeHelpers.json(exchange, r.status(), r.body());
                return;
            }
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject req = ExchangeHelpers.request(exchange, MAX_BODY);
            if (req == null) return;

            String database = req.optString("database", "");
            String username = req.optString("username", "");
            String panelUser = Main.sessionsManager.getUsername(sessionId);
            String action = req.optString("action", "");
            org.daemoxcp.web.system.DeleteDatabase.Reply r;
            String hostHeader = exchange.getRequestHeaders().getFirst("Host") == null ? "" : exchange.getRequestHeaders().getFirst("Host");
            if ("preview".equals(action)) {
                r = org.daemoxcp.web.system.DeleteDatabase.preview(sessionId, panelUser, database, username, passkeyPossible(hostHeader));
                // The confirmation with the passkey: the challenge starts with the preview, the signature
                // comes back with the deletion
                if (r.status() == 200 && r.body().optBoolean("needsPasskey", false)) {
                    try {
                        r.body().put("passkey", passkeyChallenge(exchange, sessionId, panelUser, hostHeader));
                    } catch (Exception e) {
                        LOGGER.log(Level.WARNING, "Passkey challenge for database deletion not created", e);
                        ExchangeHelpers.fail(exchange, 503, "server.passkey.failed");
                        return;
                    }
                }
            } else if ("delete".equals(action)) {
                String token = req.optString("token", "");
                // Without `copy`, or with a value that is not true/false, the copy is made.
                boolean copy = !(req.opt("copy") instanceof Boolean b) || b;
                JSONObject credential = req.optJSONObject("passkeyCredential");
                r = org.daemoxcp.web.system.DeleteDatabase.delete(sessionId, panelUser, database, username,
                        HEX.matcher(token).matches() ? token : null,
                        req.optString("typed", ""), req.optString("passkeyRequest", ""),
                        credential == null ? "" : credential.toString(), copy);
                if (r.status() == 400 || r.status() == 403)
                    LOGGER.warning("Deletion confirmation of " + database + " refused (" + r.status()
                            + ") for panel user " + panelUser);
                // The deletion runs on after the answer: the line when it starts, its end in its job and in the log.
                if (r.status() == 202)
                    ExchangeHelpers.audit(exchange, sessionId, "MYSQL_DB_DELETION_STARTED", "database=" + database + " user=" + username
                            + " copy=" + copy);
            } else {
                ExchangeHelpers.fail(exchange, 400, "server.common.unknownRequest");
                return;
            }
            ExchangeHelpers.json(exchange, r.status(), r.body());
        }, "GET", "POST");
    }
}
