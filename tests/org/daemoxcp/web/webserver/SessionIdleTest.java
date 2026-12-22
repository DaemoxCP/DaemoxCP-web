package org.daemoxcp.web.webserver;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.content.Layout;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.system.FakeExchange;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A session ends after half an hour without the administrator, and twelve hours after the sign-in in any case; a
 * request a page makes by itself is not the administrator (MAIL-PARITY.md stage 6, as DaemoxCP Mail #289 and #378):
 *
 * <ol>
 *   <li>WebSessions: 29 minutes without activity still there, 31 not; an ended session not given back by a request; the
 *       absolute end whatever the activity; the ended ones removed;</li>
 *   <li>a request marked X-Panel-Background is not activity, any other is; the root part moves the last activity only
 *       for the administrator's (SessionView.local, /op/session), the web part tells it which a request is (a page: yes;
 *       its check before forwarding: no) and asks beside a fresh answer when a page is opened;</li>
 *   <li>the mark crosses from the web part to the root part (RootChannel's headers), and reaches the root part's request;</li>
 *   <li>the cookie has no Max-Age: a browser-session cookie; the 401 of a request without a session says it ended;</li>
 *   <li>/api/session, "Stay signed in": a GET of every role, its answer the half hour;</li>
 *   <li>the warning on every page with the frame, not on the sign-in page; panel-session.js in every page's head;</li>
 *   <li>the pages: every repeating timer goes through panelRepeat or makes no request; panel.js marks a page's own
 *       requests and sends an ended session to the sign-in, which says why.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.webserver.SessionIdleTest)
 *   from a folder that holds src/ (the pages' sources are read from there).
 */
public class SessionIdleTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String UA = FakeExchange.UA, IP = FakeExchange.IP;

    static Session find(String token) {
        for (Session s : Main.sessionsManager.sessions) if (s.code.equals(token)) return s;
        return null;
    }

    static String newSession(String admin) {
        String t = (String) Main.sessionsManager.Add_Session(UA, IP)[1];
        Main.sessionsManager.setUsername(t, admin);
        return t;
    }

    static FakeExchange request(String method, String path, String token) {
        FakeExchange ex = new FakeExchange(method, path, null);
        if (token != null) ex.requestHeaders.add("Cookie", WebConfig.cookieName() + "=" + token);
        return ex;
    }

    static String source(String path) throws Exception {
        return Files.readString(Path.of("src/main/resources/" + path), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();
        AuthStore.createAdmin("admin");
        Main.sessionsManager = new WebSessions();
        System.setOut(realOut);

        System.out.println("== 1. Half an hour without the administrator, twelve hours at most ==");
        check("the idle time is half an hour, the absolute end twelve hours", WebSessions.IDLE_SECONDS == 1800 && WebSessions.ABSOLUTE_SECONDS == 12 * 3600);
        String t = newSession("admin");
        Session s = find(t);
        Instant now = Instant.now();
        check("a new session: its last activity now, its end twelve hours from now",
                s != null && Math.abs(s.lastActivity.getEpochSecond() - now.getEpochSecond()) < 5
                        && Math.abs(s.expire.getEpochSecond() - now.plusSeconds(12 * 3600).getEpochSecond()) < 5
                        && Main.sessionsManager.checkExistingSession(t, UA, IP));
        s.lastActivity = Instant.now().minusSeconds(29 * 60);
        check("29 minutes without activity: still there, and the check does not move its last activity",
                Main.sessionsManager.checkExistingSession(t, UA, IP) && s.lastActivity.isBefore(Instant.now().minusSeconds(28 * 60)));
        Main.sessionsManager.recordActivity(t);
        check("  a request of the administrator's: the half hour starts again", s.lastActivity.isAfter(Instant.now().minusSeconds(5)));
        s.lastActivity = Instant.now().minusSeconds(31 * 60);
        check("31 minutes without activity: over", !Main.sessionsManager.checkExistingSession(t, UA, IP));
        Main.sessionsManager.recordActivity(t);
        check("  and a request does not give it back", !Main.sessionsManager.checkExistingSession(t, UA, IP)
                && s.lastActivity.isBefore(Instant.now().minusSeconds(30 * 60)));
        Main.sessionsManager.removeExpiredSessions();
        check("  the ended sessions are removed", find(t) == null);
        String t2 = newSession("admin");
        Session s2 = find(t2);
        s2.expire = Instant.now().minusSeconds(1);
        Main.sessionsManager.recordActivity(t2);
        check("past its twelve hours: over, however active", !Main.sessionsManager.checkExistingSession(t2, UA, IP));

        System.out.println("\n== 2. A page's own request is not the administrator ==");
        FakeExchange plain = request("GET", "/home", null);
        FakeExchange marked = request("POST", "/kafka_api", null);
        marked.requestHeaders.set(WebSessions.BACKGROUND_HEADER, "1");
        FakeExchange other = request("POST", "/kafka_api", null);
        other.requestHeaders.set(WebSessions.BACKGROUND_HEADER, "0");
        check("no mark: activity; X-Panel-Background: 1: not; any other value: activity",
                WebSessions.activity(plain) && !WebSessions.activity(marked) && WebSessions.activity(other));
        String t3 = newSession("admin");
        Session s3 = find(t3);
        Instant old = Instant.now().minusSeconds(20 * 60);
        s3.lastActivity = old;
        check("the root part, a page's own request: the session found, its last activity left where it was",
                SessionView.local(t3, UA, IP, false) != null && s3.lastActivity.equals(old));
        check("  the administrator's: found, and its last activity now",
                SessionView.local(t3, UA, IP, true) != null && s3.lastActivity.isAfter(Instant.now().minusSeconds(5)));
        s3.lastActivity = old;
        JSONObject a = SessionView.answer(new JSONObject().put("token", t3).put("user_agent", UA).put("ip", IP));
        check("the web part's question without \"activity\": the session, its last activity not moved",
                a.optBoolean("valid") && s3.lastActivity.equals(old));
        SessionView.answer(new JSONObject().put("token", t3).put("user_agent", UA).put("ip", IP).put("activity", true));
        check("  with \"activity\": true: moved", s3.lastActivity.isAfter(Instant.now().minusSeconds(5)));

        // The web part: what it tells the root part.
        List<Boolean> told = java.util.Collections.synchronizedList(new ArrayList<>());
        long savedFresh = SessionView.freshMs, savedStale = SessionView.staleMs;
        // Recorded after the root part answered: the web part tells it beside the page, on a thread of its own, and a
        // question recorded before its answer let the check below read the last activity not moved yet, and the answer
        // that came later move it under the next check (one run in three on the test VM, 18/12/2026).
        SessionView.remote = q -> {
            JSONObject answer = SessionView.answer(new JSONObject().put("token", q.token()).put("user_agent", q.userAgent())
                    .put("ip", q.ip() == null ? "" : q.ip()).put("activity", q.activity()));
            told.add(q.activity());
            return answer;
        };
        try {
            SessionView.freshMs = 60_000;
            SessionView.forgetAll();
            s3.lastActivity = old;
            check("the web part's check before forwarding: asked without activity",
                    SessionView.gate(request("POST", "/kafka_api", t3)) != null && told.equals(List.of(false)) && s3.lastActivity.equals(old));
            check("  again at once: the answer of a moment ago, nothing asked", SessionView.gate(request("POST", "/kafka_api", t3)) != null
                    && told.size() == 1);
            FakeExchange page = request("GET", "/home", t3);
            check("a page the administrator opens, at once: the answer of a moment ago", SessionView.of(page) != null);
            for (int i = 0; i < 80 && told.size() < 2; i++) Thread.sleep(25);
            check("  and the root part told beside it, with activity: its last activity now (" + told + ")",
                    told.size() == 2 && told.get(1) && s3.lastActivity.isAfter(Instant.now().minusSeconds(5)));
            s3.lastActivity = old;
            FakeExchange ownRefresh = request("GET", "/home", t3);
            ownRefresh.requestHeaders.set(WebSessions.BACKGROUND_HEADER, "1");
            check("a page's own request in the web part: the answer of a moment ago, nothing told",
                    SessionView.of(ownRefresh) != null);
            Thread.sleep(300);
            check("  its last activity not moved", told.size() == 2 && s3.lastActivity.equals(old));
            SessionView.forgetAll();
            told.clear();
            SessionView.of(request("GET", "/home", t3));
            check("nothing remembered: a page asks the root part with activity", told.equals(List.of(true)));
        } finally {
            SessionView.remote = null;
            SessionView.forgetAll();
            SessionView.freshMs = savedFresh;
            SessionView.staleMs = savedStale;
        }

        System.out.println("\n== 3. The mark crosses to the root part ==");
        check("X-Panel-Background is among the headers the web part forwards", RootChannel.HEADERS.contains("X-panel-background"));
        RootChannel.Request r = new RootChannel.Request("/kafka_api", "POST", "/kafka_api", null,
                Map.of("Content-type", "application/json", "X-panel-background", "1", "Cookie", "nope=1"), IP, "en", t3,
                "{}".getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        RootChannel.writeRequest(wire, r);
        RootChannel.Request back = RootChannel.readRequest(new ByteArrayInputStream(wire.toByteArray()), RootChannel.REQUEST_MAGIC).request();
        check("written and read back: the mark there, the cookie not (" + back.headers().keySet() + ")",
                "1".equals(back.headers().get("X-panel-background")) && !back.headers().containsKey("Cookie"));
        ForwardedExchange fe = new ForwardedExchange(back, OutputStream.nullOutputStream());
        RootChannel.Request plainBack = new RootChannel.Request("/kafka_api", "POST", "/kafka_api", null,
                Map.of("Content-type", "application/json"), IP, "en", t3, new byte[0]);
        check("the root part's request: marked, not activity; without the mark, activity",
                !WebSessions.activity(fe) && WebSessions.activity(new ForwardedExchange(plainBack, OutputStream.nullOutputStream())));

        System.out.println("\n== 4. The cookie and the end said ==");
        FakeExchange signIn = request("POST", "/api/passkeys/authenticate", null);
        AuthHandlers.startSession(signIn, AuthStore.adminByUsername("admin").orElseThrow());
        String set = signIn.responseHeaders.getFirst("Set-Cookie");
        // Its attributes printed, never its value: the session's token.
        String shown = set == null ? "none" : set.replaceFirst("=[^;]*", "=<token>");
        check("the session's cookie: HttpOnly, Secure, SameSite=Strict, Path=/, no Max-Age nor Expires (" + shown + ")",
                set != null && set.contains("; HttpOnly") && set.contains("; Secure") && set.contains("; SameSite=Strict")
                        && set.contains("; Path=/") && !set.contains("Max-Age") && !set.contains("Expires"));
        String auth = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/AuthHandlers.java"));
        check("  the only place that sets it, without Max-Age", !auth.contains("Max-Age=3600"));
        FakeExchange noSession = FakeExchange.run(Access.guard(Access.api("account.self"), ex -> {
            throw new IllegalStateException("must not run");
        }), request("GET", "/api/account", "N".repeat(64)));
        check("a request without a session: 401, marked as an ended session (" + noSession.status + ", "
                        + noSession.responseHeaders.getFirst(WebSessions.ENDED_HEADER) + ")",
                noSession.status == 401 && "ended".equals(noSession.responseHeaders.getFirst("X-Panel-Session")));
        String server = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/SSLWebServer.java"));
        int said = count(server, "Responses.jsonError(\"server.common.sessionExpired\")"),
                marks = count(server, "set(WebSessions.ENDED_HEADER, WebSessions.ENDED)");
        check("  the web part's and the root part's 401 for a session they do not find carry it too (" + marks + " of " + said + ")",
                said == 2 && marks == 2);
        check("  and the web part forgets a session the root part says ended",
                server.contains("answer.head().status() == 401 && WebSessions.ENDED.equals(out.getFirst(WebSessions.ENDED_HEADER))) SessionView.forget(token)"));

        System.out.println("\n== 5. \"Stay signed in\" ==");
        String t4 = newSession("admin");
        Session s4 = find(t4);
        s4.lastActivity = Instant.now().minusSeconds(29 * 60);
        FakeExchange stay = FakeExchange.run(Access.guard(Access.api("account.self"), new AuthHandlers.SessionStay()), request("GET", "/api/session", t4));
        check("GET /api/session: 200, the half hour in the answer (" + stay.status + " " + stay.text() + ")",
                stay.status == 200 && stay.json().optBoolean("success") && stay.json().optLong("idle_seconds") == 1800);
        check("  and the session's half hour starts again", s4.lastActivity.isAfter(Instant.now().minusSeconds(5)));
        FakeExchange post = FakeExchange.run(new AuthHandlers.SessionStay(), request("POST", "/api/session", t4));
        check("  POST: 405", post.status == 405);
        Routes.Route route = null;
        for (Routes.Route x : Routes.all()) if (x.path().equals("/api/session")) route = x;
        check("the route: an API, with every role's own account permission", route != null && route.access().kind() == Access.Kind.API
                && "account.self".equals(route.access().readPermission()));
        check("  the closed list lets only GET through", "/api/session".equals(findGate()));

        System.out.println("\n== 6. The warning on every page with the frame ==");
        String framed = Layout.expand("<body>" + Layout.placeholder("home") + "</body>", "en", Set.of(),
                new Layout.Viewer("admin", "superadmin", Set.of("home.view", "account.self")));
        check("a page with the frame: the warning's template, with the half hour",
                framed.contains("id=\"panelSessionTemplate\"") && framed.contains("data-session-seconds=\"1800\"")
                        && framed.contains("id=\"panelSessionStay\"") && framed.contains("id=\"panelSessionLeave\""));
        String signInPage = Layout.expand("<body>" + Layout.LANGUAGE_SWITCH + "</body>", "en", Set.of(), Layout.Viewer.NOBODY);
        check("  the sign-in page: no warning", !signInPage.contains("panelSessionTemplate"));
        check("  panel-session.js in every page's head, after panel.js", headHasSessionScript());

        System.out.println("\n== 7. The pages ==");
        String panel = source("assets/panel.js");
        check("panel.js: panelRepeat, panelLater, panelKeepMark, panelQuietly, and the mark set on a page's own request",
                panel.contains("function panelRepeat(") && panel.contains("function panelLater(") && panel.contains("function panelKeepMark(")
                        && panel.contains("function panelQuietly(") && panel.contains("headers.set('X-Panel-Background', '1')"));
        check("  an ended session goes to the sign-in, which says why",
                panel.contains("res.headers.get('X-Panel-Session') === 'ended'") && panel.contains("location.replace('/index?session=ended')"));
        String warning = source("assets/panel-session.js");
        check("panel-session.js: two minutes before, \"Stay signed in\" is GET /api/session, the end signs out and says idle",
                warning.contains("120 * 1000") && warning.contains("fetch('/api/session'") && warning.contains("'/index?session=idle'")
                        && warning.contains("BroadcastChannel"));
        String signInJs = source("assets/pages/sign-in.js");
        check("the sign-in page says why: idle, ended", signInJs.contains("idle: 'login.sessionIdle'") && signInJs.contains("ended: 'login.sessionEnded'"));
        for (String lang : List.of("en", "it")) {
            JSONObject l = new JSONObject(source("lang/" + lang + ".json"));
            check("  the texts in " + lang, List.of("login.sessionIdle", "login.sessionEnded", "session.idleTitle", "session.idleText", "session.stay")
                    .stream().allMatch(k -> !l.optString(k).isEmpty()) && l.optString("session.idleText").contains("{minutes}")
                    && l.optString("session.idleText").contains("{left}"));
        }
        // Every repeating timer of the pages: through panelRepeat (marked), or one that only counts on the page.
        List<String> plainTimers = new ArrayList<>();
        try (var files = Files.walk(Path.of("src/main/resources/assets"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".js")).sorted().toList()) {
                String name = f.getFileName().toString();
                if (name.equals("panel.js") || name.equals("panel-session.js")) continue;
                String text = Files.readString(f);
                Matcher m = Pattern.compile("setInterval\\(").matcher(text);
                while (m.find()) {
                    int end = text.indexOf('\n', m.start());
                    plainTimers.add(name + ": " + text.substring(m.start(), end < 0 ? text.length() : end).trim());
                }
            }
        }
        check("every repeating timer of the pages goes through panelRepeat, but the deletion's countdown (" + plainTimers + ")",
                plainTimers.equals(List.of("databases.js: setInterval(() => { if (dbWait > 0) dbWait--; round(); }, 1000);")));
        String kafka = source("assets/pages/kafka.js");
        check("  the Kafka page's refreshes (20 s, 45 s, the snapshot's 30 s) are panelRepeat",
                count(kafka, "panelRepeat(") == 3 && !kafka.contains("setInterval("));
        check("  its status, three requests, takes the mark to all three", kafka.contains("const ask = panelKeepMark(apiCall);"));
        String sysApi = source("assets/system-api.js");
        check("  the System pages' queue of slow reads keeps the mark taken when asked", sysApi.contains("const now = panelKeepMark(sysApiNow);"));
        // The jobs followed with an await between their rounds: each round's request is the page's.
        int loops = 0, quiet = 0;
        try (var files = Files.walk(Path.of("src/main/resources/assets"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".js")).toList()) {
                String text = Files.readString(f);
                Matcher m = Pattern.compile("await new Promise\\((?:function \\(r\\) \\{ setTimeout\\(r, 1500\\); \\}|r => setTimeout\\(r, 1500\\))\\);\\n(.*)\\n").matcher(text);
                while (m.find()) {
                    loops++;
                    String next = m.group(1);
                    if (next.contains("panelQuietly(") || next.trim().startsWith("//")) quiet++;
                    else System.out.println("    not marked: " + f.getFileName() + ": " + next.trim());
                }
            }
        }
        // At least 8 (the floor proves the pattern still finds them): FreeBSD's patches followed on their own and the
        // System state went with the "Update the server" card (UPDATES-LIKE-MAIL.md stage 5), whose job waits 3 s.
        check("every job followed every 1.5 s asks the page's own way (" + quiet + " of " + loops + ")", loops >= 8 && quiet == loops);

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int count(String text, String what) {
        int n = 0;
        for (int i = text.indexOf(what); i >= 0; i = text.indexOf(what, i + 1)) n++;
        return n;
    }

    /** The route of RootGate's closed list for /api/session, if it is GET only. */
    static String findGate() throws Exception {
        String gate = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/RootGate.java"));
        return gate.contains("Map.entry(\"/api/session\", GET)") ? "/api/session" : "";
    }

    static boolean headHasSessionScript() throws Exception {
        String pages = Files.readString(Path.of("src/main/java/org/daemoxcp/web/content/Pages.java"));
        int panel = pages.indexOf("Assets.url(\"panel.js\")"), session = pages.indexOf("Assets.url(\"panel-session.js\")");
        return panel > 0 && session > panel;
    }
}
