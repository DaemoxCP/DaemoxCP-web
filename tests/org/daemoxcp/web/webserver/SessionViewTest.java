package org.daemoxcp.web.webserver;

import org.daemoxcp.web.system.FakeExchange;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * The web part's view of the sessions, which are the root part's since stage 6 of PRIVILEGE-SEPARATION.md (27/11/2026):
 *
 * <ol>
 *   <li>the root part's answer becomes the same session in the web part; a refusal is no session;</li>
 *   <li>an answer is used again for a moment, then asked again beside the request; with the root part stuck, a session
 *       it confirmed a little earlier still gets the pages; beyond that, none; a logout forgets it at once; another
 *       browser with the same token is asked again; after a change the root part made (the language) the next page asks
 *       at once, even when the change came while a question was on its way, and with the root part stuck then the
 *       answer of before stands in;</li>
 *   <li>only the session's and the language's cookies come back from the root part, and only on the sign-in, the logout
 *       and the language;</li>
 *   <li>in the web part the sign-in's database does not open;</li>
 *   <li>on the JDK's real HTTP server, two requests to the same route with two sessions each get their own: an
 *       exchange's attributes are its route's, shared (found in Chrome on 27/11/2026: the first session's token stayed
 *       in /home for everyone).</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.webserver.SessionViewTest)
 */
