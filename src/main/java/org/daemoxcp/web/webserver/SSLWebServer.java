package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.*;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.content.PanelContent;

import javax.net.ssl.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import org.daemoxcp.web.handlers.account.Login;
import org.json.*;

public class SSLWebServer {
    private final HttpsServer server;
    private final int port;

    // ===================== The privilege separation (27/11/2026, stage 1b of PRIVILEGE-SEPARATION.md) =====================

    /**
     * How this process serves:
     * <ul>
     *   <li>LEGACY: one process, as root, the HTTPS port and every route (as before; also when the separation cannot
     *       start, and from the console's menu);</li>
     *   <li>ROOT_PART: no port. It serves on the socket (RootChannel) the routes the web part forwards, with the same
     *       handlers and the same checks, and the operations the web part asks;</li>
     *   <li>WEB_PART: the user daemoxcp_web, the HTTPS port, the sign-in, the account and the pages (WEB_PART_ROUTES);
     *       every other route goes to the root part once the session is valid.</li>
     * </ul>
     */
    public enum Mode { LEGACY, ROOT_PART, WEB_PART }

    public static volatile Mode mode = Mode.LEGACY;

    /**
     * The pages the web part draws itself (stage 2, 27/11/2026): each one is a SimplePage, with its text from the jar,
     * the session and the role as the root part says (SessionView, stage 6), the cookie's name and the menu's services
     * from WebConfig.
     * Their data comes from the APIs, which stay the root part's. Not /mod_vhost: it reads the site's nginx file and
     * its certificate files, which are root's.
     */
    public static final java.util.Set<String> WEB_PART_PAGES = java.util.Set.of("/home", "/virtualhosts", "/add_vhost",
            "/cloudflare", "/files", "/website_backups", "/ftp", "/list_mysql_user_db", "/add_mysql_user_db", "/change-mysql-password",
            "/primary_keys", "/sql_import", "/sql_export", "/truncate_db", "/php_config", "/mysql_config", "/mysql_ssl", "/kafka",
            "/updates", "/server", "/security", "/cron", "/admins", "/settings", "/account");

    /**
     * The routes the web part serves itself: the sign-in page and its files, the dictionaries, the health check, and the
     * pages (WEB_PART_PAGES). Every other route is forwarded. Since stage 6 (27/11/2026) the sign-in, the codes, the
     * logout, the language, the account, the passkeys and the administrators are the root part's: it alone writes the
     * administrators, the passkeys and the sessions.
     */
    public static final java.util.Set<String> WEB_PART_ROUTES = withPages("/health", "/vendor/", "/fa/", "/cm/", "/assets/", "/", "/index", "/i18n/");

    private static java.util.Set<String> withPages(String... routes) {
        java.util.Set<String> all = new java.util.HashSet<>(java.util.List.of(routes));
        all.addAll(WEB_PART_PAGES);
        return java.util.Set.copyOf(all);
    }

    /** The root part's routes: the same handlers with the same checks, served from the socket (serveForwarded). */
    private final java.util.Map<String, HttpHandler> rootRoutes = new java.util.concurrent.ConcurrentHashMap<>();
    /** The Access of each root route: a public one is served without a session (the sign-in), any other with one. */
    private final java.util.Map<String, Access> rootAccess = new java.util.concurrent.ConcurrentHashMap<>();

    /** The root part: no HTTPS server (HttpsServer.create opens a socket even without an address: DaemoxCP Mail). */
    private SSLWebServer() {
        this.server = null;
        this.port = 0;
    }

    public static SSLWebServer forRootPart() {
        return new SSLWebServer();
    }
    public static final Logger LOGGER = Logger.getLogger(SSLWebServer.class.getName());

    // ============== PANEL BASE DIRECTORY ==============
    // This MUST match where nginx expects files AND where the panel writes files
    // CRITICAL: All vhost operations use this path for consistency
    public static final String PANEL_BASE_DIR = "/home/panel";

    // Cloudflare API client (stateless, shared)
    public static final org.daemoxcp.web.cloudflare.CloudflareManager CF = new org.daemoxcp.web.cloudflare.CloudflareManager();

    public SSLWebServer(int port, String certContent, String keyContent) throws Exception {
        this.port = port;
        this.server = HttpsServer.create(new InetSocketAddress(port), 0);

        // Read origin cert from database
        String originCertContent = getOriginCertFromDatabase();

        SSLContext sslContext = createSSLContext(certContent, keyContent, originCertContent);

        server.setHttpsConfigurator(new HttpsConfigurator(sslContext) {
            public void configure(HttpsParameters params) {
                try {
                    // IMPORTANT: Use the configured sslContext, NOT SSLContext.getDefault()!
                    SSLContext configuredContext = getSSLContext();
                    SSLEngine engine = configuredContext.createSSLEngine();
                    params.setNeedClientAuth(false);

                    // Set TLS 1.2 and 1.3 protocols (required by Cloudflare)
                    String[] protocols = {"TLSv1.2", "TLSv1.3"};
                    params.setProtocols(protocols);

                    // Use strong cipher suites compatible with Cloudflare
                    params.setCipherSuites(engine.getEnabledCipherSuites());

                    // Get SSL parameters from configured context
                    SSLParameters sslParams = configuredContext.getDefaultSSLParameters();
                    sslParams.setProtocols(protocols);
                    params.setSSLParameters(sslParams);
                } catch (Exception ex) {
                    LOGGER.log(Level.SEVERE, "Error configuring SSL parameters", ex);
                }
            }
        });
    }


