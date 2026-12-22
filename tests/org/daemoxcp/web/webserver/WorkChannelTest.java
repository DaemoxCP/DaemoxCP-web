package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpHandler;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The channel between the root part and the work part (WorkChannel, ForwardedSessions; ROOT-REDUCTION.md stage 1,
 * 29/11/2026), on a real unix socket:
 *
 * <ol>
 *   <li>A work route forwarded with who signed in: the handler sees the administrator, the role, the permissions, the
 *       language, the body; the handlers' own checks (ForwardedSessions) answer from it; the browser's session token
 *       never reaches the work part; the answer comes back whole, status, headers and a stream.</li>
 *   <li>Refused: a request without an administrator, a route the work part does not serve, a request in root.sock's
 *       format, a CSRF token that is not the session's; outside a request every check says no, and making or changing a
 *       session throws.</li>
 *   <li>The internal calls: an answer, an unknown name, a call that fails (500, its message not sent), a name outside
 *       the shape.</li>
 *   <li>The socket is 0600; a connection from a user other than root gets nothing (SO_PEERCRED, as root on the VM: run
 *       with a peer user that is not the test's own).</li>
 *   <li>The page's reason without paths (r19).</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.WorkChannelTest
 */
public class WorkChannelTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String CSRF = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcd";
    static final String TOKEN = "Tk".repeat(40) + "0123456789";
    /** A request token of the root operations (WorkOps): 64 hex characters. */
    static final String TOKEN_OPS = "ab".repeat(32);

    static SessionView.Info admin() {
        return new SessionView.Info(TOKEN, "owner", "admin", Set.of("sites.view", "sites.manage"), CSRF, "it", true, false);
    }

    static RootChannel.Request request(String route, String body) {
        return new RootChannel.Request(route, "POST", route, "x=1", Map.of("Content-type", "application/json", "User-agent", "Test"),
                "203.0.113.10", "it", TOKEN, body.getBytes(StandardCharsets.UTF_8));
    }

    /** What the root part's exchange to the web part carried: the head and the body, read back. */
    record Answer(RootChannel.ResponseHead head, String body) {}

    static Answer forward(Path socket, RootChannel.Request r, SessionView.Info who) throws IOException {
        ByteArrayOutputStream toWeb = new ByteArrayOutputStream();
        ForwardedExchange to = new ForwardedExchange(r, toWeb);
        WorkChannel.forward(socket, null, r, who, TOKEN_OPS, to);
        to.finish();
        InputStream in = new ByteArrayInputStream(toWeb.toByteArray());
        RootChannel.ResponseHead head = RootChannel.readResponseHead(in);
        return new Answer(head, new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        // As in the work part: no panel's database, the configuration's defaults.
        WebConfig.useSource(JSONObject::new);
        Path dir = Files.createTempDirectory("work-channel-test");
        Path socket = dir.resolve("work.sock");
        ForwardedSessions sessions = new ForwardedSessions();
        AtomicReference<String> seenCookie = new AtomicReference<>();
        AtomicReference<String> seenSession = new AtomicReference<>();
        AtomicReference<String> seenOpsToken = new AtomicReference<>();
        AtomicReference<String> seenHandle = new AtomicReference<>();

        HttpHandler echo = exchange -> {
            SessionView.Info who = SessionView.of(exchange);
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JSONObject req = new JSONObject(body);
            seenCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            seenSession.set(((ForwardedExchange) exchange).request().session());
            seenOpsToken.set(org.daemoxcp.web.system.WorkOps.currentToken());
            seenHandle.set(SessionCookie.token(exchange));
            JSONObject out = new JSONObject()
                    .put("admin", who == null ? "" : who.admin()).put("role", who == null ? "" : who.role())
                    .put("may", who != null && who.may("sites.manage")).put("confirmed", who != null && who.confirmed())
                    .put("session", sessions.checkExistingSession(SessionCookie.token(exchange), "Test", "203.0.113.10"))
                    .put("csrf", sessions.validateCsrfToken(null, req.optString("csrf_token", "")))
                    .put("user", String.valueOf(sessions.getUsername(null)))
                    .put("lang", org.daemoxcp.web.i18n.I18n.current())
                    .put("method", exchange.getRequestMethod()).put("query", exchange.getRequestURI().getQuery());
            byte[] b = out.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("X-Work", "yes");
            exchange.sendResponseHeaders(201, b.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(b); }
        };
        HttpHandler stream = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                for (int i = 0; i < 3; i++) { os.write(("data: " + i + "\n\n").getBytes(StandardCharsets.UTF_8)); os.flush(); }
            }
        };
        Map<String, WorkChannel.Internal> internal = Map.of(
                "ping", a -> new JSONObject().put("user", "tester").put("echo", a.optString("x")),
                "broken", a -> { throw new IllegalStateException("secret detail /root/x"); });

        WorkChannel w = WorkChannel.open(socket, null, Map.of("/cloudflare_api", echo, "/stream", stream), internal);
        try {
            System.out.println("== 1. A work route with who signed in ==");
            Answer a = forward(socket, request("/cloudflare_api", "{\"csrf_token\":\"" + CSRF + "\"}"), admin());
            JSONObject j = new JSONObject(a.body());
            // Its type comes back; a header of its own does not (security review F35: WorkAnswerTest).
            check("status and type come back (201, application/json), a header of the work part's own does not (X-Work)",
                    a.head().status() == 201
                    && a.head().headers().stream().anyMatch(h -> h[0].equalsIgnoreCase("Content-Type") && h[1].equals("application/json"))
                    && a.head().headers().stream().noneMatch(h -> h[0].equalsIgnoreCase("X-Work")));
            check("the handler sees the administrator, role, permission, confirmation", j.getString("admin").equals("owner")
                    && j.getString("role").equals("admin") && j.getBoolean("may") && j.getBoolean("confirmed"));
            check("its session check answers yes, from what root sent", j.getBoolean("session") && j.getString("user").equals("owner"));
            check("the CSRF token in the body is the session's: accepted", j.getBoolean("csrf"));
            check("method, query and language as sent", j.getString("method").equals("POST") && j.getString("query").equals("x=1")
                    && j.getString("lang").equals("it"));
            check("the browser's session token never reaches the work part (cookie " + seenCookie.get() + ", session '"
                    + seenSession.get() + "')", seenCookie.get() != null && !seenCookie.get().contains(TOKEN) && "".equals(seenSession.get()));

            check("the request token of the root operations is this thread's while the handler runs", TOKEN_OPS.equals(seenOpsToken.get()));
            check("the session's handle is the SHA-256 of its token, the cookie the handlers read (" + seenHandle.get() + ")",
                    WorkChannel.handleOf(TOKEN).equals(seenHandle.get()) && seenHandle.get().matches("[0-9a-f]{64}")
                    && !seenHandle.get().contains(TOKEN));
            check("  and after the request no token is left on the thread", org.daemoxcp.web.system.WorkOps.currentToken() == null);
            Answer bad = forward(socket, request("/cloudflare_api", "{\"csrf_token\":\"" + CSRF.replace('A', 'B') + "\"}"), admin());
            check("another CSRF token: refused by the handler's own check", !new JSONObject(bad.body()).getBoolean("csrf"));

            Answer s = forward(socket, request("/stream", "{}"), admin());
            check("a stream comes back whole (" + s.body().replace("\n", "|") + ")", s.head().status() == 200
                    && s.body().equals("data: 0\n\ndata: 1\n\ndata: 2\n\n"));

            System.out.println("\n== 2. Refused ==");
            Answer none = forward(socket, request("/cloudflare_api", "{}"), null);
            check("no administrator: 404, the handler not run", none.head().status() == 404 && !none.body().contains("owner"));
            Answer other = forward(socket, request("/system_api", "{}"), admin());
            check("a route the work part does not serve: 404", other.head().status() == 404);
            check("a request in root.sock's format: 400", rawStatus(socket, true) == 400);
            check("outside a request: no session, no CSRF, no user", !sessions.checkExistingSession(TOKEN, "Test", "203.0.113.10")
                    && !sessions.validateCsrfToken(TOKEN, CSRF) && sessions.getUsername(TOKEN) == null && sessions.getCsrfToken(TOKEN) == null);
            boolean threw = false;
            try { sessions.Add_Session("Test", "203.0.113.10"); } catch (UnsupportedOperationException e) { threw = true; }
            boolean threw2 = false;
            try { sessions.setUsername(TOKEN, "intruder"); } catch (UnsupportedOperationException e) { threw2 = true; }
            check("making or changing a session throws: only the root part signs in", threw && threw2);

            System.out.println("\n== 3. Internal calls ==");
            JSONObject p = WorkChannel.internal(socket, null, "ping", new JSONObject().put("x", "y"), 5);
            check("an answer (" + p + ")", p.getString("user").equals("tester") && p.getString("echo").equals("y"));
            check("an unknown name: IOException", throwsIo(() -> WorkChannel.internal(socket, null, "unknown", null, 5)));
            String msg = "";
            try { WorkChannel.internal(socket, null, "broken", null, 5); } catch (IOException e) { msg = e.getMessage(); }
            String raw = rawInternal(socket, "broken");
            check("a call that fails: 500, its message not sent (" + msg + "; " + raw + ")", msg.contains("500")
                    && raw.startsWith("500 ") && !raw.contains("secret"));
            boolean shape = false;
            try { WorkChannel.internal(socket, null, "../ping", null, 5); } catch (IllegalArgumentException e) { shape = true; }
            check("a name outside the shape: refused before connecting", shape);

            System.out.println("\n== 4. The socket ==");
            String perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(socket));
            check("0600 (" + perms + ")", perms.equals("rw-------"));
        } finally {
            w.close();
        }
        // A work part that accepts only root: the test's own user (root on the VM) is accepted, another is not.
        String me = System.getProperty("user.name");
        String other = me.equals("root") ? "nobody" : "root";
        WorkChannel only = WorkChannel.open(socket, other, Map.of("/cloudflare_api", echo), internal);
        try {
            check("a connection from " + me + " when only " + other + " may connect: nothing served",
                    throwsIo(() -> WorkChannel.internal(socket, null, "ping", null, 5)));
        } finally {
            only.close();
        }
        WorkChannel mine = WorkChannel.open(socket, me, Map.of(), internal);
        try {
            check("  and from " + me + " when it may: served", WorkChannel.internal(socket, null, "ping", null, 5).has("user"));
            boolean wrongPeer = throwsIo(() -> WorkChannel.internal(socket, "daemoxcp_work_not_this", "ping", null, 5));
            check("  the root part refuses a socket answering as another user than the work part's", wrongPeer);
        } finally {
            mine.close();
        }

        System.out.println("\n== 4b. An internal answer without end ==");
        // A work part that answers 200 and then bytes far past the bound (three times it, then the end, so that a read
        // without a bound fails a check here instead of the run's memory): root reads up to the bound and stops there,
        // long before the call's deadline, never holding the whole answer in memory.
        Path endless = dir.resolve("endless.sock");
        java.nio.channels.ServerSocketChannel server = java.nio.channels.ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(endless));
        long[] written = new long[1];
        Thread feeder = new Thread(() -> {
            try (SocketChannel c = server.accept()) {
                OutputStream out = Channels.newOutputStream(c);
                RootChannel.writeResponseHead(out, 200, -1, java.util.List.<String[]>of());
                byte[] x = new byte[64 * 1024];
                java.util.Arrays.fill(x, (byte) 'x');
                while (written[0] < 3 * RootChannel.MAX_BODY) {
                    out.write(x);
                    written[0] += x.length;
                }
            } catch (IOException e) {
                // root closed the connection: the end
            }
        }, "endless-work-part");
        feeder.setDaemon(true);
        feeder.start();
        long t0 = System.nanoTime();
        String said = "";
        try {
            WorkChannel.internal(endless, null, "ping", null, 20);
        } catch (Exception e) {
            said = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        feeder.join(5_000);
        check("an answer far past the bound: refused at the bound, the rest never read, not read to the deadline (" + said + "; "
                + written[0] + " bytes sent; " + ms + " ms)",
                said.startsWith("IOException: ") && said.contains("longer than") && written[0] < 3 * RootChannel.MAX_BODY && ms < 20_000);
        server.close();
        Files.deleteIfExists(endless);

        System.out.println("\n== 5. The page's reason ==");
        String r = SSLWebServer.withoutPaths("the work part stopped right away: see /var/db/daemoxcp-web/panel-work.log");
        check("a path becomes its name (" + r + ")", r.equals("the work part stopped right away: see panel-work.log"));
        check("  /usr/sbin/daemon is missing -> daemon is missing", SSLWebServer.withoutPaths("/usr/sbin/daemon is missing").equals("daemon is missing"));
        check("  no path: as it is", SSLWebServer.withoutPaths("it does not answer").equals("it does not answer"));

        Files.deleteIfExists(socket);
        Files.deleteIfExists(dir);
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /** A request written in root.sock's format to the work part's socket: the status it answers. */
    static int rawStatus(Path socket, boolean rootMagic) throws IOException {
        try (SocketChannel c = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            c.connect(UnixDomainSocketAddress.of(socket));
            try {
                RootChannel.writeRequest(Channels.newOutputStream(c), request("/cloudflare_api", "{}"));
            } catch (IOException e) {
                // The work part answers after the magic and closes: the rest of the write may find the pipe closed.
            }
            return RootChannel.readResponseHead(Channels.newInputStream(c)).status();
        }
    }

    /** An internal call written by hand: the status and the body as they come. */
    static String rawInternal(Path socket, String name) throws IOException {
        try (SocketChannel c = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            c.connect(UnixDomainSocketAddress.of(socket));
            String route = WorkChannel.INTERNAL + name;
            RootChannel.writeRequest(Channels.newOutputStream(c), new RootChannel.Request(route, "POST", route, null, Map.of(),
                    "127.0.0.1", "en", "", new byte[0]), WorkChannel.MAGIC, new JSONObject());
            InputStream in = Channels.newInputStream(c);
            RootChannel.ResponseHead h = RootChannel.readResponseHead(in);
            return h.status() + " " + new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    interface Io { void run() throws Exception; }

    static boolean throwsIo(Io r) {
        try {
            r.run();
            return false;
        } catch (IOException e) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
