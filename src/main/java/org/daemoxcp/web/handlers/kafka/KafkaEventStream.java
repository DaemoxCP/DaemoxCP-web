package org.daemoxcp.web.handlers.kafka;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.daemoxcp.web.webserver.HostCheck;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.daemoxcp.web.webserver.Responses;
import org.daemoxcp.web.webserver.SessionCookie;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Kafka's operations with progress (Server-Sent Events): a connector's creation, from the form or a preset, and the full
 * reset. Sending the progress as it comes keeps Cloudflare from closing a request that lasts minutes.
 *
 * <p>The operation and its parameters come with a POST "stream_start" (KafkaApi, with the CSRF token); the EventSource's
 * GET carries only the one-time identifier it got. In the pages' shape since PAGES-SHAPE.md section 7 (06/12/2026): the
 * stream's type with its charset and never kept by a cache (rule r15); no exception's text to the page (rule r19); the
 * reset in the audit log at its start and its end, a creation once Connect has the connector (rule r22).
 */
public class KafkaEventStream implements HttpHandler {
    static final Logger LOGGER = Logger.getLogger(KafkaEventStream.class.getName());

    /** An operation delivered with the POST (KafkaApi "stream_start") and not yet opened. */
    private record StreamJob(String sessionId, JSONObject params, long created) {}
    private static final Map<String, StreamJob> JOBS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long JOB_TTL_MS = 120_000;
    /** The most operations delivered and not yet opened: beyond it a new one is refused, none already there is dropped. */
    static final int MAX_JOBS = 100;
    private static final java.security.SecureRandom JOB_RANDOM = new java.security.SecureRandom();
    /** An operation's identifier, as offer makes it. */
    private static final java.util.regex.Pattern JOB_ID = java.util.regex.Pattern.compile("[0-9a-f]{64}");

    /**
     * Keeps the parameters on the server side and returns the identifier to put in the EventSource URL; null when
     * {@link #MAX_JOBS} are waiting (until 06/12/2026 they were all dropped, other administrators' too).
     */
    static synchronized String offer(String sessionId, JSONObject params) {
        long now = System.currentTimeMillis();
        JOBS.values().removeIf(j -> now - j.created() > JOB_TTL_MS);
        if (JOBS.size() >= MAX_JOBS) return null;
        byte[] b = new byte[32];
        JOB_RANDOM.nextBytes(b);
        String id = java.util.HexFormat.of().formatHex(b);
        JOBS.put(id, new StreamJob(sessionId, params, now));
        return id;
    }
    static final String KAFKA_BOOTSTRAP = "127.0.0.1:9092";

    /** The operations of the stream the work part runs (ROOT-REDUCTION.md stage 4b); the full reset stays root's. */
    public static final java.util.Set<String> WORK_PART_ACTIONS = java.util.Set.of("createConnector", "createFromPreset");

    /** Every operation of the stream: the work part's, and the full reset. */
    public static final java.util.Set<String> ACTIONS = java.util.Set.of("createConnector", "createFromPreset", "fullCleanup");

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        Responses.addSecurityHeaders(exchange);
        if (org.daemoxcp.web.util.Shell.inWorkPart()) {
            handleInWorkPart(exchange);
            return;
        }
        try {
            if (!HostCheck.check_host(exchange)) { HostCheck.refuse(exchange); return; }

            // SSE uses GET (EventSource can only do GET requests)
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendSSEError(exchange, I18n.tr("server.kafka.sse.method"));
                return;
            }

            // The session cookie, read as the access check reads it (SessionCookie). It is a credential: it does not end
            // up in the logs, not even in part.
            String sessionId = SessionCookie.token(exchange);

            String userAgent = RequestOrigin.getUserAgent(exchange);
            String clientIp = RequestOrigin.getRealIpAddress(exchange);

            if (sessionId == null) {
                LOGGER.warning("SSE - Session validation failed: sessionId is NULL");
                sendSSEError(exchange, I18n.tr("server.kafka.sse.noCookie"));
                return;
            }

            if (!Main.sessionsManager.checkExistingSession(sessionId, userAgent, clientIp)) {
                LOGGER.warning("SSE - Session validation failed: session not found or expired");
                sendSSEError(exchange, I18n.tr("server.kafka.sse.expired"));
                return;
            }

            // The URL carries only the operation's identifier: the parameters (passwords included)
            // arrived with the POST "stream_start", with the CSRF token. It is valid once, for the
            // session that requested it, within two minutes.
            String jobId = jobIdOf(exchange.getRequestURI().getRawQuery());
            // Only the session that requested it consumes it: another one does not open it and does not burn it.
            StreamJob job = jobId == null ? null : JOBS.get(jobId);
            if (job != null && (!job.sessionId().equals(sessionId) || !JOBS.remove(jobId, job))) job = null;
            if (job == null || System.currentTimeMillis() - job.created() > JOB_TTL_MS) {
                sendSSEError(exchange, I18n.tr("server.kafka.streamExpired"));
                return;
            }

            // Opening the stream is the administrator's (the job they started): one activity, the stream after it none.
            Main.sessionsManager.recordActivity(sessionId);

            JSONObject request = job.params();
            String action = request.getString("action");

            // A GET that changes things: the guard lets GETs through, so the scheduled restart is checked here. The
            // operation was queued with the POST "stream_start", up to two minutes before (RestartLock).
            org.daemoxcp.web.system.RestartLock.State lock = org.daemoxcp.web.system.RestartLock.current();
            if (!lock.known() || lock.scheduled()) {
                sendSSEError(exchange, I18n.tr(lock.known() ? "server.restartLock.refused" : "server.restartLock.unknown"));
                return;
            }