    private String getOriginCertFromDatabase() {
        String c = WebConfig.originCertificate();
        return c.isEmpty() ? null : c;
    }

    /**
     * A route, with who can use it (Access, checked before the handler) and the language of the
     * request. There is no addContext without Access: an undeclared route does not exist.
     */
    public void addContext(String path, Access access, HttpHandler handler) {
        // A work route (ROOT-REDUCTION.md): the same checks here, then the work part runs the handler as its own user, in
        // the separated panel and in the panel run as one process alike. Never the handler here: if the work part is not
        // available, the route says so.
        if (org.daemoxcp.web.system.WorkPart.ROUTES.contains(path) && mode != Mode.WEB_PART) handler = toWorkPart(path, access);
        // A route split by its action (stage 4: the Kafka page): the work part's actions go there, the rest stays here.
        java.util.Set<String> workActions = org.daemoxcp.web.system.WorkPart.SPLIT_ROUTES.get(path);
        if (workActions != null && mode != Mode.WEB_PART) {
            HttpHandler here = handler, there = toWorkPart(path, access);
            handler = exchange -> {
                Object a = ExchangeScope.get(exchange, Access.ACTION_ATTRIBUTE);
                // A POST's action Access has read from its body; a GET's is in its query (the MySQL page, stage 3).
                String action = a instanceof String s ? s
                        : "GET".equals(exchange.getRequestMethod()) ? org.daemoxcp.web.system.WorkPart.queryAction(exchange.getRequestURI().getRawQuery()) : null;
                // A job's state goes where the job runs (stage 4b): its id says it, read from the body put back in place.
                String jobId = action != null && org.daemoxcp.web.system.WorkPart.JOB_ACTIONS.contains(action) ? jobIdOf(exchange) : null;
                if (org.daemoxcp.web.system.WorkPart.servesAction(path, action, jobId)) there.handle(exchange);
                else here.handle(exchange);
            };
        }
        HttpHandler h = withLanguage(refuseBanned(Access.guard(access, handler)));
        if (mode == Mode.ROOT_PART) {
            if (!WEB_PART_ROUTES.contains(path)) {
                HttpHandler served = h;
                rootRoutes.put(path, staticAsset(path) ? served : oneAtATime(served));
                rootAccess.put(path, access);
            }
            return;
        }
        if (mode == Mode.WEB_PART && !WEB_PART_ROUTES.contains(path)) {
            // Forwarded once the session is valid: no handlers' lock here, the root part keeps them in line.
            server.createContext(path, forwarding(path, access));
            return;
        }
        // A path that is not the route's gets its 404 before the handlers' lock: it waits for nobody.
        server.createContext(path, answered(path, onlyItsPath(path, access, staticAsset(path) ? h : oneAtATime(h))));
    }

    /**
     * The outermost handler of every route this server answers itself (the web part's forwarding included): a request
     * is never left without an answer (12/12/2026). An exception that escaped the handlers made the JDK's server close
     * the connection with no answer and nothing in the log (ServerImpl logs it at TRACE): the browser saw a connection
     * cut, and nobody knew why. Now the route, the exception's kind
     * and its message go to the log, never to the browser (r19); a 500 with the generic text if nothing went out yet, as
     * the root part does for a request the web part forwarded (ForwardedExchange.finish); an answer already started
     * (the client gone, a stream cut) only at FINE. The exchange is closed in every case.
     */
    public static HttpHandler answered(String route, HttpHandler handler) {
        return exchange -> {
            try {
                handler.handle(exchange);
            } catch (IOException | RuntimeException e) {
                if (exchange.getResponseCode() >= 0) {
                    LOGGER.log(Level.FINE, "[" + route + "] the answer was cut", e);
                } else {
                    LOGGER.warning("[" + route + "] failed, answered 500: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                    try {
                        Responses.addSecurityHeaders(exchange);
                        sendJsonStatus(exchange, 500, Responses.jsonError("server.common.internalError"));
                    } catch (IOException | RuntimeException ignored) {
                        // the client went away meanwhile: nothing more to say to it
                    }
                }
            } finally {
                exchange.close();
            }
        };
    }

