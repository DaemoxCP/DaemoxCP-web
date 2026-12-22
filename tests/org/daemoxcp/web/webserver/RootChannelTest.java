package org.daemoxcp.web.webserver;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The channel between the two parts of the separated panel (RootChannel, ForwardedExchange; 27/11/2026):
 *
 * <ol>
 *   <li>The request's format there and back; every field with the wrong shape refuses all of it; headers off the list
 *       are dropped; the browser's session token, of its shape or none; an operation carries none. Since stage 6 nothing
 *       about who signed in: the root part keeps the sessions.</li>
 *   <li>The answer's head.</li>
 *   <li>The real socket: 0660, an answer through it, a malformed request refused with a 400; a connection from a user
 *       other than the web part's gets nothing (SO_PEERCRED, as root on the VM).</li>
 *   <li>ForwardedExchange: the headers on the list, the session's cookie with the language, the client's address, an
 *       HTTPS exchange, a 500 when the handler sends nothing, never more than the declared length.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.RootChannelTest
 */
public class RootChannelTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String CSRF = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcd";
    /** A session token as WebSessions makes it: letters and digits. */
    static final String TOKEN = "Tk".repeat(40) + "0123456789";

    /** A request for this route declaring {@code declared} bytes of body and carrying {@code actual}, read with the limit. */
    static String readWith(RootChannel.BodyLimit limit, String route, long declared, int actual) {
        ByteArrayInputStream in = null;
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            java.io.DataOutputStream d = new java.io.DataOutputStream(o);
            byte[] head = new JSONObject().put("route", route).put("method", "POST").put("path", route).put("client_ip", "203.0.113.10")
                    .put("lang", "en").put("session", "").toString().getBytes(StandardCharsets.UTF_8);
            d.write(RootChannel.REQUEST_MAGIC); d.writeInt(head.length); d.write(head); d.writeLong(declared); d.write(new byte[actual]);
            in = new ByteArrayInputStream(o.toByteArray());
            RootChannel.Request r = limit == null ? RootChannel.readRequest(in) : RootChannel.readRequest(in, limit);
            return "accepted " + r.body().length;
        } catch (Exception e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage() + " | unread " + (in == null ? -1 : in.available());
        }
    }

    static RootChannel.Request request(String route, String path, String session, Map<String, String> headers) {
        return new RootChannel.Request(route, "POST", path, "a=1", headers, "203.0.113.10", "it", session,
                "{\"action\":\"x\"}".getBytes(StandardCharsets.UTF_8));
    }

    static RootChannel.Request roundTrip(RootChannel.Request r) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RootChannel.writeRequest(out, r);
        return RootChannel.readRequest(new ByteArrayInputStream(out.toByteArray()));
    }

    /** The request with one field of its JSON head changed, read back: the refusal's message, or "accepted". */
    static String withHead(Function<JSONObject, JSONObject> change) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            RootChannel.writeRequest(out, request("/home", "/home", TOKEN, Map.of()));
            byte[] all = out.toByteArray();
            int headLength = java.nio.ByteBuffer.wrap(all, 4, 4).getInt();
            JSONObject head = change.apply(new JSONObject(new String(all, 8, headLength, StandardCharsets.UTF_8)));
            byte[] h = head.toString().getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream again = new ByteArrayOutputStream();
            java.io.DataOutputStream d = new java.io.DataOutputStream(again);
            d.write(RootChannel.REQUEST_MAGIC);
            d.writeInt(h.length);
            d.write(h);
            d.write(all, 8 + headLength, all.length - 8 - headLength);
            RootChannel.readRequest(new ByteArrayInputStream(again.toByteArray()));
            return "accepted";
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The request's format ==");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-agent", "Mozilla/5.0");
        h.put("Host", "panel.example.net:2096");
        h.put("X-csrf-token", CSRF);
        RootChannel.Request r = roundTrip(request("/files_api", "/files_api", TOKEN, h));
        check("there and back: route, method, path, query, address, language, the session's token, body",
                r.route().equals("/files_api") && r.method().equals("POST") && r.path().equals("/files_api") && "a=1".equals(r.query())
                        && r.clientIp().equals("203.0.113.10") && r.lang().equals("it") && r.session().equals(TOKEN)
                        && new String(r.body(), StandardCharsets.UTF_8).equals("{\"action\":\"x\"}"));
        check("  nothing about who signed in: an administrator's name, a confirmation, a CSRF token in the head are not read",
                roundTripWithHead(o -> o.put("admin", "Admin").put("confirmed_at", 1795700000000L).put("csrf", CSRF)));
        check("  the headers on the list", "Mozilla/5.0".equals(r.headers().get("User-agent")) && "panel.example.net:2096".equals(r.headers().get("Host"))
                && CSRF.equals(r.headers().get("X-csrf-token")));
        check("headers off the list dropped: Cookie, Authorization, CF-Connecting-IP never reach the root part",
                "accepted".equals(withHead(o -> { o.getJSONObject("headers").put("Cookie", "Web_Java=secret").put("Authorization", "x")
                        .put("Cf-connecting-ip", "198.51.100.1"); return o; }))
                        && roundTripWithHeader("Cookie").isEmpty());
        check("a route with .. refused", withHead(o -> o.put("route", "/files_api/..")).contains("bad route"));
        check("a path with ../ or %2e refused", withHead(o -> o.put("path", "/files_api/../config")).contains("bad path")
                && withHead(o -> o.put("path", "/files_api/%2e%2e/x")).contains("bad path"));
        check("a method that is not HTTP refused", withHead(o -> o.put("method", "TRACE")).contains("bad method"));
        check("a query with a space or a control character refused", withHead(o -> o.put("query", "a=1 2")).contains("bad query")
                && withHead(o -> o.put("query", "a=\n")).contains("bad query"));
        check("a client address that is not one refused", withHead(o -> o.put("client_ip", "203.0.113.10;rm")).contains("bad client ip"));
        check("a language that is not two letters refused", withHead(o -> o.put("lang", "ita")).contains("bad language"));
        check("no session (the sign-in): accepted", "accepted".equals(withHead(o -> o.put("session", ""))));
        check("  a token with a quote, a space, a slash, or too short refused", withHead(o -> o.put("session", TOKEN + "'")).contains("bad session")
                && withHead(o -> o.put("session", TOKEN.substring(0, 20) + " x")).contains("bad session")
                && withHead(o -> o.put("session", TOKEN + "/")).contains("bad session") && withHead(o -> o.put("session", "abc")).contains("bad session"));
        check("a header with a line break refused", withHead(o -> { o.getJSONObject("headers").put("User-agent", "a\r\nX: y"); return o; }).contains("bad header"));
        check("an operation carries no session", withHead(o -> o.put("route", "/op/session")).contains("an operation carries no session"));
        check("  an operation without one: accepted", "accepted".equals(withHead(o -> o.put("route", "/op/session").put("session", ""))));
        check("the web part's audit and sign-in log are no operations any more (stage 6): they are the root part's",
                !RootChannel.OPERATIONS.contains("/op/audit") && !RootChannel.OPERATIONS.contains("/op/auth-log"));
        check("not a panel request (another magic)", throwsOn(() -> RootChannel.readRequest(new ByteArrayInputStream("GET / HTTP/1.1\r\n".getBytes()))));
        check("a body over the limit refused before it is read", throwsOn(() -> {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            java.io.DataOutputStream d = new java.io.DataOutputStream(o);
            byte[] head = "{}".getBytes();
            d.write(RootChannel.REQUEST_MAGIC); d.writeInt(head.length); d.write(head); d.writeLong(RootChannel.MAX_BODY + 1);
            RootChannel.readRequest(new ByteArrayInputStream(o.toByteArray()));
        }));

        System.out.println("\n== 1b. Each route's own limit (security review 01/12/2026, F57) ==");
        RootChannel.BodyLimit signInSmall = route -> route.startsWith("/api/login/") ? RootChannel.PUBLIC_MAX_BODY : RootChannel.MAX_BODY;
        String over = readWith(signInSmall, "/api/login/code/request", 1_000_000, 1_000_000);
        check("a sign-in's body over its limit refused from the head alone, not a byte of it read (" + over + ")",
                over.startsWith("IllegalArgumentException") && over.contains("bad body length") && over.endsWith("| unread 1000000"));
        check("  one byte over refused too", readWith(signInSmall, "/api/login/code/request", RootChannel.PUBLIC_MAX_BODY + 1, 0)
                .startsWith("IllegalArgumentException"));
        check("  exactly at its limit: accepted", readWith(signInSmall, "/api/login/code/request", RootChannel.PUBLIC_MAX_BODY,
                (int) RootChannel.PUBLIC_MAX_BODY).equals("accepted " + RootChannel.PUBLIC_MAX_BODY));
        check("a route with a session keeps the large limit (1 MB accepted)", readWith(signInSmall, "/files_api", 1_000_000, 1_000_000)
                .equals("accepted 1000000"));
        check("  a limit over MAX_BODY never raises it", readWith(route -> Long.MAX_VALUE, "/files_api", RootChannel.MAX_BODY + 1, 0)
                .startsWith("IllegalArgumentException"));
        check("without a limit of its own (the work part's channel): MAX_BODY as before",
                readWith(null, "/api/login/code/request", 1_000_000, 1_000_000).equals("accepted 1000000"));
        check("PUBLIC_MAX_BODY is a few KB, MAX_BODY 16 MB", RootChannel.PUBLIC_MAX_BODY == 32 * 1024 && RootChannel.MAX_BODY == 16L * 1024 * 1024);

        System.out.println("\n== 2. The answer's head ==");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RootChannel.writeResponseHead(out, 200, 5, List.<String[]>of(new String[]{"Content-Type", "application/json"}));
        RootChannel.ResponseHead head = RootChannel.readResponseHead(new ByteArrayInputStream(out.toByteArray()));
        check("status, length, headers", head.status() == 200 && head.length() == 5 && head.headers().size() == 1);
        ByteArrayOutputStream bad = new ByteArrayOutputStream();
        RootChannel.writeResponseHead(bad, 999, 0, List.of());
        check("  a status that is not one refused by the web part", throwsOn(() -> RootChannel.readResponseHead(new ByteArrayInputStream(bad.toByteArray()))));

        exchange();
        socket();
        stuck();

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /**
     * A root part that is stuck, not gone: its socket still accepts, it never answers (as with SIGSTOP, measured on the VM
     * on 27/11/2026, when it held every request of the web part). The operation gives up at its deadline; the web part's
     * configuration keeps the last values and is refreshed beside the requests.
     */
    static void stuck() throws Exception {
        System.out.println("\n== 5. A root part that is stuck ==");
        Path dir = Files.createTempDirectory("root-stuck");
        Path sock = dir.resolve("root.sock");
        java.util.concurrent.atomic.AtomicBoolean stuck = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicReference<String> cookie = new java.util.concurrent.atomic.AtomicReference<>("First_Cookie");
        RootChannel ch = RootChannel.open(sock, null, null, (req, ex) -> {
            while (stuck.get()) {
                try { Thread.sleep(50); } catch (InterruptedException e) { return; }
            }
            byte[] b = new JSONObject().put("cookie_name", cookie.get()).toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        long savedSeconds = RootChannel.operationSeconds;
        RootChannel.operationSeconds = 1;
        try {
            stuck.set(true);
            long t0 = System.nanoTime();
            String why = "";
            try {
                RootChannel.operation(sock, "/op/web-config", null);
            } catch (java.io.IOException e) {
                why = e.getMessage();
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            check("an operation gives up at its deadline (" + ms + " ms, " + why + ")", why.contains("no answer within 1 seconds") && ms >= 900 && ms < 3000);

            stuck.set(false);
            WebConfig.FromRootPart config = new WebConfig.FromRootPart(sock, 200);
            check("the web part's configuration: the root part's values", "First_Cookie".equals(config.get().optString("cookie_name")));
            stuck.set(true);
            cookie.set("Second_Cookie");
            Thread.sleep(300);
            t0 = System.nanoTime();
            JSONObject a = config.get();
            JSONObject b = config.get();
            ms = (System.nanoTime() - t0) / 1_000_000;
            check("  the root part stuck: the requests get the last values at once (" + ms + " ms), the refresh waits beside them",
                    "First_Cookie".equals(a.optString("cookie_name")) && "First_Cookie".equals(b.optString("cookie_name")) && ms < 200);
            Thread.sleep(1500);
            check("  past the deadline: still the last values", "First_Cookie".equals(config.get().optString("cookie_name")));
            stuck.set(false);
            Thread.sleep(300);
            config.get();
            String now = "";
            for (int i = 0; i < 40 && !"Second_Cookie".equals(now); i++) {
                Thread.sleep(50);
                now = config.get().optString("cookie_name");
            }
            check("  the root part answers again: its new values", "Second_Cookie".equals(now));

            stuck.set(true);
            WebConfig.FromRootPart first = new WebConfig.FromRootPart(sock, 200);
            t0 = System.nanoTime();
            JSONObject none = first.get();
            ms = (System.nanoTime() - t0) / 1_000_000;
            check("no values yet and the root part stuck: waited for up to the deadline, then none (" + ms + " ms)",
                    none.isEmpty() && ms >= 900 && ms < 3000);
            Thread.sleep(300);
            t0 = System.nanoTime();
            first.get();
            first.get();
            ms = (System.nanoTime() - t0) / 1_000_000;
            check("  the next requests do not wait again: asked beside them (" + ms + " ms)", ms < 200);
        } finally {
            stuck.set(false);
            RootChannel.operationSeconds = savedSeconds;
            ch.close();
            Files.deleteIfExists(dir);
        }
    }

    static Map<String, String> roundTripWithHeader(String name) throws Exception {
        Map<String, String> h = new LinkedHashMap<>();
        h.put(name, "x");
        Map<String, String> back = roundTrip(request("/home", "/home", TOKEN, h)).headers();
        return back;
    }

    /** True if the request, with these fields added to its head, reads back the same as without them. */
    static boolean roundTripWithHead(Function<JSONObject, JSONObject> change) {
        return "accepted".equals(withHead(change));
    }

    interface Action { void run() throws Exception; }

    static boolean throwsOn(Action a) {
        try {
            a.run();
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    static void exchange() throws Exception {
        System.out.println("\n== 4. ForwardedExchange ==");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-agent", "Mozilla/5.0");
        h.put("Host", "panel.example.net:2096");
        RootChannel.Request r = request("/files_api", "/files_api", TOKEN, h);
        ByteArrayOutputStream sock = new ByteArrayOutputStream();
        ForwardedExchange ex = new ForwardedExchange(r, sock);
        ex.sessionCookie("Web_Java", TOKEN);
        check("an HTTPS exchange: the passkeys' origin is https://", ex instanceof com.sun.net.httpserver.HttpsExchange
                && org.daemoxcp.web.security.PasskeyService.origin(ex instanceof com.sun.net.httpserver.HttpsExchange, "panel.example.net:2096")
                        .equals("https://panel.example.net:2096"));
        check("the client's address as the web part saw it", ex.getRemoteAddress().getAddress().getHostAddress().equals("203.0.113.10"));
        String cookie = ex.getRequestHeaders().getFirst("Cookie");
        check("the cookie: the browser's session token, checked by the root part, and the language the web part chose",
                ("Web_Java=" + TOKEN + "; __Host-lang=it").equals(cookie));
        ForwardedExchange anonymous = new ForwardedExchange(request("/api/login/code/request", "/api/login/code/request", "", h), new ByteArrayOutputStream());
        anonymous.sessionCookie("Web_Java", "");
        check("  the sign-in, with no session: the language alone", "__Host-lang=it".equals(anonymous.getRequestHeaders().getFirst("Cookie")));
        check("  the language read from it as on the port", "it".equals(org.daemoxcp.web.i18n.I18n.languageOf(ex, null)));
        check("the headers on the list, and the body's length", "Mozilla/5.0".equals(ex.getRequestHeaders().getFirst("User-Agent"))
                && String.valueOf(r.body().length).equals(ex.getRequestHeaders().getFirst("Content-Length")));
        check("a Host check of the root part trusts the web part's (it compared the name, with the Cloudflare address it saw)",
                HostCheck.check_host(ex));
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, 2);
        try (OutputStream os = ex.getResponseBody()) { os.write("ok".getBytes()); }
        RootChannel.ResponseHead head = RootChannel.readResponseHead(new ByteArrayInputStream(sock.toByteArray()));
        check("the answer's head as the handler sent it", head.status() == 200 && head.length() == 2);
        ByteArrayOutputStream sock2 = new ByteArrayOutputStream();
        ForwardedExchange ex2 = new ForwardedExchange(r, sock2);
        ex2.sendResponseHeaders(200, 1);
        check("  never more than the declared length", throwsOn(() -> ex2.getResponseBody().write("too long".getBytes())));
        ByteArrayOutputStream sock3 = new ByteArrayOutputStream();
        ForwardedExchange ex3 = new ForwardedExchange(r, sock3);
        ex3.finish();
        check("a handler that sent nothing: a 500 goes back", RootChannel.readResponseHead(new ByteArrayInputStream(sock3.toByteArray())).status() == 500);
        check("a client address that is not an address: refused", throwsOn(() -> new ForwardedExchange(new RootChannel.Request("/home", "GET", "/home", null,
                Map.of(), "::::::::1:::", "it", TOKEN, null), new ByteArrayOutputStream())));
    }

    static void socket() throws Exception {
        System.out.println("\n== 3. The real socket ==");
        Path dir = Files.createTempDirectory("root-channel");
        Path sock = dir.resolve("root.sock");
        RootChannel.Request[] seen = {null};
        RootChannel ch = RootChannel.open(sock, null, null, (req, ex) -> {
            seen[0] = req;
            byte[] b = new JSONObject().put("echo", req.path()).toString().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        try {
            check("the socket 0660", PosixFilePermissions.toString(Files.getPosixFilePermissions(sock)).equals("rw-rw----"));
            try (RootChannel.Exchange a = RootChannel.send(sock, request("/home", "/home", TOKEN, Map.of()))) {
                String body = new String(a.body().readAllBytes(), StandardCharsets.UTF_8);
                check("an answer through it", a.head().status() == 200 && body.contains("\"echo\":\"/home\"") && seen[0] != null && TOKEN.equals(seen[0].session()));
            }
            try (java.nio.channels.SocketChannel c = java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
                c.connect(java.net.UnixDomainSocketAddress.of(sock));
                java.io.OutputStream o = java.nio.channels.Channels.newOutputStream(c);
                java.io.DataOutputStream d = new java.io.DataOutputStream(o);
                byte[] head = new JSONObject().put("route", "/home/../x").toString().getBytes();
                d.write(RootChannel.REQUEST_MAGIC); d.writeInt(head.length); d.write(head); d.writeLong(0); d.flush();
                RootChannel.ResponseHead rh = RootChannel.readResponseHead(java.nio.channels.Channels.newInputStream(c));
                check("a malformed request: 400, the handler never called", rh.status() == 400);
            }
            // Security review 01/12/2026, F57: an error that is not an IOException (no memory for a connection's thread)
            // ended the accept loop, and the root part answered nobody any more. Each try waits 3 seconds at most.
            java.util.function.Consumer<Runnable> real = RootChannel.starter;
            java.util.concurrent.atomic.AtomicInteger toFail = new java.util.concurrent.atomic.AtomicInteger(1);
            RootChannel.starter = run -> {
                if (toFail.getAndDecrement() > 0) throw new OutOfMemoryError("planted by RootChannelTest: no thread");
                real.accept(run);
            };
            try {
                long t0 = System.nanoTime();
                boolean refused = throwsOn(() -> RootChannel.operation(sock, "/op/session", null, 3));
                long ms = (System.nanoTime() - t0) / 1_000_000;
                check("a connection whose thread cannot start: closed at once, not left waiting (" + ms + " ms)", refused && ms < 2000);
                JSONObject next = null;
                try { next = RootChannel.operation(sock, "/op/session", null, 3); } catch (java.io.IOException e) { next = null; }
                check("  the next one is served: the accept loop went on", next != null && "/op/session".equals(next.optString("echo")));
            } finally {
                RootChannel.starter = real;
            }
        } finally {
            ch.close();
        }
        check("closed: the socket removed", !Files.exists(sock));
        if ("root".equals(System.getProperty("user.name"))) {
            RootChannel only = RootChannel.open(sock, null, "nobody", (req, ex) -> ex.sendResponseHeaders(200, -1));
            try {
                check("a connection from another user than the web part's gets nothing (SO_PEERCRED)",
                        throwsOn(() -> RootChannel.send(sock, request("/home", "/home", TOKEN, Map.of())).close()));
            } finally {
                only.close();
            }
        } else {
            System.out.println("  SKIPPED the other user's connection: run as root on the VM");
        }
        Files.deleteIfExists(dir);
    }
}
