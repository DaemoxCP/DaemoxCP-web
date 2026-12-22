package org.daemoxcp.web.webserver;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The channel between the two parts of the separated panel (27/11/2026, stage 1b of PRIVILEGE-SEPARATION.md; ported
 * from DaemoxCP Mail): a unix socket of the root part, {@code /var/run/daemoxcp-web/root.sock}, on which the web part
 * (user daemoxcp_web) passes the pages and APIs of whoever has signed in, after its own checks (Host, language,
 * session), and asks the few things it cannot read itself (the operations, {@code /op/...}).
 *
 * <p>One request per connection. The web part writes {@code "WPR1"}, the length of the header (int), the header in
 * JSON (UTF-8), the length of the body (long) and the body. The root part answers {@code "WPS1"}, the length (int) and
 * the header in JSON (status, body length with the same meaning as in {@code sendResponseHeaders}, headers), then the
 * body until the connection closes.
 *
 * <p>In the header: the route the web part chose, the raw method, path and query, the headers in {@link #HEADERS} and
 * no other, the client's address for the log, the language, and the browser's session token, when it sends one. Since
 * stage 6 of PRIVILEGE-SEPARATION.md (27/11/2026) the sign-in is the root part's: it checks the passkeys and the codes,
 * it keeps the sessions, and it checks the token of every request itself. Nothing about who signed in comes from the
 * web part: before, the administrator's name, the CSRF token and the time of the last confirmation did, and a web
 * part taken over could have claimed any of them. The other cookies, Authorization and the proxy's headers never pass.
 *
 * <p>The socket is in a 0750 root:daemoxcp_web folder and is itself 0660 root:daemoxcp_web; in addition the root part
 * accepts only connections whose process runs as the web part's user (SO_PEERCRED, which Java 25 gives on FreeBSD:
 * measured by DaemoxCP Mail on 2026-11-07).
 */
public final class RootChannel implements Closeable {

    private static final Logger LOGGER = Logger.getLogger(RootChannel.class.getName());

    static final byte[] REQUEST_MAGIC = "WPR1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] RESPONSE_MAGIC = "WPS1".getBytes(StandardCharsets.US_ASCII);
    /** The header of a request or of a response: generous for a few short headers. */
    static final int MAX_HEAD = 64 * 1024;
    /** The body of a request: the file manager saves up to 8 MB, written in JSON. */
    static final long MAX_BODY = 16L * 1024 * 1024;
    /**
     * The body of a request anyone may send, signed in or not (the sign-in, the logout, the language) and of the web
     * part's operations: a passkey's signature or a code is a few KB, as AuthHandlers reads it (security review
     * 01/12/2026, F57: before, 16 MB from anyone, read by both parts).
     */
    public static final long PUBLIC_MAX_BODY = 32L * 1024;
    /** How long the web part may take to send the whole request, once connected. */
    static final long READ_SECONDS = 60;

    /**
     * The only request headers that pass to the root part, with the names as Headers writes them. The rest (Cookie,
     * Authorization, the proxy's headers) never passes: the client's address arrives in a field of its own. Host
     * passes: the web part has already compared it with the panel's names, and the root part's handlers use it for the
     * passkeys' rpId. X-CSRF-Token passes: it is the session's CSRF token, which the handlers check, never the session.
     * X-Panel-Background passes: a page's own refresh, which the root part does not count as the administrator's
     * activity (WebSessions.BACKGROUND_HEADER); it can only shorten a session.
     */
    static final List<String> HEADERS = List.of("Content-type", "Accept-language", "User-agent", "Accept", "Host", "X-csrf-token",
            "X-panel-background");

    /**
     * The operations the web part asks: what it cannot read itself. The session of a request and a token for the
     * sign-in page since stage 6; the audit lines and the sign-in log are written by the root part, which signs in.
     */
    public static final Set<String> OPERATIONS = Set.of("/op/web-config", "/op/banned", "/op/session", "/op/pre-login-token");

    static final List<String> METHODS = List.of("GET", "HEAD", "POST", "PUT", "DELETE", "PATCH");