    /**
     * The root part's handler for a work route: the request the web part forwarded, checked here (RootGate, the session,
     * the role, CSRF, the confirmation), goes on to the work part with who signed in, and its answer comes back as it is.
     * When the work part is not available the route answers 503 and why, and nothing runs here: no fall back to root
     * (decision 3 (a) of ROOT-REDUCTION.md). Public for WorkPartTest.
     */
    public static HttpHandler toWorkPart(String route, Access access) {
        HttpHandler there = passToWorkPart(route, access);
        if (!OWN_PACE.contains(route)) return there;
        return exchange -> {
            try {
                outsideTheLock(() -> { there.handle(exchange); return null; });
            } catch (IOException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
        };
    }

    /**
     * The work routes whose handlers share nothing with the others: the file manager, where each operation is a program of
     * its own and FileJobs keeps those of a site in line. Until 23/12/2026 the whole panel waited behind a folder being
     * copied, or a large file being downloaded on a slow connection.
     */
    private static final java.util.Set<String> OWN_PACE = java.util.Set.of("/files_api");

    private static HttpHandler passToWorkPart(String route, Access access) {
        return exchange -> {
            String why = org.daemoxcp.web.system.WorkPart.notAvailableReason();
            if (why == null) {
                RootChannel.Request r = exchange instanceof ForwardedExchange fe ? fe.request() : requestOf(exchange, route);
                SessionView.Info who = SessionView.of(exchange);
                String token = workToken(route, access, exchange, r, who);
                try {
                    WorkChannel.forward(org.daemoxcp.web.system.WorkPart.socket(), org.daemoxcp.web.system.WorkPart.USER,
                            r, who, token, exchange);
                    return;
                } catch (IOException e) {
                    LOGGER.warning("Root part: " + route + " not answered by the work part: " + e.getMessage());
                    if (exchange.getResponseCode() >= 0) return;
                    why = null;
                } finally {
                    org.daemoxcp.web.system.WorkOps.close(token);
                }
            }
            // Started but silent (stopped, or starting again after a crash): said in the page's language. A reason from
            // the start is the log's, in English, without its paths.
            String reason = why == null ? I18n.tr("server.work.noAnswer") : withoutPaths(why);
            sendJsonStatus(exchange, 503, new JSONObject().put("success", false).put("error",
                    I18n.tr("server.work.unavailable", java.util.Map.of("reason", reason))).toString());
        };
    }

    /**
     * The request token (WorkOps) for a request this part forwards to the work part: what the root operations may do for
     * it, decided with the same rule as the restart lock's (Access.changes); the action read from it and checked here
     * (Access.ACTION_ATTRIBUTE), so an operation bound to actions runs only for that one (a certificate ordered only by
     * an order's request); the administrator who signed in and the request's address, for root's lines. Public for
     * SiteApisTest.
     */
    public static String workToken(String route, Access access, HttpExchange exchange, RootChannel.Request r, SessionView.Info who) {
        String action = ExchangeScope.get(exchange, Access.ACTION_ATTRIBUTE) instanceof String a ? a : null;
        boolean changing = access.changes(exchange.getRequestMethod(), action);
        String host = exchange.getRequestHeaders().getFirst("Host");
        return org.daemoxcp.web.system.WorkOps.open(route, changing, who == null ? "" : who.admin(), r.session(),
                r.clientIp(), host == null ? "" : host, r.query(), action);
    }

    /** The "jobId" of a JSON body (Access has read it and put it back), the body put back again; null without one. */
    static String jobIdOf(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        exchange.setStreams(new java.io.ByteArrayInputStream(body), null);
        try {
            String text = new String(body, java.nio.charset.StandardCharsets.UTF_8).trim();
            return text.startsWith("{") ? new JSONObject(text).optString("jobId", null) : null;
        } catch (org.json.JSONException e) {
            return null;
        }
    }

    /**
     * A part of a root route that runs in the work part (WorkPart.STREAM_ROUTES, stage 4b): root has checked the request
     * and decided, and the work part gets a request of root's own, a POST with {@code body}, for who signed in, with a
     * changing request token (a GET that opens what a changing POST queued). Its answer, a stream too, goes back as it
     * comes. {@code kafkaTurn}: the Kafka turn root took for it, which the work part may give back early
     * (kafka_turn_release). Null when the work part answered; otherwise why not, for the page.
     */
    public static String streamToWorkPart(HttpExchange exchange, String route, JSONObject body, String kafkaTurn) throws IOException {
        String why = org.daemoxcp.web.system.WorkPart.notAvailableReason();
        if (why == null) {
            RootChannel.Request seen = exchange instanceof ForwardedExchange fe ? fe.request() : requestOf(exchange, route);
            java.util.Map<String, String> headers = new java.util.LinkedHashMap<>(seen.headers());
            headers.keySet().removeIf(k -> k.equalsIgnoreCase("Content-type"));
            headers.put("Content-type", "application/json");
            RootChannel.Request r = new RootChannel.Request(route, "POST", route, null, headers, seen.clientIp(), seen.lang(),
                    seen.session(), body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            SessionView.Info who = SessionView.of(exchange);
            String host = exchange.getRequestHeaders().getFirst("Host");
            String token = org.daemoxcp.web.system.WorkOps.open(route, true, who == null ? "" : who.admin(), seen.session(),
                    seen.clientIp(), host == null ? "" : host);
            org.daemoxcp.web.system.WorkOps.holdTurn(token, kafkaTurn);
            // Once the work part gives the turn back (Connect has the connector, the snapshot is Connect's work), the
            // other pages stop waiting for this stream: the handlers' lock is let go, as outsideTheLock does, until the end.
            int[] lockHolds = {-1};
            Runnable afterChunk = () -> {
                if (lockHolds[0] < 0 && org.daemoxcp.web.system.WorkOps.turnGivenBack(token)) lockHolds[0] = letGoOfTheLock();
            };
            try {
                WorkChannel.forward(org.daemoxcp.web.system.WorkPart.socket(), org.daemoxcp.web.system.WorkPart.USER, r, who, token,
                        exchange, afterChunk);
                return null;
            } catch (IOException e) {
                LOGGER.warning("Root part: " + route + " not answered by the work part: " + e.getMessage());
                if (exchange.getResponseCode() >= 0) return null;
                why = null;
            } finally {
                org.daemoxcp.web.system.WorkOps.close(token);
                for (int i = 0; i < lockHolds[0]; i++) HANDLERS.lock();
            }
        }
        return I18n.tr("server.work.unavailable", java.util.Map.of("reason", why == null ? I18n.tr("server.work.noAnswer") : withoutPaths(why)));
    }

    /**
     * The panel run as one process: the browser's request as the web part would have forwarded it (RootChannel's
     * headers only, the client's address, the language, the session's cookie, the body), for the work part.
     */
    static RootChannel.Request requestOf(HttpExchange exchange, String route) throws IOException {
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        for (String name : RootChannel.HEADERS) {
            String v = exchange.getRequestHeaders().getFirst(name);
            if (v != null) headers.put(name, v);
        }
        String session = SessionCookie.token(exchange);
        String lang = I18n.current();
        return new RootChannel.Request(route, exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                exchange.getRequestURI().getRawQuery(), headers, RequestOrigin.getRealIpAddress(exchange),
                lang == null || lang.isEmpty() ? "en" : lang, session == null ? "" : session,
                exchange.getRequestBody().readAllBytes());
    }

    /** A reason for the page: a path becomes its last name (r19: no paths to the page; the log has them whole). Pure. */
    public static String withoutPaths(String reason) {
        return reason == null ? "" : reason.replaceAll("(?<![A-Za-z0-9])/(?:[A-Za-z0-9._-]+/)*([A-Za-z0-9._-]+)", "$1");
    }

    /** The web part's handler for a route of the root part (addContext); public for SeparationTest. */
    public static HttpHandler forwarding(String route, Access access) {
        return answered(route, onlyItsPath(route, access, withLanguage(refuseBanned(exchange -> forward(exchange, route, access)))));
    }

    /**
     * Every route answers only at its own path (MAIL-PARITY.md stage 3, as DaemoxCP Mail did on 14/12/2026). HttpServer
     * gives a route every path that begins with it: until 18/12/2026 "/statsx" and "/stats/x" answered as "/stats", and
     * "/" took every path the panel does not have, an API's, "/robots.txt" and "/.git/config" too, and answered with the
     * sign-in page, 200, or sent a signed-in browser home. Now another path gets 404 before anything else runs, signed in
     * or not: in JSON for an API, the not-found page otherwise. The path compared is the raw one, as the browser sent it
     * and as the root part gets it (requestOf): "/st%61ts" is not "/stats". Only the folders of files (staticAsset) take
     * longer paths: their handlers read the rest and answer 404 to a name they do not have.
     */
    public static HttpHandler onlyItsPath(String route, Access access, HttpHandler handler) {
        if (staticAsset(route)) return handler;
        return exchange -> {
            if (route.equals(exchange.getRequestURI().getRawPath())) handler.handle(exchange);
            else notFound(exchange, access);
        };
    }

    /**
     * 404 for a path the panel does not have, in the request's language (the cookie or the browser's; no session is
     * read): JSON under /api/ and for an API's route ({"success":false,"error":...}), the not-found page otherwise, never
     * kept by the browser.
     */
    static void notFound(HttpExchange exchange, Access access) throws IOException {
        String lang = org.daemoxcp.web.i18n.I18n.languageOf(exchange, null);
        Responses.addSecurityHeaders(exchange);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if (exchange.getRequestURI().getRawPath().startsWith("/api/") || access.kind() == Access.Kind.API) {
            sendJsonStatus(exchange, 404, org.daemoxcp.web.i18n.I18n.inLanguage(lang, () -> Responses.jsonError("server.routeNotFound")));
            return;
        }
        pageNotFound(exchange);
    }

    /** The not-found page, 404, in the request's language. */
    static void pageNotFound(HttpExchange exchange) throws IOException {
        String lang = org.daemoxcp.web.i18n.I18n.languageOf(exchange, null);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        // As for somebody who has not signed in, whoever asks: the page at the bottom does not say the version.
        byte[] body = org.daemoxcp.web.i18n.I18n.render(org.daemoxcp.web.content.Layout.expand(org.daemoxcp.web.content.PanelContent.getNotFoundHtml(), lang,
                java.util.Set.of(), org.daemoxcp.web.content.Layout.Viewer.NOBODY), lang).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
        exchange.getResponseHeaders().set("Content-Language", lang);
        exchange.sendResponseHeaders(404, body.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
    }

    // ===================== The web part: forwarding =====================

    /** The routes whose answer may set the session's or the language's cookie: the sign-in, the logout, the language. */
    static final java.util.Set<String> SETS_COOKIES = java.util.Set.of("/api/passkeys/authenticate", "/api/login/code/verify",
            "/api/login/console/verify", "/logout", "/api/language");

    /**
     * A route of the root part. Since stage 6 the sign-in is the root part's, and so are the sessions:
     * <ul>
     *   <li>a public route (the sign-in, the logout, the language) goes as it is, with the browser's session token when
     *       there is one: the root part checks the passkey, the code and the token itself;</li>
     *   <li>any other only with a session the root part has confirmed (SessionView): nothing else from someone not signed
     *       in reaches the root part, which checks the session again with its handlers.</li>
     * </ul>
     * Never the other cookies. The answer comes back as it is; a Set-Cookie only from the routes in SETS_COOKIES, and only
     * the session's or the language's.
     */
    private static void forward(HttpExchange exchange, String route, Access access) throws IOException {
        // Closed by answered (forwarding), after the answer of a failure too: closed here first, a failure had none.
        if (!HostCheck.check_host(exchange)) {
            HostCheck.refuse(exchange);
            return;
        }
        boolean open = access.kind() == Access.Kind.PUBLIC;
        String token = SessionCookie.token(exchange);
        if (token != null && !RootChannel.TOKEN.matcher(token).matches()) token = null;
        if (!open && SessionView.gate(exchange) == null) {
            Responses.addSecurityHeaders(exchange);
            if (access.kind() == Access.Kind.PAGE && "GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Location", "/index");
                exchange.sendResponseHeaders(302, -1);
            } else {
                byte[] b = Responses.jsonError("server.common.sessionExpired").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
                exchange.getResponseHeaders().set(WebSessions.ENDED_HEADER, WebSessions.ENDED);
                exchange.sendResponseHeaders(401, b.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(b); }
            }
            return;
        }
        // Anyone may send a public request: only so many at once per client and in all, before the body is read
        // (security review 01/12/2026, F57).
        String client = open ? org.daemoxcp.web.security.LoginCodes.client(RequestOrigin.getRealIpAddress(exchange)) : null;
        if (client != null && !PublicInFlight.enter(client)) {
            long refused = PublicInFlight.refusedToLog(System.currentTimeMillis());
            if (refused > 0) LOGGER.warning("Web part: " + refused + " public requests refused in the last minute or more, too many in flight");
            Responses.addSecurityHeaders(exchange);
            exchange.getResponseHeaders().set("Retry-After", "5");
            sendJsonStatus(exchange, 503, Responses.jsonError("server.common.busy"));
            return;
        }
        try {
            sendOn(exchange, route, open, token);
        } finally {
            if (client != null) PublicInFlight.leave(client);
        }
    }

    /**
     * The rest of a forward: the body (a public route's no longer than RootChannel.PUBLIC_MAX_BODY, read no further),
     * the closed list, the root part's answer back as it is.
     */
    private static void sendOn(HttpExchange exchange, String route, boolean open, String token) throws IOException {
        byte[] body = RootChannel.readBody(exchange.getRequestBody(), open ? RootChannel.PUBLIC_MAX_BODY : RootChannel.MAX_BODY);
        if (body == null) {
            Responses.addSecurityHeaders(exchange);
            sendJsonStatus(exchange, 413, Responses.jsonError("server.common.tooLarge"));
            return;
        }
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        for (String h : RootChannel.HEADERS) {
            String v = exchange.getRequestHeaders().getFirst(h);
            if (v == null) continue;
            if (v.length() > 1024) v = v.substring(0, 1024);
            // A value outside printable ASCII would be refused by the root part: it is not sent.
            if (v.matches("[\\x20-\\x7E]*")) headers.put(h, v);
        }
        java.net.URI uri = exchange.getRequestURI();
        RootChannel.Request request = new RootChannel.Request(route, exchange.getRequestMethod(), uri.getRawPath(), uri.getRawQuery(),
                headers, RequestOrigin.getRealIpAddress(exchange), org.daemoxcp.web.i18n.I18n.current(), token, body);
        // Nothing outside the closed list leaves this process (stage 5): the root part checks it again, as it trusts
        // no web part, and the answer is the same; here it never reaches the socket.
        String refused = RootGate.check(request);
        if (refused != null) {
            LOGGER.warning("Web part: a request refused before the root part, " + refused);
            Responses.addSecurityHeaders(exchange);
            sendJsonStatus(exchange, 400, Responses.jsonError("server.access.badShape"));
            return;
        }
        RootChannel.Exchange answer;
        try {
            answer = RootChannel.send(org.daemoxcp.web.system.PanelSeparation.socket(), request);
        } catch (IOException e) {
            LOGGER.warning("Web part: the root part does not answer: " + e.getMessage());
            Responses.addSecurityHeaders(exchange);
            sendJsonStatus(exchange, 503, Responses.jsonError("server.separation.rootUnavailable"));
            return;
        }
        try (answer) {
            Headers out = exchange.getResponseHeaders();
            java.util.Set<String> fromRoot = new java.util.HashSet<>();
            for (String[] kv : answer.head().headers()) {
                String k = kv[0].toLowerCase(java.util.Locale.ROOT);
                if (ForwardedExchange.HOP_BY_HOP.contains(k)) continue;
                if (k.equals("set-cookie") && !cookieFromRoot(route, kv[1])) {
                    LOGGER.warning("Web part: a Set-Cookie from the root part on " + route + " was dropped");
                    continue;
                }
                if (fromRoot.add(k)) out.set(kv[0], kv[1]);
                else out.add(kv[0], kv[1]);
            }
            // A session that has just ended is not remembered as valid for the pages: a logout, or the root part's 401
            // for a session it no longer has (its half hour without the administrator, its twelve hours, a restart).
            if (route.equals("/logout") && answer.head().status() == 200) SessionView.forget(token);
            if (answer.head().status() == 401 && WebSessions.ENDED.equals(out.getFirst(WebSessions.ENDED_HEADER))) SessionView.forget(token);
            // A change the root part made (the language, a confirmation): the next page asks it, not the answer of before.
            else if (answer.head().status() / 100 == 2 && "POST".equals(exchange.getRequestMethod())) {
                SessionView.changed(token);
                // A ban made or ended from the Fail2ban page counts at the next request, not two seconds later.
                if (route.equals("/system_api")) org.daemoxcp.web.system.BannedAddresses.changed();
            }
            long length = answer.head().length();
            exchange.sendResponseHeaders(answer.head().status(), length);
            if (length == -1) return;
            // Piece by piece, flushed: a stream of events (Kafka's) arrives as it is written, not at the end.
            try (OutputStream os = exchange.getResponseBody()) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = answer.body().read(buf)) > 0) {
                    os.write(buf, 0, n);
                    os.flush();
                }
            }
        }
    }

    /** A Set-Cookie of the root part that may reach the browser: the session's or the language's, on SETS_COOKIES. */
    static boolean cookieFromRoot(String route, String value) {
        if (!SETS_COOKIES.contains(route) || value == null) return false;
        int eq = value.indexOf('=');
        if (eq <= 0) return false;
        String name = value.substring(0, eq).trim();
        return name.equals(WebConfig.cookieName()) || name.equals(org.daemoxcp.web.i18n.I18n.COOKIE);
    }

    private static void sendJsonStatus(HttpExchange exchange, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, b.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(b); }
    }

    // ===================== The root part: serving the socket =====================

    /**
     * The longest body the root part reads for a route (RootChannel.BodyLimit), before reading it: a public route's and
     * an operation's RootChannel.PUBLIC_MAX_BODY, as the web part sends them; a route that is not the root part's the
     * same (it is refused anyway); the others, which need a session, RootChannel.MAX_BODY. Security review 01/12/2026,
     * F57: the root part trusts no web part, not even for the size.
     */
    public long bodyLimit(String route) {
        if (RootChannel.OPERATIONS.contains(route)) return RootChannel.PUBLIC_MAX_BODY;
        Access a = rootAccess.get(route);
        return a == null || a.kind() == Access.Kind.PUBLIC ? RootChannel.PUBLIC_MAX_BODY : RootChannel.MAX_BODY;
    }

    /**
     * The root part: a request the web part forwarded, or one of its operations. A route is served only if it is one
     * of the root part's and the path is exactly the route. The administrator is re-read from
     * the sign-in's database; the root part's own copy of the session (WebSessions.mirror) carries the web part's CSRF
     * token and last confirmation, and the same handler runs with the same checks as on the port: permission,
     * confirmation, CSRF, the handlers' lock.
     */
    public void serveForwarded(RootChannel.Request r, ForwardedExchange exchange) throws IOException {
        if (r.operation()) {
            serveOperation(r, exchange);
            return;
        }
        // The refusals below are in the request's language too: the handler's own (withLanguage) is set only once the
        // session's cookie is there, and before it the console's language answered.
        org.daemoxcp.web.i18n.I18n.setCurrent(r.lang());
        try {
            HttpHandler handler = rootRoutes.get(r.route());
            // The route only at its own path, as on the port (onlyItsPath): until 18/12/2026 the root part took the path
            // when the route was the longest one it began with, so a web part could send "/stats/x" as "/stats".
            if (mode != Mode.ROOT_PART || handler == null || !r.route().equals(r.path())) {
                LOGGER.warning("Root part: forwarded request refused (route " + r.route() + ")");
                sendJsonStatus(exchange, 404, Responses.jsonError("server.access.forbidden"));
                return;
            }
            // The closed list (stage 4): the route's methods, the shape of every value, the strict shape of what goes
            // into a command, a path or a configuration of root's. The reason goes to the log, never the value.
            String refused = RootGate.check(r);
            if (refused != null) {
                LOGGER.warning("Root part: forwarded request refused, " + refused);
                sendJsonStatus(exchange, 400, Responses.jsonError("server.access.badShape"));
                return;
            }
            // Stage 6: the sessions are this process's. A route that needs one is served only with a session of here, the
            // browser's token checked now; nothing the web part could say about who signed in counts. A public route (the
            // sign-in, the logout, the language) goes to its handler, which checks the passkey, the code or the token.
            Access access = rootAccess.get(r.route());
            if (access == null || access.kind() != Access.Kind.PUBLIC) {
                // The request's own mark decides whether it is the administrator's (a page's own refresh is not).
                SessionView.Info session = SessionView.local(r.session(), r.headers().getOrDefault("User-agent", ""), r.clientIp(),
                        WebSessions.activity(exchange));
                if (session == null) {
                    exchange.getResponseHeaders().set(WebSessions.ENDED_HEADER, WebSessions.ENDED);
                    sendJsonStatus(exchange, 401, Responses.jsonError("server.common.sessionExpired"));
                    return;
                }
                ExchangeScope.put(exchange, SessionView.ATTRIBUTE, session);
            }
            exchange.sessionCookie(WebConfig.cookieName(), r.session());
            handler.handle(exchange);
        } finally {
            org.daemoxcp.web.i18n.I18n.clearCurrent();
        }
    }

    /**
     * The root part: what the web part cannot read itself. Each with its own short connections, never the handlers'
     * shared one: an operation does not wait for the handlers' lock, and a sign-in is not held up by a long job.
     */
    private void serveOperation(RootChannel.Request r, ForwardedExchange exchange) throws IOException {
        JSONObject in;
        try {
            in = r.body().length == 0 ? new JSONObject() : new JSONObject(new String(r.body(), StandardCharsets.UTF_8));
        } catch (org.json.JSONException e) {
            sendJsonStatus(exchange, 400, "{\"success\":false}");
            return;
        }
        JSONObject out;
        switch (r.route()) {
            case "/op/web-config" -> out = WebConfig.fromDatabase();
            case "/op/banned" -> {
                // JSON's null when the file could not be read: the web part keeps its list as it was (BannedAddresses).
                String text = org.daemoxcp.web.system.BannedAddresses.fileText();
                out = new JSONObject().put("text", text == null ? JSONObject.NULL : text);
            }
            // Stage 6: the session of a page's request, and the sign-in page's token. Both are this process's.
            case "/op/session" -> out = SessionView.answer(in);
            case "/op/pre-login-token" -> out = new JSONObject().put("token", Login.generatePreLoginCsrfToken());
            default -> {
                sendJsonStatus(exchange, 404, "{\"success\":false}");
                return;
            }
        }
        sendJsonStatus(exchange, 200, out.toString());
    }

    /**
     * An address fail2ban or an administrator banned gets nothing from the panel, sign-in pages included
     * (BannedAddresses): behind Cloudflare's proxy pf only sees Cloudflare's addresses, so its block never stopped the
     * visitor. A 403 that says why and how an administrator frees it, in the panel's language.
     */
    public static HttpHandler refuseBanned(HttpHandler handler) {
        return exchange -> {
            String ip = RequestOrigin.getRealIpAddress(exchange);
            org.daemoxcp.web.system.BannedAddresses.Entry ban = org.daemoxcp.web.system.BannedAddresses.of(ip);
            if (ban == null) {
                handler.handle(exchange);
                return;
            }
            Responses.addSecurityHeaders(exchange);
            String text = I18n.tr(ban.byHand() ? "server.bannedByHand" : "server.banned", java.util.Map.of("ip", ip, "banned", ban.address()));
            boolean api = exchange.getRequestURI().getPath().contains("api") || "POST".equals(exchange.getRequestMethod());
            byte[] body = (api ? new JSONObject().put("success", false).put("error", text).toString()
                    : "<!doctype html><meta charset=\"utf-8\"><title>403</title><p>" + I18n.escapeHtml(text) + "</p>")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", api ? "application/json; charset=utf-8" : "text/html; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(403, body.length);
            try (java.io.OutputStream os = exchange.getResponseBody()) { os.write(body); }
        };
    }

    /**
     * The page and API handlers one at a time. Until 23/11/2026 the server had the default executor,
     * that is a single thread for everything: TLS handshakes, reads, handlers, writes. With Chrome's six parallel
     * connections it got stuck (tested on the VM: the login page stopped halfway, each time on a different file,
     * always after a TLS handshake; not with curl). Now the connections have their own threads (start), and the
     * handlers stay in line as before: they share the database connections and other state, and their
     * concurrency will be revisited with the privilege separation, not here. Static files touch nothing shared
     * and do not wait.
     */
    private static final java.util.concurrent.locks.ReentrantLock HANDLERS = new java.util.concurrent.locks.ReentrantLock(true);

    static HttpHandler oneAtATime(HttpHandler handler) {
        return exchange -> {
            HANDLERS.lock();
            try {
                handler.handle(exchange);
            } finally {
                HANDLERS.unlock();
            }
        };
    }

    /** Whether any thread holds the handlers' lock (the tests). */
    static boolean handlersLocked() {
        return HANDLERS.isLocked();
    }

    /** The handlers' lock let go by this thread: how many holds it had, to take back at the end. */
    static int letGoOfTheLock() {
        int holds = HANDLERS.isHeldByCurrentThread() ? HANDLERS.getHoldCount() : 0;
        for (int i = 0; i < holds; i++) HANDLERS.unlock();
        return holds;
    }

    /**
     * Waiting that touches nothing the handlers share, done without their lock (26/11/2026): a connector's snapshot
     * polled over Connect's REST API and Kafka's tools, which can take minutes on a big database. With the lock held
     * every page and every API of the panel waited behind it, the administrator's other tabs included. The lock is
     * taken again afterwards, as many times as it was held, so the handler ends as it began.
     */
    public static <T> T outsideTheLock(java.util.concurrent.Callable<T> work) throws Exception {
        int holds = HANDLERS.isHeldByCurrentThread() ? HANDLERS.getHoldCount() : 0;
        for (int i = 0; i < holds; i++) HANDLERS.unlock();
        try {
            return work.call();
        } finally {
            for (int i = 0; i < holds; i++) HANDLERS.lock();
        }
    }

    /** {@link #outsideTheLock} for work that throws nothing. */
    public static <T> T unlocked(java.util.function.Supplier<T> work) {
        try {
            return outsideTheLock(work::get);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Routes that read only the jar and never wait for the handlers' lock. Until 01/12/2026 the panel's own scripts and
     * styles (/assets/) and CodeMirror (/cm/) were missing: the sign-in page's files stood in line behind any long
     * handler, and anonymous requests kept the line long (security review, F32).
     */
    static boolean staticAsset(String path) {
        return path.equals("/vendor/") || path.equals("/fa/") || path.equals("/cm/") || path.equals("/assets/") || path.equals("/i18n/");
    }

    /**
     * The language of this request for the messages the server writes (I18n.tr): the cookie or
     * the browser. The choice saved in the account arrives in the cookie with the first page.
     * Public so that the test servers register the handlers the same way as the panel.
     */
    public static HttpHandler withLanguage(HttpHandler handler) {
        return exchange -> {
            org.daemoxcp.web.i18n.I18n.setCurrent(org.daemoxcp.web.i18n.I18n.languageOf(exchange, null));
            try {
                handler.handle(exchange);
            } finally {
                org.daemoxcp.web.i18n.I18n.clearCurrent();
            }
        };
    }

    public void start() {
        // One virtual thread per connection, like the mail panel: TLS handshakes no longer block the
        // other connections (see oneAtATime).
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        LOGGER.info("Server started on port " + port);
    }

    /**
     * Stops the web server.
     * @param delay the maximum time in seconds to wait for exchanges to finish
     */
    public void stop(int delay) {
        LOGGER.info("Stopping server...");
        server.stop(delay);
        LOGGER.info("Server stopped.");
    }

    /**
     * The panel's TLS context: the certificate (with its chain, if the PEM contains it), then the optional
     * CA chain, and the private key. They are read with PemTls, the same code that menu option 2 uses to
     * check them before saving them: what the menu accepts, the server can read.
     *
     * <p>Here there used to be about twenty lines of debug output on System.out (lengths, start of the
     * certificate, key format) at every start, even as a service: removed. An error reaches whoever starts
     * the panel as an exception.
     */
    private static SSLContext createSSLContext(String certContent, String keyContent, String originCertContent) throws Exception {
        List<X509Certificate> certChain = new ArrayList<>(org.daemoxcp.web.security.PemTls.certificates(certContent));

        // The optional CA chain (for example Cloudflare's Origin CA root): an unreadable chain does not stop
        // the panel, which presents itself with the certificate alone; menu option 2 already rejects it before
        // saving it.
        if (originCertContent != null && !originCertContent.trim().isEmpty()) {
            try {
                certChain.addAll(org.daemoxcp.web.security.PemTls.certificates(originCertContent));
            } catch (Exception e) {
                LOGGER.warning("TLS: the CA chain cannot be read, the panel presents its certificate alone: " + e.getMessage());
            }
        }

        PrivateKey privateKey = org.daemoxcp.web.security.PemTls.privateKey(org.daemoxcp.web.security.PemTls.normalize(keyContent));
        java.security.cert.Certificate[] chainArray = certChain.toArray(new java.security.cert.Certificate[0]);

        KeyStore keystore = KeyStore.getInstance(KeyStore.getDefaultType());
        keystore.load(null, null);
        keystore.setKeyEntry("server-key", privateKey, new char[0], chainArray);
        for (int i = 0; i < certChain.size(); i++) {
            keystore.setCertificateEntry("cert-" + i, certChain.get(i));
        }

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keystore, new char[0]);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(keystore);

        // "TLS" with the protocols chosen in the configurator (TLSv1.2 and TLSv1.3): "TLSv1.3" as the context
        // name does not remove 1.2, and it is always there in JDK 25.
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(kmf.getKeyManagers(), tmf.getTrustManagers(), new SecureRandom());
        LOGGER.info("TLS: " + certChain.size() + " certificate(s), " + privateKey.getAlgorithm() + " key");
        return sslContext;
    }

    /** Lines with normal line endings, no spaces at the edges and no empty lines (PemTls.normalize). */
    public static String normalizePEM(String pem) {
        return org.daemoxcp.web.security.PemTls.normalize(pem);
    }

    /** A MySQL database or table name without quotes: ASCII letters, digits, _ and $. */
    public static boolean validMysqlName(String s) {
        return s != null && s.matches("[A-Za-z0-9_$]{1,64}");
    }
    /** "Sync the deletion with Cloudflare" of a virtual host: on unless it was turned off. */
    public static boolean syncCloudflare(String vhost) {
        return !"0".equals(Main.dbManager.setting(org.daemoxcp.web.system.VirtualHost.SYNC_KEY + vhost, "1"));
    }

}