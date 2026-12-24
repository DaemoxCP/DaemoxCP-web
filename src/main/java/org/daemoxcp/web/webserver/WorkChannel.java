package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The channel between the root part and the work part (29/11/2026, stage 1 of ROOT-REDUCTION.md): a unix socket of the
 * work part, {@code /var/run/daemoxcp-web-work/work.sock}, on which the root part sends the requests of the work routes,
 * after its own checks (RootGate, the session, the role, CSRF), and asks the few things it needs from the work part's
 * database (the internal calls, {@code /internal/...}).
 *
 * <p>The same framing as {@link RootChannel}, with its own magic: a request of root.sock is never taken for one of here.
 * In the header, beside the request: who signed in, as the root part established it (name, role, permissions, CSRF
 * token, the recent confirmation), never the session's token, which stays the root part's.
 *
 * <p>The work part accepts only root (SO_PEERCRED); its socket is in a folder of its own (0700) that only it and root
 * can write, and the root part checks, where FreeBSD tells it, that the process answering is the work part's user.
 */
public final class WorkChannel implements Closeable {

    private static final Logger LOGGER = Logger.getLogger(WorkChannel.class.getName());

    static final byte[] MAGIC = "WKR1".getBytes(StandardCharsets.US_ASCII);
    /** The prefix of the root part's internal calls: never a route of the panel. */
    public static final String INTERNAL = "/internal/";
    private static final Pattern INTERNAL_NAME = Pattern.compile("[a-z_]{1,40}");

    /** An internal call of the root part: arguments in, answer out. An exception is a 500, its message not sent. */
    @FunctionalInterface
    public interface Internal {
        JSONObject call(JSONObject args) throws Exception;
    }

    // ===================== The root part: forwarding and internal calls =====================

    /**
     * Sends a request the root part has checked to the work part, with who signed in, and copies the answer to
     * {@code to} as it comes (a stream keeps streaming). IOException when the work part does not answer.
     */
    public static void forward(Path socket, String workUser, RootChannel.Request r, SessionView.Info admin, String token,
                               HttpExchange to) throws IOException {
        forward(socket, workUser, r, admin, token, to, null);
    }

