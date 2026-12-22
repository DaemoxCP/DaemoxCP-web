package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.security.AuthStore;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * The session of a request, as the pages and the access check need it: the token, the administrator, the role and its
 * permissions, the CSRF token, the language saved in the account, and whether a recent confirmation is there (stage 6
 * of PRIVILEGE-SEPARATION.md, 27/11/2026).
 *
 * <p>The sessions are the root part's: it checks the passkeys and the codes, it creates the sessions and it writes the
 * administrators. In one process, and in the root part, the session is read here (WebSessions, AuthStore). In the web
 * part it is asked to the root part over the socket ({@code /op/session}, {@link #remote}): the web part has no session
 * of its own, no sign-in database and no key to it, so it cannot make itself an administrator.
 *
 * <p>The web part remembers an answer for a short while: a page asked again within {@link #freshMs} does not ask
 * again, and an older answer is asked again beside the request, as WebConfig does. With the root part stuck (measured
 * at stage 2: SIGSTOP), a session it confirmed in the last {@link #staleMs} still gets the pages, which carry no data:
 * every API goes to the root part, which checks the session itself at every request. A logout forgets it at once.
 *
 * <p>A change the root part made for the session (its language, a confirmation of who the administrator is) is seen by
 * the next page: after a request that changed something (a POST the root part answered with success) the next page
 * asks at once instead of using the answer of before (21/12/2026: the language chosen showed one page late, and the
 * language button's reload kept the old one). If the root part does not answer then, the answer of before still
 * stands in, within {@link #staleMs}, as for any page.
 */
public final class SessionView {

    private static final Logger LOGGER = Logger.getLogger(SessionView.class.getName());

    private SessionView() {}

    /**
     * The session of a request. {@code confirmed}: the administrator confirmed who they are within
     * Access.CONFIRMATION_SECONDS; {@code fresh}: they signed in within that time (Access.confirmingChanges).
     */
    public record Info(String token, String admin, String role, Set<String> permissions, String csrf, String language, boolean confirmed,
                       boolean fresh) {
        public Info {
            permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        }

        public boolean may(String permission) {
            return permission != null && permissions.contains(permission);
        }

        JSONObject json() {
            return new JSONObject().put("valid", true).put("admin", admin).put("role", role)
                    .put("permissions", new JSONArray(permissions)).put("csrf", csrf)
                    .put("language", language == null ? "" : language).put("confirmed", confirmed).put("fresh", fresh);
        }

        static Info fromJson(String token, JSONObject o) {
            if (o == null || !o.optBoolean("valid")) return null;
            Set<String> perms = new java.util.HashSet<>();
            JSONArray a = o.optJSONArray("permissions");
            if (a != null) for (int i = 0; i < a.length(); i++) perms.add(a.optString(i));
            String lang = o.optString("language", "");
            return new Info(token, o.optString("admin", ""), o.optString("role", ""), perms, o.optString("csrf", ""),
                    lang.isEmpty() ? null : lang, o.optBoolean("confirmed"), o.optBoolean("fresh"));
        }
    }

    /**
     * What the web part asks the root part: the token, the browser, the address, and whether the request is the
     * administrator's (a page they open: its last activity moves; the check before forwarding a request, which the root
     * part checks again with its own mark: it does not).
     */
    public record Query(String token, String userAgent, String ip, boolean activity) {}

    /** The web part: the root part's answer for a session, or IOException when it does not answer. Null: here. */
    public static volatile Function<Query, JSONObject> remote = null;

    /** The session is read once per request, kept beside it (ExchangeScope: never the exchange's attributes, the route's). */
    static final String ATTRIBUTE = "daemoxcp.web.session";
    private static final Object NONE = new Object();

    /** How long an answer is used without asking again, and how long it stands in for a root part that does not answer. */
    static volatile long freshMs = 5_000, staleMs = 120_000;

    /** {@code askedAt}: when the question that brought this answer left, by System.nanoTime. */
    private record Remembered(Info info, String userAgent, long at, long askedAt) {}

    private static final Map<String, Remembered> REMEMBERED = new ConcurrentHashMap<>();
    private static final Set<String> ASKING = ConcurrentHashMap.newKeySet();
    /** When the root part last changed something for a session (System.nanoTime): an answer asked before it is old. */
    private static final Map<String, Long> CHANGED = new ConcurrentHashMap<>();

    /**
     * The session of this request, or null: none, expired, another browser, an administrator who is gone. Its last
     * activity moves to now, unless the request is a page's own refresh (WebSessions.BACKGROUND_HEADER).
     */
    public static Info of(HttpExchange exchange) {
        return of(exchange, WebSessions.activity(exchange));
    }

    /**
     * The web part's check before it forwards a request to the root part: the same session, but its last activity is
     * not moved here. The root part checks the session again when the request arrives, and moves it or not by the
     * request's own mark: asked here as well, a page's own refresh would have counted as the administrator's.
     */
    public static Info gate(HttpExchange exchange) {
        return of(exchange, false);
    }

    private static Info of(HttpExchange exchange, boolean activity) {
        Object cached = ExchangeScope.get(exchange, ATTRIBUTE);
        if (cached == NONE) return null;
        if (cached instanceof Info i) return i;
        String token = SessionCookie.token(exchange);
        String ua = exchange.getRequestHeaders().getFirst("User-Agent");
        Info info = token == null || token.isEmpty() ? null
                : check(token, ua == null ? "" : ua, RequestOrigin.getRealIpAddress(exchange), activity);
        ExchangeScope.put(exchange, ATTRIBUTE, info == null ? NONE : info);
        return info;
    }

    /** The session of a token: here, or asked to the root part. */
    static Info check(String token, String userAgent, String ip, boolean activity) {
        Function<Query, JSONObject> r = remote;
        return r == null ? local(token, userAgent, ip, activity) : remembered(r, new Query(token, userAgent, ip, activity));
    }

    /**
     * Here: the session of this process (the root part, or one process). With {@code activity} its last activity moves
     * to now (a request of the administrator's); without, it is only read (a page's own refresh). A session whose
     * administrator is gone (removed, renamed from the server's menu) is closed.
     */
    public static Info local(String token, String userAgent, String ip, boolean activity) {
        WebSessions s = Main.sessionsManager;
        if (s == null || token == null || token.isEmpty() || !s.checkExistingSession(token, userAgent == null ? "" : userAgent, ip)) return null;
        // The session's own administrator only, as the access check always read it: never a name from the configuration.
        String username = s.getUsername(token);
        Optional<AuthStore.Admin> admin = username == null ? Optional.empty() : AuthStore.adminByUsername(username);
        if (admin.isEmpty()) {
            s.deleteCookie(token);
            return null;
        }
        if (activity) s.recordActivity(token);
        return new Info(token, admin.get().username(), admin.get().role(), AuthStore.permissionsOf(admin.get().role()),
                s.getCsrfToken(token), AuthStore.adminLanguage(admin.get().username()),
                s.reauthenticatedWithin(token, Access.CONFIRMATION_SECONDS), s.signedInWithin(token, Access.CONFIRMATION_SECONDS));
    }

    /**
     * The root part's answer to the web part (/op/session): the session, or {"valid": false}. Its last activity moves
     * only when the web part says the request is the administrator's ("activity": true; absent, it is not).
     */
    public static JSONObject answer(JSONObject in) {
        String token = in.optString("token", "");
        if (!RootChannel.TOKEN.matcher(token).matches()) return new JSONObject().put("valid", false);
        Info i = local(token, in.optString("user_agent", ""), in.optString("ip", ""), in.optBoolean("activity", false));
        return i == null ? new JSONObject().put("valid", false) : i.json();
    }

    private static Info remembered(Function<Query, JSONObject> r, Query q) {
        Remembered m = REMEMBERED.get(q.token());
        long now = System.currentTimeMillis();
        if (m != null && m.userAgent().equals(q.userAgent())) {
            long age = now - m.at();
            // Changed since this answer was asked: asked now; the answer of before only if the root part does not answer.
            Long changed = CHANGED.get(q.token());
            if (changed != null && changed - m.askedAt() >= 0) return ask(r, q, age < staleMs ? m.info() : null);
            // A page the administrator opens is asked beside it even when the answer is fresh: the root part must
            // record the activity, or a page opened a moment after a refresh's check would not count.
            if (age < freshMs && !q.activity()) return m.info();
            if (age < staleMs) {
                // Beside the request: the answer of a moment ago now, the root part's at the next page.
                String asking = q.token() + (q.activity() ? "+" : "-");
                if (ASKING.add(asking)) Thread.ofVirtual().start(() -> {
                    try {
                        ask(r, q, null);
                    } finally {
                        ASKING.remove(asking);
                    }
                });
                return m.info();
            }
        }
        return ask(r, q, null);
    }

    /**
     * Asks the root part and remembers the answer; when it does not answer, {@code ifSilent} (no session, or the answer
     * of before). A change marked while the question was on its way stays marked: the answer may be from before it.
     */
    private static Info ask(Function<Query, JSONObject> r, Query q, Info ifSilent) {
        long started = System.nanoTime();
        JSONObject a;
        try {
            a = r.apply(q);
        } catch (RuntimeException e) {
            LOGGER.warning("[SessionView] the root part does not answer about a session: " + e.getMessage());
            return ifSilent;
        }
        Info info = Info.fromJson(q.token(), a);
        if (info == null) REMEMBERED.remove(q.token());
        else REMEMBERED.put(q.token(), new Remembered(info, q.userAgent(), System.currentTimeMillis(), started));
        Long changed = CHANGED.get(q.token());
        if (changed != null && started - changed > 0) CHANGED.remove(q.token(), changed);
        if (REMEMBERED.size() > 10_000) REMEMBERED.clear();
        return info;
    }

    /** The web part: the root part changed something for this session; the next page asks before it is written. */
    public static void changed(String token) {
        if (token == null) return;
        if (CHANGED.size() > 10_000) CHANGED.clear();
        CHANGED.put(token, System.nanoTime());
    }

    /** The web part: a session that has just ended (logout), never remembered as valid. */
    public static void forget(String token) {
        if (token == null) return;
        REMEMBERED.remove(token);
        CHANGED.remove(token);
    }

    /** The tests: nothing remembered. */
    public static void forgetAll() {
        REMEMBERED.clear();
        CHANGED.clear();
    }

    /** The web part's question to the root part over the socket, with a short deadline: a page waits little. */
    public static Function<Query, JSONObject> overSocket(java.nio.file.Path socket) {
        return q -> {
            try {
                return RootChannel.operation(socket, "/op/session", new JSONObject().put("token", q.token())
                        .put("user_agent", q.userAgent()).put("ip", q.ip() == null ? "" : q.ip())
                        .put("activity", q.activity()), 3);
            } catch (IOException e) {
                throw new IllegalStateException(e.getMessage(), e);
            }
        };
    }
}