    /** A route as SSLWebServer registers it: an absolute path, without "..". */
    private static final Pattern ROUTE = Pattern.compile("/[A-Za-z0-9/_.-]{0,200}");
    /** The raw path of the request: in addition, the characters of a %XX encoding and the tilde. */
    private static final Pattern PATH = Pattern.compile("/[A-Za-z0-9/_.~%-]{0,1000}");
    /** The raw query: printable ASCII without spaces (spaces arrive encoded). */
    private static final Pattern QUERY = Pattern.compile("[\\x21-\\x7E]{0,8192}");
    /** The value of a header: printable ASCII, no line breaks. */
    private static final Pattern HEADER_VALUE = Pattern.compile("[\\x20-\\x7E]{0,1024}");
    private static final Pattern LANG = Pattern.compile("[a-z]{2}");
    /** A session's token as WebSessions makes it (letters and digits), with room; empty: none. */
    public static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9]{32,1024}");
    /** A client address: the characters of an IPv4 or IPv6 literal; parsed again where it is used. */
    private static final Pattern CLIENT_IP = Pattern.compile("[0-9A-Fa-f.:]{2,45}");

    /** A forwarded request, whose shape has already been checked. {@code session}: the browser's token, "" none. */
    public record Request(String route, String method, String path, String query, Map<String, String> headers,
                          String clientIp, String lang, String session, byte[] body) {
        public Request {
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            body = body == null ? new byte[0] : body;
            session = session == null ? "" : session;
        }

        /** An operation of the web part, with no session. */
        public boolean operation() { return OPERATIONS.contains(route); }
    }

    /** The header of a response: status, length as in sendResponseHeaders, headers. */
    public record ResponseHead(int status, long length, List<String[]> headers) {}

    /** Who serves the requests on the root part's side: SSLWebServer in ROOT_PART mode. */
    public interface Dispatcher {
        void serve(Request request, ForwardedExchange exchange) throws IOException;
    }

    /** The longest body a route takes, decided from the request's header before its body is read. */
    public interface BodyLimit {
        long of(String route);
    }

    // ===================== The format =====================

    static void writeRequest(OutputStream out, Request r) throws IOException {
        writeRequest(out, r, REQUEST_MAGIC, null);
    }

    /** The same, with another channel's magic and fields of its own in the header (WorkChannel's). */
    static void writeRequest(OutputStream out, Request r, byte[] magic, JSONObject extra) throws IOException {
        JSONObject h = new JSONObject()
                .put("route", r.route()).put("method", r.method()).put("path", r.path())
                .put("client_ip", r.clientIp()).put("lang", r.lang()).put("session", r.session());
        if (r.query() != null) h.put("query", r.query());
        JSONObject hs = new JSONObject();
        r.headers().forEach(hs::put);
        h.put("headers", hs);
        if (extra != null) for (String k : extra.keySet()) h.put(k, extra.get(k));
        byte[] head = h.toString().getBytes(StandardCharsets.UTF_8);
        if (head.length > MAX_HEAD) throw new IOException("request head too large");
        DataOutputStream d = new DataOutputStream(out);
        d.write(magic);
        d.writeInt(head.length);
        d.write(head);
        d.writeLong(r.body().length);
        d.write(r.body());
        d.flush();
    }

    /**
     * Reads and checks a request. A field with the wrong shape rejects all of it (IllegalArgumentException): nothing is
     * cleaned up. Headers not on the list, instead, are simply discarded.
     */
    static Request readRequest(InputStream in) throws IOException {
        return readRequest(in, REQUEST_MAGIC).request();
    }

    /** The same, with the longest body each route takes: a longer one is refused before it is read. */
    static Request readRequest(InputStream in, BodyLimit limit) throws IOException {
        return readRequest(in, REQUEST_MAGIC, limit).request();
    }

    /** A request with its header as read: the work part's channel reads its own fields there too (WorkChannel). */
    record Read(Request request, JSONObject head) {}

    /** The same, with another channel's magic (WorkChannel's): the same shape, the same checks. */
    static Read readRequest(InputStream in, byte[] expectedMagic) throws IOException {
        return readRequest(in, expectedMagic, route -> MAX_BODY);
    }

    static Read readRequest(InputStream in, byte[] expectedMagic, BodyLimit limit) throws IOException {
        DataInputStream d = new DataInputStream(in);
        byte[] magic = d.readNBytes(expectedMagic.length);
        if (!Arrays.equals(magic, expectedMagic)) throw new IllegalArgumentException("not a panel request");
        int headLength = d.readInt();
        if (headLength <= 0 || headLength > MAX_HEAD) throw new IllegalArgumentException("bad head length " + headLength);
        byte[] head = d.readNBytes(headLength);
        if (head.length != headLength) throw new EOFException("truncated head");
        JSONObject h = new JSONObject(new String(head, StandardCharsets.UTF_8));
        String route = h.optString("route", "");
        // The route's own limit, before a byte of the body is read: nothing too long is held in memory.
        long bodyLength = d.readLong();
        long max = Math.min(MAX_BODY, limit.of(route));
        if (bodyLength < 0 || bodyLength > max) throw new IllegalArgumentException("bad body length " + bodyLength + " for " + route);
        byte[] body = d.readNBytes((int) bodyLength);
        if (body.length != bodyLength) throw new EOFException("truncated body");

        String method = h.optString("method", "");
        String path = h.optString("path", "");
        String query = h.has("query") ? h.optString("query", null) : null;
        String clientIp = h.optString("client_ip", "");
        String lang = h.optString("lang", "");
        String session = h.optString("session", "");
        if (!ROUTE.matcher(route).matches() || route.contains("..")) throw new IllegalArgumentException("bad route");
        if (!METHODS.contains(method)) throw new IllegalArgumentException("bad method");
        if (!PATH.matcher(path).matches() || path.contains("..") || path.toLowerCase(Locale.ROOT).contains("%2e"))
            throw new IllegalArgumentException("bad path");
        if (query != null && !QUERY.matcher(query).matches()) throw new IllegalArgumentException("bad query");
        if (!CLIENT_IP.matcher(clientIp).matches()) throw new IllegalArgumentException("bad client ip");
        if (!LANG.matcher(lang).matches()) throw new IllegalArgumentException("bad language");
        if (!session.isEmpty() && !TOKEN.matcher(session).matches()) throw new IllegalArgumentException("bad session");
        if (OPERATIONS.contains(route) && !session.isEmpty()) throw new IllegalArgumentException("an operation carries no session");
        Map<String, String> headers = new LinkedHashMap<>();
        JSONObject hs = h.optJSONObject("headers");
        if (hs != null) {
            for (String allowed : HEADERS) {
                for (String k : hs.keySet()) {
                    if (!k.equalsIgnoreCase(allowed)) continue;
                    String v = hs.optString(k, "");
                    if (!HEADER_VALUE.matcher(v).matches()) throw new IllegalArgumentException("bad header " + allowed);
                    headers.put(allowed, v);
                }
            }
        }
        return new Read(new Request(route, method, path, query, headers, clientIp, lang, session, body), h);
    }

    static void writeResponseHead(OutputStream out, int status, long length, List<String[]> headers) throws IOException {
        JSONArray hs = new JSONArray();
        for (String[] kv : headers) hs.put(new JSONArray().put(kv[0]).put(kv[1]));
        JSONObject h = new JSONObject().put("status", status).put("length", length).put("headers", hs);
        byte[] head = h.toString().getBytes(StandardCharsets.UTF_8);
        if (head.length > MAX_HEAD) throw new IOException("response head too large");
        DataOutputStream d = new DataOutputStream(out);
        d.write(RESPONSE_MAGIC);
        d.writeInt(head.length);
        d.write(head);
        d.flush();
    }

    static ResponseHead readResponseHead(InputStream in) throws IOException {
        DataInputStream d = new DataInputStream(in);
        byte[] magic = d.readNBytes(RESPONSE_MAGIC.length);
        if (!Arrays.equals(magic, RESPONSE_MAGIC)) throw new IOException("not a panel response");
        int headLength = d.readInt();
        if (headLength <= 0 || headLength > MAX_HEAD) throw new IOException("bad response head length " + headLength);
        byte[] head = d.readNBytes(headLength);
        if (head.length != headLength) throw new EOFException("truncated response head");
        JSONObject h = new JSONObject(new String(head, StandardCharsets.UTF_8));
        int status = h.getInt("status");
        if (status < 100 || status > 599) throw new IOException("bad status " + status);
        long length = h.getLong("length");
        if (length < -1) throw new IOException("bad length " + length);
        List<String[]> headers = new ArrayList<>();
        JSONArray hs = h.optJSONArray("headers");
        if (hs != null) {
            for (int i = 0; i < hs.length(); i++) {
                JSONArray kv = hs.getJSONArray(i);
                headers.add(new String[]{kv.getString(0), kv.getString(1)});
            }
        }
        return new ResponseHead(status, length, headers);
    }

    // ===================== The root part: the socket =====================

    private final ServerSocketChannel channel;
    private final Path socket;
    private final String peerUser;
    private final Dispatcher dispatcher;
    private final BodyLimit bodyLimit;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "root-channel-timer");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;

    private RootChannel(ServerSocketChannel channel, Path socket, String peerUser, Dispatcher dispatcher, BodyLimit bodyLimit) {
        this.channel = channel;
        this.socket = socket;
        this.peerUser = peerUser;
        this.dispatcher = dispatcher;
        this.bodyLimit = bodyLimit;
    }

    /**
     * Opens the socket and starts accepting. The folder is prepared by the caller (PanelSeparation): here a socket
     * left over from a previous start is removed and, as soon as the new one is created, it is set to 0660 with the
     * given group.
     *
     * @param peerUser the user of the only process that can talk to the root part; null for the tests
     */
    public static RootChannel open(Path socket, String group, String peerUser, Dispatcher dispatcher) throws IOException {
        return open(socket, group, peerUser, dispatcher, route -> MAX_BODY);
    }

    /** The same, with the longest body each route takes (the root part's: PUBLIC_MAX_BODY for the public routes). */
    public static RootChannel open(Path socket, String group, String peerUser, Dispatcher dispatcher, BodyLimit bodyLimit) throws IOException {
        if (Files.isSymbolicLink(socket)) throw new IOException(socket + " is a symbolic link");
        Files.deleteIfExists(socket);
        ServerSocketChannel ch = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            ch.bind(UnixDomainSocketAddress.of(socket));
            // Right after creation the socket has the umask's permissions: only root writes to it, so until the chmod
            // nobody else connects.
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-rw----"));
            if (group != null) {
                Files.getFileAttributeView(socket, PosixFileAttributeView.class)
                        .setGroup(socket.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(group));
            }
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
        RootChannel rc = new RootChannel(ch, socket, peerUser, dispatcher, bodyLimit);
        Thread t = new Thread(rc::acceptLoop, "root-channel");
        t.setDaemon(true);
        t.start();
        return rc;
    }

    /** How a connection gets its thread: replaceable by RootChannelTest, to make it fail. */
    static volatile java.util.function.Consumer<Runnable> starter = r -> Thread.ofVirtual().name("root-channel-request").start(r);

    /**
     * Accepts until closed. Whatever goes wrong with one connection (an OutOfMemoryError starting its thread included)
     * closes that one and the loop goes on: before, only an IOException was caught, and any other error ended the loop,
     * the root part then answering nobody until restarted by hand (security review 01/12/2026, F57).
     */
    private void acceptLoop() {
        while (!closed) {
            SocketChannel c = null;
            try {
                c = channel.accept();
                SocketChannel accepted = c;
                starter.accept(() -> serve(accepted));
            } catch (ClosedChannelException e) {
                return;
            } catch (Throwable t) {
                if (closed) return;
                if (c != null) { try { c.close(); } catch (IOException ignored) { } }
                LOGGER.log(Level.WARNING, "Root channel: a connection not served", t);
                try { Thread.sleep(100); } catch (InterruptedException e) { return; }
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
                    LOGGER.warning("Root channel: connection from user " + who + " refused (only " + peerUser + ")");
                    return;
                }
            }
            InputStream in = Channels.newInputStream(c);
            OutputStream out = Channels.newOutputStream(c);
            Request request;
            // Whoever connects and then stays silent does not hold a thread forever: after READ_SECONDS it is closed.
            ScheduledFuture<?> deadline;
            try {
                deadline = timer.schedule(() -> { try { c.close(); } catch (IOException ignored) { } }, READ_SECONDS, TimeUnit.SECONDS);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                return; // the root part is closing: a connection accepted at that moment gets no answer
            }
            try {
                request = readRequest(in, bodyLimit);
            } catch (IllegalArgumentException | org.json.JSONException e) {
                deadline.cancel(false);
                LOGGER.warning("Root channel: request refused: " + e.getMessage());
                refuse(out, 400, "{\"success\":false,\"error\":\"bad forwarded request\"}");
                return;
            } finally {
                deadline.cancel(false);
            }
            ForwardedExchange exchange = new ForwardedExchange(request, out);
            try {
                dispatcher.serve(request, exchange);
            } catch (IOException e) {
                // Most often the web part stopped waiting (an operation's deadline, or the browser left): one line.
                LOGGER.warning("Root channel: " + request.method() + " " + request.path() + " not answered: " + e.getMessage());
            } catch (Throwable t) {
                LOGGER.log(Level.WARNING, "Root channel: " + request.method() + " " + request.path() + " failed", t);
            }
            exchange.finish();
        } catch (IOException e) {
            if (!closed) LOGGER.log(Level.FINE, "Root channel: connection ended", e);
        }
    }

    private static void refuse(OutputStream out, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        writeResponseHead(out, status, body.length, List.<String[]>of(new String[]{"Content-Type", "application/json"}));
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

    // ===================== The web part: a forward =====================

    /**
     * Sends a request to the root part and reads the header of the response; the body remains to be read in
     * {@code connection}. Throws IOException if the root part does not answer.
     */
    public static Exchange send(Path socket, Request request) throws IOException {
        SocketChannel c = SocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            c.connect(UnixDomainSocketAddress.of(socket));
            OutputStream out = Channels.newOutputStream(c);
            writeRequest(out, request);
            InputStream in = new java.io.BufferedInputStream(Channels.newInputStream(c));
            return new Exchange(c, readResponseHead(in), in);
        } catch (IOException | RuntimeException e) {
            c.close();
            throw e;
        }
    }

    /** An incoming response from the root part: the header already read, the body to be copied. */
    public record Exchange(SocketChannel connection, ResponseHead head, InputStream body) implements Closeable {
        @Override public void close() throws IOException { connection.close(); }
    }

    /**
     * How long an operation of the web part waits for the root part. An operation is a short read or write (the
     * configuration, an audit line, the banned addresses); a root part that does not answer in this time is stuck, and
     * the web part goes on as if it were gone. Without it a stuck root part (not a stopped one: its socket still
     * accepts) held every request of the web part, the sign-in page and /health included (measured on the VM with
     * SIGSTOP, 27/11/2026).
     */
    static volatile long operationSeconds = 10;

    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "root-channel-deadline");
        t.setDaemon(true);
        return t;
    });

    /**
     * An operation of the web part: its JSON answer, or IOException when the root part does not answer with a 200
     * within operationSeconds.
     */
    public static JSONObject operation(Path socket, String op, JSONObject body) throws IOException {
        return operation(socket, op, body, operationSeconds);
    }

    /** The same, within the given seconds: the session's check of every page waits less than the configuration. */
    public static JSONObject operation(Path socket, String op, JSONObject body, long seconds) throws IOException {
        Request r = new Request(op, "POST", op, null, Map.of("Content-type", "application/json"), "127.0.0.1", "en", "",
                body == null ? new byte[0] : body.toString().getBytes(StandardCharsets.UTF_8));
        SocketChannel c = SocketChannel.open(StandardProtocolFamily.UNIX);
        // Closing the connection is what wakes a read that waits: the read then throws.
        ScheduledFuture<?> deadline = DEADLINES.schedule(() -> { try { c.close(); } catch (IOException ignored) { } },
                seconds, TimeUnit.SECONDS);
        try (c) {
            c.connect(UnixDomainSocketAddress.of(socket));
            writeRequest(Channels.newOutputStream(c), r);
            InputStream in = new java.io.BufferedInputStream(Channels.newInputStream(c));
            ResponseHead head = readResponseHead(in);
            String text = new String(answer(in, op), StandardCharsets.UTF_8);
            if (head.status() != 200) throw new IOException(op + ": status " + head.status());
            return new JSONObject(text);
        } catch (java.nio.channels.AsynchronousCloseException e) {
            throw new IOException(op + ": no answer within " + seconds + " seconds");
        } catch (org.json.JSONException e) {
            throw new IOException(op + ": not JSON");
        } finally {
            deadline.cancel(false);
        }
    }

    /**
     * An answer's body read up to MAX_BODY, never whole whatever its size: what the other part sends is a value from
     * outside (until 05/12/2026 it was read whole). IOException beyond it.
     */
    static byte[] answer(InputStream in, String what) throws IOException {
        byte[] b = in.readNBytes((int) MAX_BODY + 1);
        if (b.length > MAX_BODY) throw new IOException(what + ": the answer is longer than " + MAX_BODY + " bytes");
        return b;
    }

    /** Reads the body of a browser request up to MAX_BODY: null if it is longer. */
    static byte[] readBody(InputStream in) throws IOException {
        return readBody(in, MAX_BODY);
    }

    /** Reads the body of a browser request up to {@code max} bytes: null if it is longer, read no further. */
    static byte[] readBody(InputStream in, long max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > max) return null;
            b.write(buf, 0, n);
        }
        return b.toByteArray();
    }
}