    /** The same, running {@code afterChunk} after each piece of the answer is passed on (a stream's progress). */
    public static void forward(Path socket, String workUser, RootChannel.Request r, SessionView.Info admin, String token,
                               HttpExchange to, Runnable afterChunk) throws IOException {
        // Never the session's token: the work part needs to know who, not to be able to act as them. It gets a handle
        // instead, the SHA-256 of the token: the same for every request of the session, so its jobs and confirmations
        // can be kept per session (DeleteDatabase), and of no use as a cookie. And the request token of the root
        // operations (WorkOps), which dies with the request.
        RootChannel.Request out = new RootChannel.Request(r.route(), r.method(), r.path(), r.query(), r.headers(),
                r.clientIp(), r.lang(), "", r.body());
        JSONObject extra = new JSONObject().put("admin", admin == null ? new JSONObject().put("valid", false) : admin.json())
                .put("handle", handleOf(r.session()));
        if (token != null) extra.put("token", token);
        try (SocketChannel c = connect(socket, workUser)) {
            RootChannel.writeRequest(Channels.newOutputStream(c), out, MAGIC, extra);
            InputStream in = new BufferedInputStream(Channels.newInputStream(c));
            RootChannel.ResponseHead head = RootChannel.readResponseHead(in);
            List<String[]> passed = answerHeaders(head.status(), head.headers());
            if (passed == null) {
                LOGGER.warning("Root part: the work part's answer on " + r.route() + " was refused (status " + head.status()
                        + " or its headers are not what its routes send)");
                Responses.addSecurityHeaders(to);
                byte[] b = Responses.jsonError("server.work.badAnswer").getBytes(StandardCharsets.UTF_8);
                to.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                to.sendResponseHeaders(502, b.length);
                try (OutputStream os = to.getResponseBody()) { os.write(b); }
                return;
            }
            // One of each: answerHeaders lets each through once at most, and the root part may have set one already.
            for (String[] kv : passed) to.getResponseHeaders().set(kv[0], kv[1]);
            // The panel's own headers over whatever came, and a policy under which nothing it sent can run as a page.
            Responses.addSecurityHeaders(to);
            to.getResponseHeaders().set("Content-Security-Policy", ANSWER_CSP);
            to.getResponseHeaders().set("Cache-Control", "no-store");
            to.sendResponseHeaders(head.status(), head.length());
            try (OutputStream body = to.getResponseBody()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    body.write(buf, 0, n);
                    body.flush();
                    if (afterChunk != null) afterChunk.run();
                }
            }
        }
    }

    /**
     * What a work part's answer may be, for the browser (security review 01/12/2026, F35). The work part is the less
     * trusted principal of ROOT-REDUCTION.md: if it were taken over, its answer reached the administrator's browser as it
     * was, status, every header and body, and a text/html page of its own, framed into one of the panel's pages, ran its
     * script in the panel's origin as the signed-in administrator, with root's routes. Now only what its routes send
     * passes: a status of success or error (a redirect only to the panel's own sign-in or home), JSON, a stream of events
     * or a download as an attachment; the panel's own security headers go over it, with a policy that lets nothing in it
     * run ({@link #ANSWER_CSP}), and no other header. Null when the answer is refused. Pure.
     */
    static List<String[]> answerHeaders(int status, List<String[]> headers) {
        boolean redirect = status == 302 || status == 303;
        if (!(status >= 200 && status <= 299) && !(status >= 400 && status <= 599) && !redirect) return null;
        List<String[]> out = new java.util.ArrayList<>();
        boolean typed = false, located = false;
        for (String[] kv : headers) {
            String name = kv[0].toLowerCase(java.util.Locale.ROOT), value = kv[1];
            // Only a download's name is longer: 255 bytes, three characters each when they are written as RFC 6266 wants.
            if (value == null || !value.matches("[\\x20-\\x7E]{0," + (name.equals("content-disposition") ? 1200 : 300) + "}")) return null;
            switch (name) {
                case "content-type" -> {
                    if (typed || !ANSWER_TYPE.matcher(value).matches()) return null;
                    typed = true;
                    out.add(new String[]{"Content-Type", value});
                }
                case "content-disposition" -> {
                    if (out.stream().anyMatch(h -> h[0].equals("Content-Disposition")) || !DOWNLOAD.matcher(value).matches()) return null;
                    out.add(new String[]{"Content-Disposition", value});
                }
                case "location" -> {
                    if (!redirect || located || !REDIRECTS.contains(value)) return null;
                    located = true;
                    out.add(new String[]{"Location", value});
                }
                case "x-accel-buffering" -> { if (value.equals("no")) out.add(new String[]{"X-Accel-Buffering", "no"}); }
                case "allow" -> { if (value.matches("[A-Z]{3,7}(, [A-Z]{3,7}){0,6}")) out.add(new String[]{"Allow", value}); }
                // Set by the panel itself over the answer, or the connection's own business: never the work part's.
                default -> { }
            }
        }
        if (redirect && !located) return null;
        // No type said: nothing a browser may take for a page.
        if (!typed) out.add(new String[]{"Content-Type", "application/octet-stream"});
        return out;
    }

    /** The types the work part's routes answer with: JSON, a stream of events (Kafka's), a download. */
    static final Pattern ANSWER_TYPE = Pattern.compile(
            "(?i)(application/json|text/event-stream|application/octet-stream)(; ?charset=utf-8)?");
    /**
     * A download: always an attachment, with a plain file name (a dump's: a database's name, then the time, .sql), and for
     * a site's file its name in UTF-8 after it (FilesApi.disposition), percent-encoded: nothing else fits in either.
     */
    static final Pattern DOWNLOAD = Pattern.compile("attachment; filename=\"[A-Za-z0-9._ -]{1,255}\"(; filename\\*=UTF-8''[A-Za-z0-9._%-]{1,800})?");
    /** Where a work route may send the browser: the panel's home, the same as the routes' own DASHBOARD_PATH. */
    static final java.util.Set<String> REDIRECTS = java.util.Set.of("/index");
    /** Over every answer of the work part: nothing in it is loaded, run or framed, even if a browser showed it. */
    static final String ANSWER_CSP = "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'; sandbox";

    /** The session's handle: SHA-256 of its token, in hex; "" without a session. Pure. */
    static String handleOf(String sessionToken) {
        if (sessionToken == null || sessionToken.isEmpty()) return "";
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(sessionToken.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");

    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "work-channel-deadline");
        t.setDaemon(true);
        return t;
    });

    /** An internal call: the work part's JSON answer, or IOException without a 200 within the seconds given. */
    public static JSONObject internal(Path socket, String workUser, String name, JSONObject args, long seconds) throws IOException {
        if (!INTERNAL_NAME.matcher(name).matches()) throw new IllegalArgumentException("not an internal call: " + name);
        String route = INTERNAL + name;
        RootChannel.Request r = new RootChannel.Request(route, "POST", route, null, Map.of("Content-type", "application/json"),
                "127.0.0.1", "en", "", (args == null ? new JSONObject() : args).toString().getBytes(StandardCharsets.UTF_8));
        SocketChannel c = connect(socket, workUser);
        ScheduledFuture<?> deadline = DEADLINES.schedule(() -> { try { c.close(); } catch (IOException ignored) { } },
                seconds, TimeUnit.SECONDS);
        try (c) {
            RootChannel.writeRequest(Channels.newOutputStream(c), r, MAGIC, new JSONObject());
            InputStream in = new BufferedInputStream(Channels.newInputStream(c));
            RootChannel.ResponseHead head = RootChannel.readResponseHead(in);
            String text = new String(RootChannel.answer(in, name), StandardCharsets.UTF_8);
            if (head.status() != 200) throw new IOException(name + ": status " + head.status());
            return new JSONObject(text);
        } catch (AsynchronousCloseException e) {
            throw new IOException(name + ": no answer within " + seconds + " seconds");
        } catch (org.json.JSONException e) {
            throw new IOException(name + ": not JSON");
        } finally {
            deadline.cancel(false);
        }
    }

    /**
     * Connects to the work part. Where FreeBSD gives the peer's credentials on the connecting side, the process that
     * answers must run as the work part's user: a socket left by someone else in its place is never sent a request.
     */
    static SocketChannel connect(Path socket, String workUser) throws IOException {
        SocketChannel c = SocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            c.connect(UnixDomainSocketAddress.of(socket));
            if (workUser != null) {
                String who = null;
                try {
                    who = c.getOption(jdk.net.ExtendedSocketOptions.SO_PEERCRED).user().getName();
                } catch (UnsupportedOperationException e) {
                    // not told on this side: the socket's folder (0700, the work part's) is the guarantee
                }
                if (who != null && !workUser.equals(who)) throw new IOException("the work part's socket answers as " + who);
            }
            return c;
        } catch (IOException | RuntimeException e) {
            c.close();
            throw e;
        }
    }

    // ===================== The work part: the socket =====================

    private final ServerSocketChannel channel;
    private final Path socket;
    private final String peerUser;
    private final Map<String, HttpHandler> routes;
    private final Map<String, Internal> internals;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "work-channel-timer");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;

    private WorkChannel(ServerSocketChannel channel, Path socket, String peerUser, Map<String, HttpHandler> routes,
                        Map<String, Internal> internals) {
        this.channel = channel;
        this.socket = socket;
        this.peerUser = peerUser;
        this.routes = Map.copyOf(routes);
        this.internals = Map.copyOf(internals);
    }

    /**
     * The work part opens its socket (0600: only its own user and root connect) and serves the routes and the internal
     * calls given. A socket left by an earlier start is removed; a link is refused.
     *
     * @param peerUser the only user that may connect ("root"); null for the tests
     */
    public static WorkChannel open(Path socket, String peerUser, Map<String, HttpHandler> routes, Map<String, Internal> internals)
            throws IOException {
        if (Files.isSymbolicLink(socket)) throw new IOException(socket + " is a symbolic link");
        Files.deleteIfExists(socket);
        ServerSocketChannel ch = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            ch.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
        WorkChannel w = new WorkChannel(ch, socket, peerUser, routes, internals);
        Thread t = new Thread(w::acceptLoop, "work-channel");
        t.setDaemon(true);
        t.start();
        return w;
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                SocketChannel c = channel.accept();
                Thread.ofVirtual().name("work-channel-request").start(() -> serve(c));
            } catch (ClosedChannelException e) {
                return;
            } catch (IOException e) {
                if (!closed) LOGGER.log(Level.WARNING, "Work channel: accept failed", e);
            }
        }
    }

    private void serve(SocketChannel c) {
        try (c) {
            if (peerUser != null) {
                String who;
                try {
                    who = c.getOption(jdk.net.ExtendedSocketOptions.SO_PEERCRED).user().getName();
                } catch (IOException | UnsupportedOperationException e) {
                    who = "?";
                }
                if (!peerUser.equals(who)) {
                    LOGGER.warning("Work channel: connection from user " + who + " refused (only " + peerUser + ")");
                    return;
                }
            }
            InputStream in = Channels.newInputStream(c);
            OutputStream out = Channels.newOutputStream(c);
            RootChannel.Read read;
            ScheduledFuture<?> deadline;
            try {
                deadline = timer.schedule(() -> { try { c.close(); } catch (IOException ignored) { } },
                        RootChannel.READ_SECONDS, TimeUnit.SECONDS);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                return;
            }
            try {
                read = RootChannel.readRequest(in, MAGIC);
            } catch (IllegalArgumentException | org.json.JSONException e) {
                LOGGER.warning("Work channel: request refused: " + e.getMessage());
                answer(out, 400, new JSONObject().put("success", false).put("error", "bad request"));
                return;
            } finally {
                deadline.cancel(false);
            }
            RootChannel.Request r = read.request();
            if (r.route().startsWith(INTERNAL)) {
                serveInternal(r, out);
                return;
            }
            serveRoute(r, read.head(), out);
        } catch (IOException e) {
            if (!closed) LOGGER.log(Level.FINE, "Work channel: connection ended", e);
        }
    }

    private void serveInternal(RootChannel.Request r, OutputStream out) throws IOException {
        Internal call = internals.get(r.route().substring(INTERNAL.length()));
        if (call == null) {
            answer(out, 404, new JSONObject().put("success", false));
            return;
        }
        JSONObject result;
        try {
            JSONObject args = r.body().length == 0 ? new JSONObject() : new JSONObject(new String(r.body(), StandardCharsets.UTF_8));
            result = call.call(args);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Work channel: internal call " + r.route() + " failed", e);
            answer(out, 500, new JSONObject().put("success", false));
            return;
        }
        answer(out, 200, result == null ? new JSONObject() : result);
    }

    /**
     * A route: its handler with who signed in, as the root part established it, for the handlers' own checks
     * (ForwardedSessions, SessionView.of). A route the work part does not serve, or a request without an administrator,
     * is refused: the root part forwards only its checked requests.
     */
    private void serveRoute(RootChannel.Request r, JSONObject head, OutputStream out) throws IOException {
        HttpHandler handler = routes.get(r.route());
        String handle = head.optString("handle", ""), token = head.optString("token", "");
        if (!HEX64.matcher(handle).matches()) handle = "";
        SessionView.Info admin = SessionView.Info.fromJson(handle, head.optJSONObject("admin"));
        if (handler == null || admin == null) {
            LOGGER.warning("Work channel: " + r.route() + " refused (" + (handler == null ? "not a work route" : "no administrator") + ")");
            answer(out, 404, new JSONObject().put("success", false).put("error", I18n.tr("server.access.forbidden")));
            return;
        }
        I18n.setCurrent(r.lang());
        ForwardedExchange exchange = new ForwardedExchange(r, out);
        ExchangeScope.put(exchange, SessionView.ATTRIBUTE, admin);
        exchange.sessionCookie(WebConfig.cookieName(), handle);
        ForwardedSessions.CURRENT.set(admin);
        org.daemoxcp.web.system.WorkOps.setCurrent(HEX64.matcher(token).matches() ? token : null);
        try {
            handler.handle(exchange);
        } catch (IOException e) {
            LOGGER.warning("Work channel: " + r.method() + " " + r.path() + " not answered: " + e.getMessage());
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "Work channel: " + r.method() + " " + r.path() + " failed", t);
        } finally {
            ForwardedSessions.CURRENT.remove();
            org.daemoxcp.web.system.WorkOps.setCurrent(null);
            I18n.clearCurrent();
        }
        exchange.finish();
    }

    private static void answer(OutputStream out, int status, JSONObject json) throws IOException {
        byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
        RootChannel.writeResponseHead(out, status, body.length, List.<String[]>of(new String[]{"Content-Type", "application/json"}));
        out.write(body);
        out.flush();
    }

    public Path socket() { return socket; }

    @Override
    public void close() {
        closed = true;
        try { channel.close(); } catch (IOException ignored) { }
        timer.shutdownNow();
        try { Files.deleteIfExists(socket); } catch (IOException ignored) { }
    }
}
