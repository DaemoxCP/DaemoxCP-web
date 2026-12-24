package org.daemoxcp.web.system;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpPrincipal;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * A fake request to one of the panel's real handlers, and its response. Tests call
 * handler.handle() directly through run(), with no server listening.
 */
public final class FakeExchange extends HttpExchange {

    /*
     * The tests never write to the real access log (/var/log/daemoxcp-web-auth.log).
     * The handlers the tests call are the real ones, so every fake request leaves a line
     * there: on a machine where fail2ban watches that file, running the tests means getting
     * the tests' address blocked. Measured on the VM: after AuthRoutesTest and RolesTest
     * the log had 54 lines with 203.0.113.9, and fail2ban had blocked it.
     * It is moved here, in a static block, so that it happens when the class is loaded: that is,
     * before any request, without a test having to remember it.
     */
    static {
        useTemporaryAuthLog();
    }

    /** Sends the access log to a temporary folder instead of /var/log. */
    public static void useTemporaryAuthLog() {
        try {
            AuthLog.file = java.nio.file.Files.createTempDirectory("auth-log").resolve("auth.log");
            AuthLog.retry();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot move the auth log away from /var/log", e);
        }
    }

    public static final String UA = "TestUA/1.0";
    public static final String IP = "203.0.113.9";
    /** The session cookie that withCookie() adds; every test sets its own. */
    public static String cookie;

    public final Headers requestHeaders = new Headers(), responseHeaders = new Headers();
    final URI uri;
    final String method;
    final byte[] body;
    final ByteArrayOutputStream output = new ByteArrayOutputStream();
    public int status = -1;
    /** The length given to sendResponseHeaders: what the real server says in Content-Length (0: chunked, -1: no body). */
    public long length = Long.MIN_VALUE;
    public boolean closed = false;
    /** An answer begun after the exchange was closed: on a real connection it never reaches the browser. */
    public boolean sentAfterClose = false;
    public String ip = IP;
    private final Map<String, Object> attributes = new HashMap<>();
    /** The request body, read once as on the real server; setStreams can replace it (as a filter does). */
    private InputStream in;

    public FakeExchange(String method, String uri, String body) {
        this.method = method;
        this.uri = URI.create(uri);
        this.body = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        requestHeaders.add("Host", "127.0.0.1:2096");
        requestHeaders.add("User-Agent", UA);
    }

    /** The audit log's table in the panel's database, as AuthStore makes it, for a bench that never opened AuthStore. */
    public static void auditTable() throws java.sql.SQLException {
        try (java.sql.Statement st = org.daemoxcp.web.Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS audit_log (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at DATETIME NOT NULL,"
                    + " actor TEXT NOT NULL, action TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '', ip TEXT NOT NULL DEFAULT '')");
        }
    }

    /** The audit log's lines of one action, oldest first, each "actor|detail|ip". */
    public static java.util.List<String> audit(String action) throws java.sql.SQLException {
        java.util.List<String> out = new java.util.ArrayList<>();
        try (java.sql.PreparedStatement p = org.daemoxcp.web.Main.dbManager.get_connection().prepareStatement(
                "SELECT actor, detail, ip FROM audit_log WHERE action = ? ORDER BY id")) {
            p.setString(1, action);
            try (java.sql.ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(r.getString(1) + "|" + r.getString(2) + "|" + r.getString(3));
            }
        }
        return out;
    }

    public FakeExchange withCookie() {
        requestHeaders.add("Cookie", cookie);
        return this;
    }

    /** The session's CSRF token in the X-CSRF-Token header, as the pages send it. */
    public FakeExchange withToken(String token) {
        requestHeaders.set("X-CSRF-Token", token);
        return this;
    }

    public String text() {
        return output.toString(StandardCharsets.UTF_8);
    }

    /**
     * The answer to a Host that is not the panel's (HostCheck.refuse): 421 and one sentence, no cookie, nothing that
     * says what program answers. Until 23/12/2026 the connection was closed with no answer, and whoever had given the
     * panel another name in the DNS saw only the browser's error.
     */
    public boolean misdirected() {
        return closed && status == 421 && text().equals(org.daemoxcp.web.webserver.HostCheck.MISDIRECTED)
                && responseHeaders.getFirst("Set-Cookie") == null;
    }

    /** The answer's body as it was sent, byte for byte (a download). */
    public byte[] bytes() {
        return output.toByteArray();
    }

    public JSONObject json() {
        return new JSONObject(text());
    }

