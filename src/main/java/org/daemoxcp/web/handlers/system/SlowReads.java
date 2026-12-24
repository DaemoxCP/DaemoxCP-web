package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.json.JSONObject;

import java.time.Duration;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The System page's slow reads, out of the handlers' line (security review 01/12/2026, F58).
 *
 * <p>Until then they ran holding the root part's one lock for handlers (SSLWebServer.oneAtATime), sign-in included, and
 * their commands had no time limit: pkg update and pkg audit -F go to the network, the previews copy pkg's database and
 * simulate. Any administrator, the viewer role too (system.view), could send a few dozen of them at once and every other
 * administrator, and every sign-in, waited behind them for as long as they kept sending. Now:
 * <ul>
 *   <li>they run without the handlers' lock (they read the system, nothing the handlers share);</li>
 *   <li>the same read (action, language, the request's values) asked again while it runs is not run twice: the second
 *       waits for the first one's answer;</li>
 *   <li>one read at a time for each session: another one, while it runs, is refused at once;</li>
 *   <li>at most {@value #AT_ONCE} reads at the same time for the whole panel, the others wait their turn, without the
 *       lock, at most {@link #WAIT};</li>
 *   <li>every command they run through SystemApi.out and run stops after {@link #commandTimeout} (each one, not the
 *       whole read).</li>
 * </ul>
 */
final class SlowReads {

    private SlowReads() {}

    /** The reads that run commands that may take minutes, or go to the network. */
    static final Set<String> ACTIONS = Set.of("updates_status", "package_preflight",
            "jails_updates_status", "panel_release_check", "os_preflight", "mysql84_preflight", "install_check", "panel_door_check");

    /** How many slow reads may run at the same time, for the whole panel. */
    static final int AT_ONCE = 2;

    /** How long a read waits for its turn, or for the same read already running. */
    static Duration WAIT = Duration.ofMinutes(10);

    /** How long each command of a slow read may run (SystemApi.out and run); the tests shorten it. */
    static volatile Duration commandTimeout = Duration.ofMinutes(5);

    private static final Semaphore SLOTS = new Semaphore(AT_ONCE, true);
    private static final ConcurrentHashMap<String, CompletableFuture<JSONObject>> RUNNING = new ConcurrentHashMap<>();
    private static final Set<String> SESSIONS = ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Boolean> IN_READ = ThreadLocal.withInitial(() -> false);

    /** Whether this thread is running a slow read: its commands then have a time limit. */
    static boolean timed() {
        return IN_READ.get();
    }

    /** The same read: the action, the language its texts are in, and the request's values (the token is in a header). */
    static String key(String action, JSONObject req) {
        StringBuilder k = new StringBuilder(action).append('|').append(I18n.current());
        for (String name : new TreeSet<>(req.keySet())) {
            if (name.equals("action")) continue;
            k.append('|').append(name).append('=').append(req.opt(name));
        }
        return k.toString();
    }

    /** The answer of a slow read, run as the class says. */
    static JSONObject read(String action, SystemCall call, SystemAction handler) throws Exception {
        String key = key(action, call.req());
        CompletableFuture<JSONObject> running = RUNNING.get(key);
        if (running != null) return joined(running);
        String session = String.valueOf(call.sessionId());
        if (!SESSIONS.add(session)) return refused("server.w.slowRead.oneAtATime");
        CompletableFuture<JSONObject> mine = new CompletableFuture<>();
        try {
            running = RUNNING.putIfAbsent(key, mine);
            if (running != null) {
                SESSIONS.remove(session);
                return joined(running);
            }
            return SSLWebServer.outsideTheLock(() -> {
                JSONObject answer;
                if (!SLOTS.tryAcquire(WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                    answer = refused("server.w.slowRead.busy");
                } else {
                    IN_READ.set(true);
                    try {
                        answer = handler.run(call);
                    } finally {
                        IN_READ.remove();
                        SLOTS.release();
                    }
                }
                mine.complete(answer);
                return new JSONObject(answer.toString());
            });
        } catch (Exception | Error e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            RUNNING.remove(key, mine);
            SESSIONS.remove(session);
        }
    }

    /** The answer of the same read run by another request: a copy of its own, waited without the handlers' lock. */
    private static JSONObject joined(CompletableFuture<JSONObject> running) throws Exception {
        return SSLWebServer.outsideTheLock(() -> {
            try {
                return new JSONObject(running.get(WAIT.toMillis(), TimeUnit.MILLISECONDS).toString());
            } catch (TimeoutException e) {
                return refused("server.w.slowRead.busy");
            }
        });
    }

    private static JSONObject refused(String key) {
        return new JSONObject().put("success", false).put("error", I18n.tr(key));
    }
}
