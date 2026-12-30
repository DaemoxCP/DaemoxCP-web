package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Who can use a route. Every route declares it when it is registered (Routes): public, or with
 * the named permission it needs (AuthStore.may). SSLWebServer.addContext always wants an Access:
 * a route without a declaration does not exist.
 *
 * The check is here, before the handler, and not handler by handler:
 *  - without a valid session, a page redirects to the login and an API answers 401;
 *  - with a session but without the permission, a page shows "access denied" inside the panel
 *    frame and an API answers 403 with forbidden: true;
 *  - the session of an administrator who no longer exists is closed.
 *
 * The permission can depend on the method (GET reads, the rest changes) or, for the APIs that do
 * many things from the same address, on the action in the JSON body: an action that is not in the
 * table asks for the highest permission of the route.
 *
 * <p>Dangerous operations also need a recent confirmation, as in DaemoxCP Mail: a request that changes something
 * with one of the permissions in {@link #CONFIRMED} passes only if whoever sends it confirmed who they are in the
 * last {@link #CONFIRMATION_SECONDS} seconds, with a passkey, a code by email or a code from the server console
 * (AuthHandlers.StepUp). Otherwise the answer is 403 with the {@link #CONFIRMATION_HEADER} header: every page asks
 * in the panel's window (Layout.DIALOGS) and sends the request again. A GET never needs it, and neither do the
 * actions that only read ({@link #reading}).
 */
public final class Access {

    private static final Logger LOGGER = Logger.getLogger(Access.class.getName());
    /** The largest body read to find out the action: beyond it, 413. */
    static final int MAX_ACTION_BODY = 8 * 1024 * 1024;

    public enum Kind { PUBLIC, PAGE, API }

    private final Kind kind;
    private final String read;
    private final String write;
    private final Map<String, String> actions;
    /** The actions that only read, even when they arrive with a POST: no confirmation. */
    private final Set<String> reads;
    /** Every change of this route needs a recent confirmation, whatever its permission ({@link #confirmingChanges}). */
    private final boolean confirmingChanges;
    /** GET actions (?action=...) that need a permission of their own instead of the read one ({@link #readingWith}). */
    private final Map<String, String> getActions;
    /** Every request of this route, a GET too, needs a recent confirmation ({@link #confirmingEvery}). */
    private final boolean confirmingEvery;
    /** Every change of this route needs a recent confirmation, a sign-in alone not counting ({@link #confirmedChanges}). */
    private final boolean confirmedChanges;

    /**
     * The permissions of the dangerous operations: packages, updates, the system and its restart (system.manage);
     * PHP, MySQL and Kafka, their configuration and restarts, MySQL open to the network (services.manage); the
     * panel's settings; the administrators.
     */
    public static final Set<String> CONFIRMED = Set.of("system.manage", "services.manage", "settings.manage", "admins.manage");
    /** How long a confirmation lasts, as in DaemoxCP Mail. */
    public static final long CONFIRMATION_SECONDS = 300;
    /** The header of the 403 that asks for the confirmation: the pages' fetch recognises it (Layout.DIALOGS). */
    public static final String CONFIRMATION_HEADER = "X-Panel-Confirmation";
    /** Where permissionFor leaves the action it has read, for the confirmation check and the work part's token. */
    public static final String ACTION_ATTRIBUTE = "daemoxcp.web.action";

    private Access(Kind kind, String read, String write, Map<String, String> actions) {
        this(kind, read, write, actions, Set.of(), false, Map.of(), false, false);
    }

    private Access(Kind kind, String read, String write, Map<String, String> actions, Set<String> reads, boolean confirmingChanges,
                   Map<String, String> getActions, boolean confirmingEvery, boolean confirmedChanges) {
        this.kind = kind;
        this.read = known(read);
        this.write = known(write);
        this.actions = actions == null ? null : Map.copyOf(actions);
        if (this.actions != null) this.actions.values().forEach(Access::known);
        this.reads = Set.copyOf(reads);
        this.confirmingChanges = confirmingChanges;
        this.getActions = Map.copyOf(getActions);
        this.getActions.values().forEach(Access::known);
        this.confirmingEvery = confirmingEvery;
        this.confirmedChanges = confirmedChanges;
    }

    /** The same route, with these actions that only read although they come with a POST: no confirmation. */
    public Access reading(String... actions) {
        java.util.Set<String> r = new java.util.HashSet<>(reads);
        r.addAll(Set.of(actions));
        return new Access(kind, read, write, this.actions, r, confirmingChanges, getActions, confirmingEvery, confirmedChanges);
    }

    /**
     * The same route, whose GET with one of these actions ({@code ?action=}) needs {@code permission} instead of the read
     * one: a read that shows more than the read permission is meant to (security review 01/12/2026, F51: the MySQL
     * page's process list and slow log carry the text of every site's queries, their rows included, and the viewer role
     * read them with services.view).
     */
    public Access readingWith(String permission, String... actions) {
        if (kind != Kind.API) throw new IllegalStateException("only an API has actions");
        Map<String, String> g = new java.util.HashMap<>(getActions);
        for (String a : actions) g.put(a, permission);
        return new Access(kind, read, write, this.actions, reads, confirmingChanges, g, confirmingEvery, confirmedChanges);
    }

    /**
     * The permission of a GET: the read one, or the one of its action ({@link #readingWith}). Every action= of the query
     * counts, in the query decoded (URI.getQuery), so neither a repeated parameter nor an encoded name, value, & or =
     * makes the handler read one action while this checks another. The query as it came is not read as well: every
     * action= it holds is in the decoded one too (decoding only adds separators), so it could never change the answer
     * (a fault planted to read only the decoded query was caught by nothing, measured on the VM). Pure.
     */
    String getPermission(java.net.URI uri) {
        if (getActions.isEmpty() || uri == null || uri.getQuery() == null) return read;
        String p = read;
        for (String part : uri.getQuery().split("&")) {
            int eq = part.indexOf('=');
            if (eq < 0 || !part.substring(0, eq).equals("action")) continue;
            String own = getActions.get(part.substring(eq + 1));
            if (own != null) p = own;
        }
        return p;
    }

    /**
     * The same route, whose every change needs a recent confirmation of who you are although its permission is every
     * role's own: what lets someone sign in as you (a passkey added or removed, the sign-in email changed). With the
     * session alone, a stolen or borrowed one, those would become a way back in that outlives the session, and would
     * pass every later confirmation (security review 01/12/2026, F2, F12). A sign-in within the confirmation's time
     * counts here as one (SessionView.Info.fresh): whoever signed in with a console code has no passkey and no email
     * yet to confirm with, and is sent to make the first passkey; the operations of CONFIRMED still ask.
     */
    public Access confirmingChanges() {
        if (kind != Kind.API) throw new IllegalStateException("only an API changes something");
        return new Access(kind, read, write, actions, reads, true, getActions, confirmingEvery, confirmedChanges);
    }

    /**
     * The same route, whose every request needs a recent confirmation of who you are, a GET too: what hands out a
     * secret that outlives the session, a site's private key or a backup that holds it (SITES-OUT-OF-ROOT.md stage 6a).
     * As the operations of CONFIRMED, a sign-in alone does not count as one. Pure.
     */
    public Access confirmingEvery() {
        if (kind != Kind.API) throw new IllegalStateException("only an API is confirmed");
        return new Access(kind, read, write, actions, reads, confirmingChanges, getActions, true, confirmedChanges);
    }

    /**
     * The same route, whose every change needs a recent confirmation of who you are, as the operations of CONFIRMED
     * (a sign-in alone does not count), although its permission is not among them: deleting a site, changing its
     * certificate or key, deleting a backup (SITES-OUT-OF-ROOT.md stage 6a). Pure.
     */
    public Access confirmedChanges() {
        if (kind != Kind.API) throw new IllegalStateException("only an API changes something");
        return new Access(kind, read, write, actions, reads, confirmingChanges, getActions, confirmingEvery, true);
    }

    /**
     * True if this request needs a recent confirmation: an API that hands out a secret ({@link #confirmingEvery}), or
     * not a GET, not an action that only reads, with a permission of a dangerous operation. Pure function.
     */
    public boolean needsConfirmation(String method, String action) {
        if (kind != Kind.API) return false;
        if (confirmingEvery) return true;
        if ("GET".equals(method) || "HEAD".equals(method)) return false;
        if (action != null && reads.contains(action)) return false;
        return confirmingChanges || confirmedChanges || CONFIRMED.contains(actions == null ? write : actionPermission(action));
    }

    /**
     * True if this request may change something: an API, not a GET, not an action that only reads, with a permission
     * that is not a ".view" one, as in DaemoxCP Mail. While a server restart is scheduled such a request is refused
     * (RestartLock): a POST that only reads must be declared with {@link #reading} or have a ".view" permission, or
     * its page breaks until the restart. Pure function.
     */
    public boolean changes(String method, String action) {
        if (kind != Kind.API || "GET".equals(method) || "HEAD".equals(method)) return false;
        if (action != null && reads.contains(action)) return false;
        String p = actions == null ? write : actionPermission(action);
        return p == null || !p.endsWith(".view");
    }

    /** The header of the 409 that refuses a change while a restart is scheduled: panel.js tells the page why. */
    public static final String RESTART_HEADER = "X-Panel-Restart";

    /** A misspelled permission is found at startup, not when nobody manages to use the page. */
    private static String known(String permission) {
        if (permission != null && !AuthStore.ALL_PERMISSIONS.contains(permission))
            throw new IllegalArgumentException("Unknown permission: " + permission);
        return permission;
    }

    /** Without login: the login page, its files, the dictionary, the logout. */
    public static final Access PUBLIC = new Access(Kind.PUBLIC, null, null, null);

    /** A page: the same permission for every method. */
    public static Access page(String permission) {
        return new Access(Kind.PAGE, Objects.requireNonNull(permission), permission, null);
    }

    /** An API: the same permission for every method. */
    public static Access api(String permission) {
        return new Access(Kind.API, Objects.requireNonNull(permission), permission, null);
    }

    /** An API that reads with GET and changes with the other methods. */
    public static Access api(String read, String write) {
        return new Access(Kind.API, Objects.requireNonNull(read), Objects.requireNonNull(write), null);
    }

    /**
     * An action API ({"action": ...} in the body): the permission of each action, and for the ones
     * that are not in the table the fallback permission. GET asks for read.
     */
    public static Access apiByAction(String read, Map<String, String> actions, String fallback) {
        return new Access(Kind.API, Objects.requireNonNull(read), Objects.requireNonNull(fallback), Objects.requireNonNull(actions));
    }

    public Kind kind() { return kind; }

    /** The permission to read (GET), or null if the route is public. */
    public String readPermission() { return read; }

    /** The permission to change, or for an action not in the table. */
    public String writePermission() { return write; }

    /** The permission of an action (action APIs), or the one to change. */
    public String actionPermission(String action) {
        return actions == null ? write : actions.getOrDefault(action == null ? "" : action, write);
    }

    // ===================== The check =====================

    /** The handler with the check in front. */
    public static HttpHandler guard(Access access, HttpHandler handler) {
        Objects.requireNonNull(access, "every route declares its access");
        if (access.kind == Kind.PUBLIC) return handler;
        return exchange -> {
            if (!HostCheck.check_host(exchange)) {
                HostCheck.refuse(exchange);
                return;
            }
            // The session as the root part keeps it (SessionView, stage 6): one whose administrator is gone is closed there.
            SessionView.Info session = SessionView.of(exchange);
            if (session == null) {
                noSession(exchange, access);
                return;
            }
            String permission;
            try {
                permission = access.permissionFor(exchange);
            } catch (BodyTooLarge e) {
                json(exchange, 413, new JSONObject().put("success", false).put("error", I18n.tr("server.common.tooLarge")));
                return;
            }
            if (!session.may(permission)) {
                LOGGER.info("Permission " + permission + " denied to " + session.admin()
                        + " (" + session.role() + ") on " + exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
                forbidden(exchange, access, session);
                return;
            }
            Object action = ExchangeScope.get(exchange, ACTION_ATTRIBUTE);
            String actionName = action instanceof String a ? a : null;
            // A scheduled restart: nothing changes until it happens (RestartLock), before the confirmation, which would
            // otherwise ask for a passkey for a request refused anyway. Here is where the handlers run: the root part,
            // or the panel in one piece, which see the shutdown process.
            if (access.changes(exchange.getRequestMethod(), actionName)
                    && !org.daemoxcp.web.system.RestartLock.exempt(exchange.getRequestURI().getPath(), actionName)) {
                org.daemoxcp.web.system.RestartLock.State st = org.daemoxcp.web.system.RestartLock.current();
                if (!st.known() || st.scheduled()) {
                    restartScheduled(exchange, session, st, actionName);
                    return;
                }
                // The panel is about to stop for the update of its Java, or has just started again after it: what
                // began now would be cut in the middle too.
                if (org.daemoxcp.web.system.JavaUpdate.running()) {
                    String why = I18n.tr("server.turn.javaRunning");
                    json(exchange, 409, new JSONObject().put("success", false).put("java_running", true).put("error", why).put("message", why));
                    return;
                }
            }
            if (access.needsConfirmation(exchange.getRequestMethod(), actionName) && !session.confirmed()
                    && !(access.confirmingChanges && session.fresh())) {
                confirmationNeeded(exchange);
                return;
            }
            handler.handle(exchange);
            // What a page has just written is the panel's, not somebody's by hand (HandPlaces).
            if (access.changes(exchange.getRequestMethod(), actionName)) afterChange.run();
        };
    }

    /** What follows a request that may have changed the server: something only in the part that runs as root. */
    public static volatile Runnable afterChange = () -> {};

    /**
     * The permission this request needs. For action APIs, and for the routes with actions that only read, it reads
     * the body, puts it back in place and leaves the action in ACTION_ATTRIBUTE.
     */
    String permissionFor(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if ("GET".equals(method) || "HEAD".equals(method)) return getPermission(exchange.getRequestURI());
        if (actions == null && reads.isEmpty()) return write;
        byte[] body = readBody(exchange.getRequestBody());
        exchange.setStreams(new ByteArrayInputStream(body), null);
        String action = "";
        try {
            String text = new String(body, StandardCharsets.UTF_8).trim();
            if (text.startsWith("{")) action = new JSONObject(text).optString("action", "");
        } catch (org.json.JSONException e) {
            // Not JSON: no action, the highest permission applies. The handler will answer 400.
        }
        ExchangeScope.put(exchange, ACTION_ATTRIBUTE, action);
        return actions == null ? write : actionPermission(action);
    }

    static final class BodyTooLarge extends IOException {
        BodyTooLarge() { super("Request body too large"); }
    }

    private static byte[] readBody(InputStream in) throws IOException {
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > MAX_ACTION_BODY) throw new BodyTooLarge();
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static void noSession(HttpExchange exchange, Access access) throws IOException {
        Responses.addSecurityHeaders(exchange);
        if (access.kind == Kind.PAGE && "GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Location", "/index");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }
        exchange.getResponseHeaders().set(WebSessions.ENDED_HEADER, WebSessions.ENDED);
        json(exchange, 401, new JSONObject().put("success", false).put("error", I18n.tr("server.common.sessionExpired")));
    }

    private static void forbidden(HttpExchange exchange, Access access, SessionView.Info session) throws IOException {
        Responses.addSecurityHeaders(exchange);
        if (access.kind == Kind.PAGE && "GET".equals(exchange.getRequestMethod())) {
            String html = PageRenderer.render(exchange, org.daemoxcp.web.content.PanelContent.getForbiddenHtml(),
                    session.csrf(), session.token());
            byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
            // A file of its own (pages/forbidden.html): under the strict policy like every answer, never kept.
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(403, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
            return;
        }
        json(exchange, 403, new JSONObject().put("success", false).put("forbidden", true)
                .put("error", I18n.tr("server.access.forbidden")));
    }

    /**
     * 409 with RESTART_HEADER: a restart is scheduled (or it cannot be known) and this request would change something.
     * If it cannot be known the request is refused too: a change postponed by a minute costs less than one left half
     * done. The refusal goes to the audit log.
     */
    private static void restartScheduled(HttpExchange exchange, SessionView.Info session, org.daemoxcp.web.system.RestartLock.State st,
                                         String action) throws IOException {
        String route = exchange.getRequestURI().getPath();
        // The action comes from the request body: in the log only a name of the shape the tables use (r4, r19).
        String named = action == null || action.isEmpty() ? "" : " action=" + (action.matches("[a-z0-9_]{1,40}") ? action : "?");
        org.daemoxcp.web.security.AuthStore.audit(session.admin(), "RESTART_LOCK_REFUSED",
                "route=" + route + named + (st.known() ? "" : " (restart state unknown)"),
                RequestOrigin.getRealIpAddress(exchange));
        Responses.addSecurityHeaders(exchange);
        exchange.getResponseHeaders().set(RESTART_HEADER, st.known() ? "scheduled" : "unknown");
        JSONObject body = new JSONObject().put("success", false).put("restart_scheduled", st.scheduled())
                .put("error", I18n.tr(st.known() ? "server.restartLock.refused" : "server.restartLock.unknown"));
        if (st.at() > 0) body.put("restart_at", st.at());
        body.put("message", body.getString("error"));
        json(exchange, 409, body);
    }

    /** 403 with the header: the page asks who you are in its window and sends the request again (Layout.DIALOGS). */
    private static void confirmationNeeded(HttpExchange exchange) throws IOException {
        Responses.addSecurityHeaders(exchange);
        exchange.getResponseHeaders().set(CONFIRMATION_HEADER, "needed");
        String why = I18n.tr("server.access.confirmationNeeded");
        // Both names: some pages read error, others message.
        json(exchange, 403, new JSONObject().put("success", false).put("confirmation_needed", true).put("error", why).put("message", why));
    }

    private static void json(HttpExchange exchange, int status, JSONObject body) throws IOException {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
    }
}