    /**
     * Runs the handler on the exchange; the debug lines the handlers print are dropped.
     *
     * <p>A route of the work part's (WorkPart.ROUTES) runs as in the work part: a request token opened as the root part
     * opens it (the route, whether its Access lets the request change something, the session's administrator, the
     * session, the address, the Host), root's operations answered in this process with the same JSON as over the socket
     * (WorkOps.answer), the token closed at the end. A test that set its own token (WorkOps.setCurrent) keeps it.
     */
    public static FakeExchange run(HttpHandler handler, FakeExchange exchange) throws Exception {
        PrintStream out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        String route = exchange.uri.getPath(), token = null;
        if (WorkPart.ROUTES.contains(route) && WorkOps.currentToken() == null) {
            WorkOps.transport = IN_PROCESS;
            org.daemoxcp.web.webserver.Access access = ACCESS.get(route);
            String session = org.daemoxcp.web.webserver.SessionCookie.token(exchange);
            String admin = session == null || org.daemoxcp.web.Main.sessionsManager == null ? null
                    : org.daemoxcp.web.Main.sessionsManager.getUsername(session);
            String host = exchange.requestHeaders.getFirst("Host");
            String action = rootAction(access, exchange);
            token = WorkOps.open(route, access.changes(exchange.method, action), admin == null ? "" : admin, session == null ? "" : session,
                    org.daemoxcp.web.webserver.RequestOrigin.getRealIpAddress(exchange), host == null ? "" : host, exchange.uri.getRawQuery(), action);
            WorkOps.setCurrent(token);
        }
        try {
            handler.handle(exchange);
        } finally {
            if (token != null) {
                WorkOps.close(token);
                WorkOps.setCurrent(null);
            }
            System.setOut(out);
        }
        return exchange;
    }

    /**
     * The action the root part reads from a request and puts in its token (Access.permissionFor): none for a GET, nor for
     * a route without actions; the body's "action" otherwise, "" when there is none or the body is not JSON.
     */
    static String rootAction(org.daemoxcp.web.webserver.Access access, FakeExchange exchange) {
        if ("GET".equals(exchange.method) || "HEAD".equals(exchange.method)) return null;
        try {
            java.lang.reflect.Field actions = org.daemoxcp.web.webserver.Access.class.getDeclaredField("actions");
            java.lang.reflect.Field reads = org.daemoxcp.web.webserver.Access.class.getDeclaredField("reads");
            actions.setAccessible(true);
            reads.setAccessible(true);
            if (actions.get(access) == null && !(reads.get(access) instanceof java.util.Set<?> r && !r.isEmpty())) return null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        String text = new String(exchange.body, StandardCharsets.UTF_8).trim();
        try {
            return text.startsWith("{") ? new JSONObject(text).optString("action", "") : "";
        } catch (org.json.JSONException e) {
            return "";
        }
    }

    /** Root's side of the work part's questions, in this process: the body as bytes, the answer read back as JSON. */
    static final WorkOps.Transport IN_PROCESS = (route, body) ->
            new JSONObject(WorkOps.answer(route, body.toString().getBytes(StandardCharsets.UTF_8)).toString());

    /** Each route's Access, as Routes declares it. */
    static final Map<String, org.daemoxcp.web.webserver.Access> ACCESS = new HashMap<>();
    static {
        for (org.daemoxcp.web.webserver.Routes.Route r : org.daemoxcp.web.webserver.Routes.all()) ACCESS.put(r.path(), r.access());
    }

    @Override public Headers getRequestHeaders() { return requestHeaders; }
    @Override public Headers getResponseHeaders() { return responseHeaders; }
    @Override public URI getRequestURI() { return uri; }
    @Override public String getRequestMethod() { return method; }
    @Override public HttpContext getHttpContext() { return null; }
    @Override public void close() { closed = true; }
    @Override public InputStream getRequestBody() {
        if (in == null) in = new ByteArrayInputStream(body);
        return in;
    }
    @Override public OutputStream getResponseBody() { return output; }
    @Override public void sendResponseHeaders(int code, long length) { if (closed) sentAfterClose = true; status = code; this.length = length; }
    @Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress(ip, 50000); }
    @Override public int getResponseCode() { return status; }
    @Override public InetSocketAddress getLocalAddress() { return new InetSocketAddress("127.0.0.1", 2096); }
    @Override public String getProtocol() { return "HTTP/1.1"; }
    @Override public Object getAttribute(String name) { return attributes.get(name); }
    @Override public void setAttribute(String name, Object value) { attributes.put(name, value); }
    @Override public void setStreams(InputStream in, OutputStream out) { if (in != null) this.in = in; }
    @Override public HttpPrincipal getPrincipal() { return null; }
}