public class SessionViewTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String TOKEN = "Tk".repeat(40) + "0123456789";

    /** The language the root part says the administrator chose. */
    static final java.util.concurrent.atomic.AtomicReference<String> LANGUAGE = new java.util.concurrent.atomic.AtomicReference<>("en");

    static JSONObject valid(String admin) {
        return new JSONObject().put("valid", true).put("admin", admin).put("role", "superadmin")
                .put("permissions", new JSONArray(List.of("home.view", "account.self"))).put("csrf", "Csrf-0123456789abcdefghij")
                .put("language", LANGUAGE.get()).put("confirmed", false);
    }

    /**
     * The web part's check of a request it forwards, with the session's cookie and this browser: the same session, its
     * activity left to the root part (SessionView.gate). The remembering below is measured on it.
     */
    static SessionView.Info page(String userAgent) {
        FakeExchange ex = new FakeExchange("GET", "/api/account", null);
        ex.requestHeaders.set("User-Agent", userAgent);
        ex.requestHeaders.add("Cookie", "Web_View=" + TOKEN);
        return SessionView.gate(ex);
    }

    /** A change marked, then a logout: nothing remembered, nothing marked; the next page asks once, then remembers. */
    static boolean forgetsBoth(AtomicInteger asked) {
        SessionView.changed(TOKEN);
        SessionView.forget(TOKEN);
        int before = asked.get();
        boolean once = page(FakeExchange.UA) != null && asked.get() == before + 1;
        return once && page(FakeExchange.UA) != null && asked.get() == before + 1;
    }

    public static void main(String[] args) throws Exception {
        WebConfig.useSource(() -> new JSONObject().put("cookie_name", "Web_View").put("panel_host", "panel.example.net").put("panel_port", "2096"));
        long savedFresh = SessionView.freshMs, savedStale = SessionView.staleMs;
        SessionView.freshMs = 300;
        SessionView.staleMs = 1500;
        AtomicInteger asked = new AtomicInteger();
        AtomicBoolean stuck = new AtomicBoolean(false);
        AtomicBoolean refuse = new AtomicBoolean(false);
        // A question on its way: the root part reads the session, then waits before it answers.
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch[]> hold = new java.util.concurrent.atomic.AtomicReference<>();
        Function<SessionView.Query, JSONObject> root = q -> {
            asked.incrementAndGet();
            if (stuck.get()) throw new IllegalStateException("no answer within 3 seconds");
            java.util.concurrent.CountDownLatch[] h = hold.getAndSet(null);
            if (h != null) {
                JSONObject read = valid("Admin");
                h[0].countDown();
                try { h[1].await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return read;
            }
            if (refuse.get() || !q.token().equals(TOKEN)) return new JSONObject().put("valid", false);
            return q.userAgent().equals("Other/1.0") ? new JSONObject().put("valid", false) : valid("Admin");
        };
        // Security review 01/12/2026, F2/F12: whether the sign-in is recent crosses from the root part to the web part.
        for (boolean recent : new boolean[] { true, false }) {
            SessionView.Info sent = new SessionView.Info("t", "Admin", "admin", java.util.Set.of("home.view"), "c", "en", false, recent);
            SessionView.Info got = SessionView.Info.fromJson("t", sent.json());
            check("a sign-in " + (recent ? "just made" : "older") + " stays so across the two parts", got != null && got.fresh() == recent && !got.confirmed());
        }
        SessionView.remote = root;
        try {
            System.out.println("== 1. The root part's answer ==");
            SessionView.Info i = page(FakeExchange.UA);
            check("the session as the root part says it: who, the role, the permissions, the CSRF token, the language",
                    i != null && "Admin".equals(i.admin()) && i.may("home.view") && !i.may("system.manage")
                            && "Csrf-0123456789abcdefghij".equals(i.csrf()) && "en".equals(i.language()) && !i.confirmed() && asked.get() == 1);
            FakeExchange ex = new FakeExchange("GET", "/api/account", null);
            ex.requestHeaders.add("Cookie", "Web_View=" + TOKEN);
            SessionView.gate(ex);
            SessionView.gate(ex);
            check("  read once per request", asked.get() == 1);
            check("no cookie: no session, nothing asked", SessionView.of(new FakeExchange("GET", "/home", null)) == null && asked.get() == 1);

            System.out.println("\n== 2. Remembered for a moment ==");
            check("asked again at once: the same answer, the root part not asked", page(FakeExchange.UA) != null && asked.get() == 1);
            Thread.sleep(400);
            long t0 = System.nanoTime();
            SessionView.Info later = page(FakeExchange.UA);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            for (int n = 0; n < 40 && asked.get() < 2; n++) Thread.sleep(25);
            check("a little later: the answer of a moment ago at once (" + ms + " ms), the root part asked beside it", later != null && ms < 100 && asked.get() == 2);
            stuck.set(true);
            Thread.sleep(400);
            t0 = System.nanoTime();
            SessionView.Info whileStuck = page(FakeExchange.UA);
            ms = (System.nanoTime() - t0) / 1_000_000;
            check("the root part stuck: a session it confirmed a little earlier still gets the pages (" + ms + " ms)", whileStuck != null && ms < 100);
            Thread.sleep(1600);
            check("  beyond that, and still stuck: no session", page(FakeExchange.UA) == null);
            stuck.set(false);
            check("  the root part answers again: the session", page(FakeExchange.UA) != null);
            int before = asked.get();
            SessionView.forget(TOKEN);
            check("a logout forgets it: the next page asks again", page(FakeExchange.UA) != null && asked.get() == before + 1);
            refuse.set(true);
            SessionView.forget(TOKEN);
            check("the root part says no: no session, and nothing remembered", page(FakeExchange.UA) == null);
            refuse.set(false);
            before = asked.get();
            check("  asked again next time", page(FakeExchange.UA) != null && asked.get() == before + 1);
            check("the same token from another browser: asked again, and the root part says no", page("Other/1.0") == null && asked.get() == before + 2);

            // 21/12/2026: the language chosen showed one page late (the language button's reload kept the old one).
            SessionView.forget(TOKEN);
            LANGUAGE.set("en");
            check("the language as the root part says it (en)", "en".equals(page(FakeExchange.UA).language()));
            LANGUAGE.set("it");
            before = asked.get();
            check("  changed at the root part, nothing marked: the answer of a moment ago (en), not asked",
                    "en".equals(page(FakeExchange.UA).language()) && asked.get() == before);
            SessionView.changed(TOKEN);
            SessionView.Info afterChange = page(FakeExchange.UA);
            check("a change marked: the next page asks at once and has it (" + (afterChange == null ? null : afterChange.language()) + ")",
                    afterChange != null && "it".equals(afterChange.language()) && asked.get() == before + 1);
            check("  then remembered as before, not asked again", "it".equals(page(FakeExchange.UA).language()) && asked.get() == before + 1);
            SessionView.changed(TOKEN);
            stuck.set(true);
            SessionView.Info silent = page(FakeExchange.UA);
            stuck.set(false);
            check("a change marked and the root part stuck: the answer of before stands in", silent != null && "it".equals(silent.language()));
            check("  the root part answers again: asked at once", "it".equals(page(FakeExchange.UA).language()) && asked.get() == before + 3);
            // The change arrives while a question is on its way: its answer is from before the change, and stays old.
            SessionView.changed(TOKEN);
            java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1), go = new java.util.concurrent.CountDownLatch(1);
            hold.set(new java.util.concurrent.CountDownLatch[] { read, go });
            java.util.concurrent.atomic.AtomicReference<SessionView.Info> onItsWay = new java.util.concurrent.atomic.AtomicReference<>();
            Thread asking = Thread.ofVirtual().start(() -> onItsWay.set(page(FakeExchange.UA)));
            boolean wasRead = read.await(3, java.util.concurrent.TimeUnit.SECONDS);
            LANGUAGE.set("en");
            SessionView.changed(TOKEN);
            go.countDown();
            asking.join(3000);
            SessionView.Info afterRace = page(FakeExchange.UA);
            check("a change while a question is on its way: that answer is old (" + (onItsWay.get() == null ? null : onItsWay.get().language())
                    + "), the next page asks again and has the new one (" + (afterRace == null ? null : afterRace.language()) + ")",
                    wasRead && onItsWay.get() != null && "it".equals(onItsWay.get().language()) && afterRace != null && "en".equals(afterRace.language()));
            before = asked.get();
            check("  then remembered as before", "en".equals(page(FakeExchange.UA).language()) && asked.get() == before);
            check("a logout after a change: forgotten, the next page asks", forgetsBoth(asked));

            System.out.println("\n== 3. The cookies the root part may set ==");
            check("the session's cookie on the sign-in, the logout; the language's on the language",
                    SSLWebServer.cookieFromRoot("/api/passkeys/authenticate", "Web_View=" + TOKEN + "; Path=/; HttpOnly; SameSite=Strict; Secure; Max-Age=3600")
                            && SSLWebServer.cookieFromRoot("/api/login/code/verify", "Web_View=x; Max-Age=3600")
                            && SSLWebServer.cookieFromRoot("/logout", "Web_View=x; Max-Age=0")
                            && SSLWebServer.cookieFromRoot("/api/language", org.daemoxcp.web.i18n.I18n.cookieHeader("en")));
            check("  any other cookie, or on any other route: dropped",
                    !SSLWebServer.cookieFromRoot("/api/passkeys/authenticate", "Other=1; Path=/")
                            && !SSLWebServer.cookieFromRoot("/stats", "Web_View=x; Path=/")
                            && !SSLWebServer.cookieFromRoot("/api/admins", "Web_View=x; Path=/")
                            && !SSLWebServer.cookieFromRoot("/api/language", "no equals sign"));
            check("the routes that may set one: the sign-in's that end it, the logout, the language", SSLWebServer.SETS_COOKIES.equals(Set.of(
                    "/api/passkeys/authenticate", "/api/login/code/verify", "/api/login/console/verify", "/logout", "/api/language")));

            System.out.println("\n== 4. No sign-in database in the web part ==");
            boolean saved = org.daemoxcp.web.security.AuthDatabase.webPart;
            org.daemoxcp.web.security.AuthDatabase.webPart = true;
            String why = "";
            try {
                org.daemoxcp.web.security.AuthDatabase.connection();
            } catch (IllegalStateException e) {
                why = e.getMessage();
            } finally {
                org.daemoxcp.web.security.AuthDatabase.webPart = saved;
            }
            check("opening it is refused, and says why (" + why + ")", why.contains("the root part signs in"));

            System.out.println("\n== 5. One request, one session, on the JDK's real server ==");
            String tokenA = "A".repeat(64), tokenB = "B".repeat(64);
            SessionView.remote = q -> q.token().equals(tokenA) ? valid("Anna") : q.token().equals(tokenB) ? valid("Bruno") : new JSONObject().put("valid", false);
            SessionView.forgetAll();
            com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/home", exchange -> {
                SessionView.Info s1 = SessionView.of(exchange);
                byte[] b = (s1 == null ? "none" : s1.admin()).getBytes();
                exchange.sendResponseHeaders(200, b.length);
                try (java.io.OutputStream os = exchange.getResponseBody()) { os.write(b); }
            });
            server.start();
            try {
                java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
                java.util.function.Function<String, String> as = token -> {
                    try {
                        java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                                "http://127.0.0.1:" + server.getAddress().getPort() + "/home")).header("User-Agent", FakeExchange.UA);
                        if (token != null) b.header("Cookie", "Web_View=" + token);
                        return client.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString()).body();
                    } catch (Exception e) {
                        return e.toString();
                    }
                };
                List<String> seen = List.of(as.apply(tokenA), as.apply(tokenB), as.apply(null), as.apply(tokenA));
                check("Anna's session, then Bruno's, then none, then Anna's again: each request its own (" + seen + ")",
                        seen.equals(List.of("Anna", "Bruno", "none", "Anna")));
            } finally {
                server.stop(0);
            }
        } finally {
            SessionView.remote = null;
            SessionView.forgetAll();
            SessionView.freshMs = savedFresh;
            SessionView.staleMs = savedStale;
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