            // One operation on Kafka at a time (KafkaOperation): a creation or a reset waits for no one, it says who
            // holds the turn. The creation gives it back once Connect has the connector (the snapshot is not an
            // operation); the reset at its end.
            String turnId = "kafka-stream-" + action + "-" + System.nanoTime();
            String busy = org.daemoxcp.web.system.KafkaOperation.take(turnId,
                    "fullCleanup".equals(action) ? I18n.tr("server.kafka.turn.reset") : I18n.tr("server.kafka.turn.create"));
            if (busy != null) {
                sendSSEError(exchange, busy);
                return;
            }
            try {
                // A connector's creation runs in the work part (stage 4b): root has checked the session, the operation
                // and the restart, and holds the Kafka turn; the work part gets the operation's parameters and the stream
                // comes back through here as it is.
                if (WORK_PART_ACTIONS.contains(action)) {
                    // The work part's answer brings its own headers, the security ones included: root's would be repeated.
                    exchange.getResponseHeaders().clear();
                    String why = SSLWebServer.streamToWorkPart(exchange, "/kafka_sse", request, turnId);
                    if (why != null) {
                        Responses.addSecurityHeaders(exchange);
                        sendSSEError(exchange, why);
                    }
                    return;
                }

                // The full reset, root's: the only other operation stream_start lets through. In the audit log at its
                // start and at its end (until 06/12/2026 it was in no log at all).
                String admin = Main.sessionsManager.getUsername(sessionId);
                org.daemoxcp.web.security.AuthStore.audit(admin, "KAFKA_RESET_STARTED", "", clientIp);
                streamHeaders(exchange);
                boolean done = false;
                try (OutputStream os = exchange.getResponseBody()) {
                    // Minutes of stopping, wiping and formatting: without the handlers' lock, the other pages keep
                    // answering (outsideTheLock). The Kafka turn keeps every other Kafka operation out.
                    done = SSLWebServer.outsideTheLock(() -> KafkaFullCleanup.run(os));
                } finally {
                    org.daemoxcp.web.security.AuthStore.audit(admin, done ? "KAFKA_RESET_DONE" : "KAFKA_RESET_NOT_DONE", "", clientIp);
                }
            } finally {
                org.daemoxcp.web.system.KafkaOperation.release(turnId);
            }

        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error in Kafka SSE", e);
            try {
                sendSSEError(exchange, I18n.tr("server.kafka.sse.failed"));
            } catch (IOException ignored) {
                // The headers already went, or the page went away: the log has it.
            }
        }
    }

    /** The "job" of a query (job=ID, nothing else read), or null when it is not one of offer's identifiers. Pure. */
    static String jobIdOf(String rawQuery) {
        if (rawQuery == null) return null;
        for (String param : rawQuery.split("&"))
            if (param.startsWith("job=") && JOB_ID.matcher(param.substring(4)).matches()) return param.substring(4);
        return null;
    }

    /** An event stream's headers: its type with the charset (rule r15), never kept by a cache, not buffered on the way. */
    static void streamHeaders(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no"); // Disables nginx/cloudflare buffering
        exchange.sendResponseHeaders(200, 0);
    }

    /**
     * The work part's side: only what root sends (a POST with the parameters of a creation, for who signed in, with a
     * changing request token); never a browser's request, which never reaches the work part on this route.
     */
    private void handleInWorkPart(HttpExchange exchange) throws IOException {
        JSONObject request;
        try {
            String sessionId = SessionCookie.token(exchange);
            boolean valid = sessionId != null && Main.sessionsManager.checkExistingSession(sessionId,
                    RequestOrigin.getUserAgent(exchange), RequestOrigin.getRealIpAddress(exchange));
            // Read up to the Kafka page's own bound and never further (until 06/12/2026 read whole whatever its size):
            // what root forwards is a stream's parameters, which came within that bound with stream_start.
            byte[] body = "POST".equals(exchange.getRequestMethod()) && valid
                    ? exchange.getRequestBody().readNBytes(KafkaApi.MAX_BODY + 1) : null;
            request = body != null && body.length <= KafkaApi.MAX_BODY ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : null;
        } catch (org.json.JSONException e) {
            request = null;
        }
        String action = request == null ? "" : request.optString("action", "");
        if (!WORK_PART_ACTIONS.contains(action)) {
            sendSSEError(exchange, I18n.tr("server.access.forbidden"));
            return;
        }
        streamHeaders(exchange);
        try (OutputStream os = exchange.getResponseBody()) {
            // The turn is root's, taken for this request: the creation gives it back early (KafkaOperation.release).
            if ("createConnector".equals(action)) ConnectorCreation.create(request, os, null);
            else ConnectorCreation.createFromPreset(request.opt("preset"), os, null);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Error in Kafka SSE (work part)", e);
        }
    }

    static void sendSSE(OutputStream os, String event, JSONObject data) throws IOException {
        String message = "event: " + event + "\ndata: " + data.toString() + "\n\n";
        os.write(message.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static void sendSSEError(HttpExchange exchange, String error) throws IOException {
        streamHeaders(exchange);
        try (OutputStream os = exchange.getResponseBody()) {
            sendSSE(os, "error_event", new JSONObject().put("success", false).put("error", error));
        }
    }
}
