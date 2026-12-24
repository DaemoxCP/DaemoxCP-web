package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsExchange;
import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.security.LoginCodes;
import org.daemoxcp.web.security.PasskeyService;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.daemoxcp.web.handlers.account.Login;

/**
 * Passwordless login and the Account page.
 *
 * There are three ways in:
 *  - with a passkey (WebAuthn, verified by PasskeyService), without typing the username;
 *  - with a one-time code sent to the administrator's email (LoginCodes);
 *  - with a code generated from the server console (java -jar ... --access-code), for the
 *    first login or when the email does not arrive.
 *
 * Requests before login carry a one-time CSRF token (Login.generatePreLoginCsrfToken) in the X-CSRF-Token header:
 * every response hands out a new one. Asking for a code for an email always answers in the
 * same way and in the same time, whether the address belongs to someone or not. After
 * login the session and its CSRF token apply, as in the rest of the panel.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md section 15 (06/12/2026): the token in its header and looked at before the
 * body, which is read no further than MAX_BODY (413 beyond it); the answers JSON never cached; the values exactly as
 * sent (rule r4: an address with a space at its edge is refused, never trimmed), each of its own type; a passkey's name
 * from the profile passkey_name. Until then the token came in the body, read whole before it, the answers could be
 * kept by a cache, the addresses and names were trimmed, and an id written as text or with decimals was taken.
 */
public final class AuthHandlers {

    private AuthHandlers() {}

    private static final Logger LOGGER = Logger.getLogger(AuthHandlers.class.getName());
    /** A passkey's credential, the largest thing asked of these routes, is a few KB: beyond this 413, never read further. */
    static final int MAX_BODY = 32 * 1024;
    /**
     * The minimum response time of "send me a code" and its verification: it does not tell if the address exists.
     * Volatile: read by every code request, lowered by the tests (HandlerStateTest).
     */
    public static volatile long codeRequestMinMs = 900;

    // ===================== Helpers =====================

    /** An answer: JSON with its charset, never cached (rule r15), as every page's. */
    static void send(HttpExchange ex, int status, JSONObject body) throws IOException {
        ExchangeHelpers.json(ex, status, body);
    }

    static JSONObject error(String key) {
        return new JSONObject().put("success", false).put("error", I18n.tr(key));
    }

    /** A text value exactly as sent; "" when it is not there or is not a string (refused by the checks that follow). */
    static String text(JSONObject req, String name) {
        return req.opt(name) instanceof String s ? s : "";
    }

    /** An id written as a whole number; -1 otherwise (text, decimals, missing): until 06/12/2026 "5" and 5.9 were 5. */
    static long id(JSONObject req) {
        Object v = req.opt("id");
        return v instanceof Integer || v instanceof Long ? ((Number) v).longValue() : -1;
    }

    static String userAgent(HttpExchange ex) {
        String ua = ex.getRequestHeaders().getFirst("User-Agent");
        return ua == null ? "" : ua.trim();
    }

    static boolean https(HttpExchange ex) { return ex instanceof HttpsExchange; }

    static String host(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Host");
        return h == null ? "" : h.trim();
    }

    /**
     * The new session after a successful login: cookie and username. The cookie is a browser-session cookie, with no
     * Max-Age (18/12/2026, MAIL-PARITY.md stage 6): the server alone decides when the session ends (half an hour without
     * the administrator, twelve hours at most: WebSessions), and a closed browser forgets it. Until then it lived one
     * hour from the sign-in whatever the administrator did: an hour of work, and the next click led to the sign-in.
     */
    static void startSession(HttpExchange ex, AuthStore.Admin admin) {
        Object[] s = Main.sessionsManager.Add_Session(userAgent(ex), RequestOrigin.getRealIpAddress(ex));
        String name = (String) s[0], value = (String) s[1];
        Main.sessionsManager.setUsername(value, admin.username());
        AuthStore.loginRecorded(admin.id());
        ex.getResponseHeaders().add("Set-Cookie", name + "=" + value + "; Path=/; HttpOnly; SameSite=Strict; Secure");
    }

    /**
     * Where to go after login: whoever has no passkey yet goes to create one. The session's CSRF token is not in the
     * answer: the page goes elsewhere, and the next page carries its own (until 06/12/2026 it was sent here too).
     */
    static JSONObject loggedIn(AuthStore.Admin admin) {
        boolean noPasskey = AuthStore.passkeysOf(admin.id()).isEmpty();
        return new JSONObject().put("success", true).put("redirect", noPasskey ? "/account?setup=passkey" : "/home");
    }

    /**
     * Waits until codeRequestMinMs from start: the response does not tell how much work there was. The wait is done
     * without the handlers' lock (SSLWebServer.outsideTheLock): until 01/12/2026 it slept holding it, and a few
     * anonymous code requests a second kept every page of the panel waiting behind them (security review, F15). The
     * lock is taken back afterwards on both paths alike, so the time still says nothing.
     */
    static void padTo(long start) throws Exception {
        long wait = codeRequestMinMs - (System.currentTimeMillis() - start);
        if (wait > 0) SSLWebServer.outsideTheLock(() -> { Thread.sleep(wait); return null; });
    }

    // ===================== Before login =====================

    /**
     * A handler before login: the Host (another one: 421), POST only (405 with Allow), the one-time CSRF token in
     * the X-CSRF-Token header before the body, the body up to MAX_BODY. Every answer after the method carries the next
     * token: the one sent is used up, even by a refusal.
     */
    private abstract static class PreLogin implements HttpHandler {
        @Override
        public final void handle(HttpExchange ex) throws IOException {
            Responses.addSecurityHeaders(ex);
            try {
                if (!HostCheck.check_host(ex)) { HostCheck.refuse(ex); return; }
                if (!ExchangeHelpers.only(ex, "POST")) return;
                if (!Login.validatePreLoginCsrfToken(ex.getRequestHeaders().getFirst("X-CSRF-Token"))) {
                    org.daemoxcp.web.system.AuthLog.csrfFailure(RequestOrigin.getRealIpAddress(ex));
                    reply(ex, 403, error("server.login.csrf"));
                    return;
                }
                JSONObject req;
                try {
                    req = ExchangeHelpers.jsonBody(ex, MAX_BODY);
                } catch (org.json.JSONException e) {
                    reply(ex, 400, error("server.common.badRequest"));
                    return;
                }
                if (req == null) { reply(ex, 413, error("server.common.tooLarge")); return; }
                handle(ex, req);
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Login request failed", e);
                if (ex.getResponseCode() < 0) {
                    try { reply(ex, 500, error("server.common.internalError")); } catch (Exception ignored) { /* the client went away */ }
                }
            }
        }

        abstract void handle(HttpExchange ex, JSONObject req) throws Exception;

        /** An answer before login, with the token for the next request. */
        static void reply(HttpExchange ex, int status, JSONObject body) throws IOException {
            send(ex, status, body.put("csrf_token", Login.generatePreLoginCsrfToken()));
        }
    }

    /** POST /api/passkeys/authenticate-options: the challenge for passkey login. */
    public static class PasskeyLoginOptions extends PreLogin {
        @Override
        void handle(HttpExchange ex, JSONObject req) throws Exception {
            try {
                PasskeyService.Started s = PasskeyService.startLogin(PasskeyService.rpId(host(ex)), PasskeyService.origin(https(ex), host(ex)));
                reply(ex, 200, new JSONObject().put("success", true).put("request", s.requestId())
                        .put("options", new JSONObject(s.optionsJson())));
            } catch (PasskeyService.PasskeyException e) {
                reply(ex, 400, error(e.key()));
            }
        }
    }

    /** POST /api/passkeys/authenticate: the authenticator's response; if it is valid, the session. */
    public static class PasskeyLogin extends PreLogin {
        @Override
        void handle(HttpExchange ex, JSONObject req) throws Exception {
            JSONObject credential = req.optJSONObject("credential");
            if (credential == null) { reply(ex, 400, error("server.common.missingData")); return; }
            try {
                AuthStore.Admin admin = PasskeyService.finishLogin(text(req, "request"), credential.toString());
                LOGGER.info("Passkey login for " + admin.username() + " from " + RequestOrigin.getRealIpAddress(ex));
                org.daemoxcp.web.system.AuthLog.success("passkey", RequestOrigin.getRealIpAddress(ex), admin.username());
                startSession(ex, admin);
                send(ex, 200, loggedIn(admin));
            } catch (PasskeyService.PasskeyException e) {
                LOGGER.info("Passkey login refused from " + RequestOrigin.getRealIpAddress(ex));
                org.daemoxcp.web.system.AuthLog.failure("passkey", RequestOrigin.getRealIpAddress(ex));
                reply(ex, 401, error(e.key()));
            }
        }
    }

    /** POST /api/login/code/request: "send me a code". The same response for every valid address. */
    public static class EmailCodeRequest extends PreLogin {
        @Override
        void handle(HttpExchange ex, JSONObject req) throws Exception {
            long start = System.currentTimeMillis();
            String email = text(req, "email");
            if (!org.daemoxcp.web.system.SmtpClient.isValidEmail(email)) {
                reply(ex, 400, error("server.login.code.badEmail"));
                return;
            }
            LoginCodes.requestEmailLogin(email, RequestOrigin.getRealIpAddress(ex));
            padTo(start);
            reply(ex, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.login.code.sent")));
        }
    }

    /** POST /api/login/code/verify: email and code; if they are right, the session. */
    public static class EmailCodeVerify extends PreLogin {
        @Override
        void handle(HttpExchange ex, JSONObject req) throws Exception {
            long start = System.currentTimeMillis();
            String ip = RequestOrigin.getRealIpAddress(ex);
            Optional<AuthStore.Admin> admin = LoginCodes.verifyEmailLogin(text(req, "email"), text(req, "code"), ip);
            // An address nobody owns does not touch the database, a real one does: the same time for both.
            padTo(start);
            if (admin.isEmpty()) {
                LOGGER.info("Email code refused from " + ip);
                org.daemoxcp.web.system.AuthLog.failure("email", ip);
                reply(ex, 401, error("server.login.code.wrong"));
                return;
            }
            LOGGER.info("Email code login for " + admin.get().username() + " from " + ip);
            org.daemoxcp.web.system.AuthLog.success("email", ip, admin.get().username());
            startSession(ex, admin.get());
            send(ex, 200, loggedIn(admin.get()));
        }
    }

    /** POST /api/login/console/verify: the code generated on the server. */
    public static class ConsoleCodeVerify extends PreLogin {
        @Override
        void handle(HttpExchange ex, JSONObject req) throws Exception {
            String ip = RequestOrigin.getRealIpAddress(ex);
            Optional<AuthStore.Admin> admin = LoginCodes.verifyConsoleCode(text(req, "code"), ip);
            if (admin.isEmpty()) {
                LOGGER.info("Console code refused from " + ip);
                org.daemoxcp.web.system.AuthLog.failure("console", ip);
                reply(ex, 401, error("server.login.code.wrong"));
                return;
            }
            LOGGER.info("Console code login for " + admin.get().username() + " from " + ip);
            org.daemoxcp.web.system.AuthLog.success("console", ip, admin.get().username());
            startSession(ex, admin.get());
            send(ex, 200, loggedIn(admin.get()));
        }
    }

    // ===================== After login: the Account page =====================

    /**
     * A handler for those with a session, in the pages' frame (ExchangeHelpers.serve: Host, session 401, method 405 with
     * Allow, 500 without the exception's text); the session's administrator still there; a change wants the session's
     * token in the X-CSRF-Token header, looked at before the body.
     */
    private abstract static class Authenticated implements HttpHandler {
        private final String method;
        Authenticated(String method) { this.method = method; }

        @Override
        public final void handle(HttpExchange ex) throws IOException {
            ExchangeHelpers.serve(ex, LOGGER, sid -> {
                Optional<AuthStore.Admin> admin = AuthStore.adminByUsername(Main.sessionsManager.getUsername(sid));
                if (admin.isEmpty()) { ExchangeHelpers.fail(ex, 401, "server.common.unauthorized"); return; }
                JSONObject req = new JSONObject();
                if (!"GET".equals(method)) {
                    if (!ExchangeHelpers.csrf(ex, sid)) return;
                    req = ExchangeHelpers.request(ex, MAX_BODY);
                    if (req == null) return;
                }
                handle(ex, sid, admin.get(), req);
            }, method);
        }

        abstract void handle(HttpExchange ex, String sessionId, AuthStore.Admin admin, JSONObject req) throws Exception;
    }

    /** GET /api/account: name, login email and passkeys of the logged-in administrator. */
    public static class AccountInfo extends Authenticated {
        public AccountInfo() { super("GET"); }

        @Override
        void handle(HttpExchange ex, String sid, AuthStore.Admin admin, JSONObject req) throws Exception {
            // Passkeys that could not be read are the panel's error, not "no passkey" (until 18/12/2026).
            List<AuthStore.Passkey> read = AuthStore.passkeysRead(admin.id());
            if (read == null) {
                send(ex, 500, error("server.common.internalError"));
                return;
            }
            JSONArray keys = new JSONArray();
            for (AuthStore.Passkey p : read)
                keys.put(new JSONObject().put("id", p.id()).put("name", p.name() == null ? "" : p.name())
                        .put("created_at", p.createdAt() == null ? "" : p.createdAt())
                        .put("last_used_at", p.lastUsedAt() == null ? "" : p.lastUsedAt())
                        .put("rp_id", p.rpId()));
            // The ways to sign in, for the Home's notice (home.js, checkSignIn): the address of this request (a passkey
            // works only on the address it was made for) and whether a code by email can be sent at all.
            String address = PasskeyService.rpId(host(ex));
            send(ex, 200, new JSONObject().put("success", true).put("username", admin.username())
                    .put("email", admin.email()).put("passkeys", keys)
                    .put("passkeysAvailable", address != null).put("address", address == null ? "" : address)
                    .put("smtpConfigured", WebConfig.smtpConfigured())
                    .put("canSetSmtp", AuthStore.may(admin, Routes.SETTINGS)));
        }
    }

    /**
     * GET /api/session: "Stay signed in" in the warning before the session ends for inactivity (panel-session.js). A
     * request of the administrator's and nothing else: the root part found the session and moved its last activity
     * before this handler (SessionView.local), as for every request that is not a page's own refresh. The answer says
     * how long a session may stay without activity, for the page's count.
     */
    public static class SessionStay extends Authenticated {
        public SessionStay() { super("GET"); }

        @Override
        void handle(HttpExchange ex, String sid, AuthStore.Admin admin, JSONObject req) throws Exception {
            send(ex, 200, new JSONObject().put("success", true).put("idle_seconds", WebSessions.IDLE_SECONDS));
        }
    }

    /** POST /api/account/email/request: a code to the new address. */
    public static class EmailChangeRequest extends Authenticated {
        public EmailChangeRequest() { super("POST"); }

        @Override
        void handle(HttpExchange ex, String sid, AuthStore.Admin admin, JSONObject req) throws Exception {
            String email = text(req, "email");
            switch (LoginCodes.requestEmailChange(admin, email, RequestOrigin.getRealIpAddress(ex))) {
                case SENT -> send(ex, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.account.email.codeSent")));
                case INVALID -> send(ex, 400, error("server.login.code.badEmail"));
                case TAKEN -> send(ex, 409, error("server.account.email.taken"));
                case LIMIT -> send(ex, 429, error("server.account.email.limit"));
            }
        }
    }

    /** POST /api/account/email/confirm: the code that arrived at the new address. */
    public static class EmailChangeConfirm extends Authenticated {
        public EmailChangeConfirm() { super("POST"); }

        @Override
        void handle(HttpExchange ex, String sid, AuthStore.Admin admin, JSONObject req) throws Exception {
            if (!LoginCodes.confirmEmailChange(admin, text(req, "code"))) {
                send(ex, 400, error("server.login.code.wrong"));
                return;
            }
            LOGGER.info("Login email changed for " + admin.username());
            send(ex, 200, new JSONObject().put("success", true).put("email", AuthStore.adminById(admin.id()).map(AuthStore.Admin::email).orElse("")));
        }
    }

    /** POST /api/passkeys/register-options: the request to create a passkey. */
    public static class PasskeyRegisterOptions extends Authenticated {
        public PasskeyRegisterOptions() { super("POST"); }

        @Override
        void handle(HttpExchange ex, String sid, AuthStore.Admin admin, JSONObject req) throws Exception {
            try {
                PasskeyService.Started s = PasskeyService.startRegistration(admin, sid,
                        PasskeyService.rpId(host(ex)), PasskeyService.origin(https(ex), host(ex)));
                send(ex, 200, new JSONObject().put("success", true).put("request", s.requestId()).put("options", new JSONObject(s.optionsJson())));
            } catch (PasskeyService.PasskeyException e) {
                send(ex, 400, error(e.key()));
            }
        }
    }

    /** POST /api/passkeys/register: the passkey created by the authenticator, verified and saved. */
    public static class PasskeyRegister extends Authenticated {
        public PasskeyRegister() { super("POST"); }

        @Override
        void handle(HttpExchange ex, String sid, AuthStore.Admin admin, JSONObject req) throws Exception {
            JSONObject credential = req.optJSONObject("credential");
            if (credential == null) { send(ex, 400, error("server.common.missingData")); return; }
            // No name given: "Passkey". A name given is taken exactly as written, or refused (rule r4, profile
            // passkey_name: InputProfiles, which account.html's field takes too).
            String name = req.has("name") ? (req.opt("name") instanceof String s ? s : null) : "";
            if (name != null && name.isEmpty()) name = "Passkey";
            if (!org.daemoxcp.web.security.InputProfiles.PASSKEY_NAME.fits(name)) {
                send(ex, 400, error("server.account.passkey.badName"));
                return;
            }
            try {
                PasskeyService.finishRegistration(text(req, "request"), sid, credential.toString(), name);
                LOGGER.info("Passkey registered for " + admin.username());
                send(ex, 200, new JSONObject().put("success", true));
            } catch (PasskeyService.PasskeyException e) {
                send(ex, 400, error(e.key()));
            }
        }
    }

    /** POST /api/passkeys/delete: removes a passkey. Not the last one, if there is no email to log in with. */
    public static class PasskeyDelete extends Authenticated {
        public PasskeyDelete() { super("POST"); }

        @Override
        void handle(HttpExchange ex, String sid, AuthStore.Admin admin, JSONObject req) throws Exception {
            long id = id(req);
            if (AuthStore.passkeysOf(admin.id()).size() <= 1 && !admin.hasEmail()) {
                send(ex, 409, error("server.account.passkey.lastOne"));
                return;
            }
            if (!AuthStore.deletePasskey(id, admin.id())) { send(ex, 404, error("server.account.badId")); return; }
            LOGGER.info("Passkey " + id + " removed by " + admin.username());
            send(ex, 200, new JSONObject().put("success", true));
        }
    }

    /**
     * POST /api/stepup: confirming who you are before a dangerous operation (Access.CONFIRMED), as in DaemoxCP Mail.
     * The confirmation lasts Access.CONFIRMATION_SECONDS for this session only. With the passkey, with a code by
     * email, or with a code from the server console (java -jar daemoxcp-web.jar --access-code): only the
     * administrator of this session's passkeys and codes count. A failure is a failed sign-in for fail2ban.
     *
     *  {action: passkey_options} -> {request, options}; {action: passkey_verify, request, credential}
     *  {action: code_request} -> a code to the account's email; {action: code_verify, code}
     *  {action: console_verify, code}
     */
    public static class StepUp extends Authenticated {
        public StepUp() { super("POST"); }

        @Override
        void handle(HttpExchange ex, String sid, AuthStore.Admin admin, JSONObject req) throws Exception {
            String ip = RequestOrigin.getRealIpAddress(ex);
            switch (text(req, "action")) {
                case "passkey_options" -> {
                    try {
                        PasskeyService.Started st = PasskeyService.startStepUp(admin, sid, PasskeyService.rpId(host(ex)),
                                PasskeyService.origin(https(ex), host(ex)));
                        send(ex, 200, new JSONObject().put("success", true).put("request", st.requestId())
                                .put("options", new JSONObject(st.optionsJson())));
                    } catch (PasskeyService.PasskeyException e) {
                        send(ex, 400, error(e.key()));
                    }
                }
                case "passkey_verify" -> {
                    JSONObject credential = req.optJSONObject("credential");
                    if (credential == null) { send(ex, 400, error("server.common.missingData")); return; }
                    try {
                        PasskeyService.finishStepUp(text(req, "request"), sid, admin.id(), credential.toString());
                        confirmed(ex, sid, admin, "passkey", ip);
                    } catch (PasskeyService.PasskeyException e) {
                        refused(ex, "stepup-passkey", ip, e.key());
                    }
                }
                case "code_request" -> {
                    if (!admin.hasEmail()) { send(ex, 409, error("server.stepUp.noEmail")); return; }
                    if (!LoginCodes.requestStepUp(admin, ip)) {
                        org.daemoxcp.web.system.AuthLog.codeRequestRefused(ip);
                        send(ex, 429, error("server.stepUp.codeLimit"));
                        return;
                    }
                    send(ex, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.stepUp.codeSent")));
                }
                case "code_verify" -> {
                    if (LoginCodes.verifyStepUp(admin, text(req, "code"), ip)) confirmed(ex, sid, admin, "email", ip);
                    else refused(ex, "stepup-email", ip, "server.stepUp.codeWrong");
                }
                case "console_verify" -> {
                    if (LoginCodes.verifyConsoleStepUp(admin, text(req, "code"), ip)) confirmed(ex, sid, admin, "console", ip);
                    else refused(ex, "stepup-console", ip, "server.stepUp.codeWrong");
                }
                default -> send(ex, 400, error("server.common.unknownRequest"));
            }
        }

        private static void confirmed(HttpExchange ex, String sid, AuthStore.Admin admin, String method, String ip) throws IOException {
            Main.sessionsManager.markReauthenticated(sid);
            LOGGER.info("Identity confirmed with " + method + " by " + admin.username() + " from " + ip);
            send(ex, 200, new JSONObject().put("success", true).put("seconds", Access.CONFIRMATION_SECONDS));
        }

        private static void refused(HttpExchange ex, String method, String ip, String key) throws IOException {
            LOGGER.info("Identity confirmation refused (" + method + ") from " + ip);
            org.daemoxcp.web.system.AuthLog.failure(method, ip);
            send(ex, 401, error(key));
        }
    }

    // ===================== The administrators =====================

    /**
     * /api/admins: the administrators. It needs admins.manage (only the superadmin): Access checks
     * it before this point, and it is required here too, for a handler registered without Access.
     *
     * No password: a new administrator has a name, an email and a role, and logs in with a
     * code sent to that email, then registers a passkey. Nobody changes or removes themselves,
     * and the last superadmin cannot be demoted or removed: what would be left is a panel that
     * nobody can administer any more.
     *
     *  GET  -> {admins: [...]}
     *  POST {action: create, username, email, role} | {action: update, id, role, email} | {action: delete, id}
     */
    public static class AdminsApi implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            ExchangeHelpers.serve(ex, LOGGER, sid -> {
                String ip = RequestOrigin.getRealIpAddress(ex);
                Optional<AuthStore.Admin> me = AuthStore.adminByUsername(Main.sessionsManager.getUsername(sid));
                if (me.isEmpty()) { ExchangeHelpers.fail(ex, 401, "server.common.unauthorized"); return; }
                if (!AuthStore.may(me.get(), "admins.manage")) {
                    send(ex, 403, error("server.access.forbidden").put("forbidden", true));
                    return;
                }
                if ("GET".equals(ex.getRequestMethod())) {
                    JSONObject all = list(me.get());
                    if (all == null) send(ex, 500, error("server.common.internalError"));
                    else send(ex, 200, all);
                    return;
                }
                if (!ExchangeHelpers.csrf(ex, sid)) return;
                JSONObject req = ExchangeHelpers.request(ex, MAX_BODY);
                if (req == null) return;
                switch (text(req, "action")) {
                    case "create" -> create(ex, me.get(), req, ip);
                    case "update" -> update(ex, me.get(), req, ip);
                    case "delete" -> delete(ex, me.get(), req, ip);
                    default -> send(ex, 400, error("server.admins.unknownAction"));
                }
            }, "GET", "POST");
        }

        private static JSONObject list(AuthStore.Admin me) {
            JSONArray admins = new JSONArray();
            // An unreadable table is the panel's error (null here), not an empty list; a count not read is null, shown
            // as "-" (MAIL-PARITY.md stage 6, until 18/12/2026 an empty list and 0).
            List<AuthStore.Admin> all = AuthStore.adminsRead();
            if (all == null) return null;
            for (AuthStore.Admin a : all) {
                List<AuthStore.Passkey> keys = AuthStore.passkeysRead(a.id());
                admins.put(new JSONObject().put("id", a.id()).put("username", a.username())
                        .put("role", a.role() == null ? "" : a.role())
                        .put("email", a.email())
                        .put("passkeys", keys == null ? JSONObject.NULL : keys.size())
                        .put("created_at", iso(a.createdAt()))
                        .put("last_login", iso(a.lastLogin()))
                        .put("is_current", a.id() == me.id()));
            }
            return new JSONObject().put("success", true).put("admins", admins).put("roles", new JSONArray(AuthStore.ROLES));
        }

        /** A date from the column (UTC, "yyyy-MM-dd HH:mm:ss") as ISO with Z, shown by the page in the browser's time zone. */
        public static String iso(String utc) {
            if (utc == null || !utc.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")) return "";
            return utc.replace(' ', 'T') + "Z";
        }

        private static boolean validEmail(String email) {
            return email.length() <= 254 && org.daemoxcp.web.system.SmtpClient.isValidEmail(email);
        }

        private static void create(HttpExchange ex, AuthStore.Admin me, JSONObject req, String ip) throws IOException {
            String username = text(req, "username");
            String email = text(req, "email");
            String role = text(req, "role");
            if (!SecurityUtils.isValidUsername(username)) { send(ex, 400, error("server.admins.badUsername")); return; }
            if (!validEmail(email)) { send(ex, 400, error("server.login.code.badEmail")); return; }
            if (!AuthStore.ROLES.contains(role)) { send(ex, 400, error("server.admins.badRole")); return; }
            AuthStore.Created created = AuthStore.createAdmin(username, email, role);
            switch (created.result()) {
                case CREATED -> {
                    AuthStore.audit(me.username(), "ADMIN_CREATED", "admin_id=" + created.id() + " role=" + role, ip);
                    LOGGER.info("Administrator " + created.id() + " (" + role + ") created by " + me.username());
                    send(ex, 200, new JSONObject().put("success", true).put("id", created.id()));
                }
                case NAME_TAKEN -> send(ex, 409, error("server.admins.usernameTaken"));
                case EMAIL_TAKEN -> send(ex, 409, error("server.account.email.taken"));
                default -> send(ex, 500, error("server.common.internalError"));
            }
        }

        private static void update(HttpExchange ex, AuthStore.Admin me, JSONObject req, String ip) throws IOException {
            long id = id(req);
            String role = text(req, "role");
            String email = text(req, "email");
            Optional<AuthStore.Admin> target = AuthStore.adminById(id);
            if (target.isEmpty()) { send(ex, 404, error("server.account.badId")); return; }
            if (!AuthStore.ROLES.contains(role)) { send(ex, 400, error("server.admins.badRole")); return; }
            if (id == me.id()) { send(ex, 409, error("server.admins.notSelf")); return; }
            if (!email.isEmpty() && !validEmail(email)) { send(ex, 400, error("server.login.code.badEmail")); return; }
            boolean newEmail = !email.isEmpty() && !email.equalsIgnoreCase(target.get().email());
            // Role and address in one transaction; the last superadmin kept by the statement itself (AuthStore).
            if (!changed(ex, AuthStore.updateAdmin(id, role, newEmail ? email : ""))) return;
            AuthStore.audit(me.username(), "ADMIN_UPDATED", "admin_id=" + id + " role=" + role + (newEmail ? " email_changed" : ""), ip);
            LOGGER.info("Administrator " + id + " updated by " + me.username() + " (role " + role + ")");
            send(ex, 200, new JSONObject().put("success", true));
        }

        /** True when the change was made; otherwise its refusal said: the last superadmin 409, gone in between 404. */
        static boolean changed(HttpExchange ex, AuthStore.Change done) throws IOException {
            switch (done) {
                case DONE -> { return true; }
                case LAST_SUPERADMIN -> send(ex, 409, error("server.admins.lastSuperadmin"));
                case EMAIL_TAKEN -> send(ex, 409, error("server.account.email.taken"));
                case NOT_FOUND -> send(ex, 404, error("server.account.badId"));
                default -> send(ex, 500, error("server.common.internalError"));
            }
            return false;
        }

        private static void delete(HttpExchange ex, AuthStore.Admin me, JSONObject req, String ip) throws IOException {
            long id = id(req);
            Optional<AuthStore.Admin> target = AuthStore.adminById(id);
            if (target.isEmpty()) { send(ex, 404, error("server.account.badId")); return; }
            if (id == me.id()) { send(ex, 409, error("server.admins.notSelf")); return; }
            if (!changed(ex, AuthStore.deleteAdmin(id))) return;
            // Whoever was logged in with that name is out now, not when the session expires.
            int closed = Main.sessionsManager.removeSessionsOf(target.get().username());
            AuthStore.audit(me.username(), "ADMIN_DELETED", "admin_id=" + id + " sessions_closed=" + closed, ip);
            LOGGER.info("Administrator " + id + " deleted by " + me.username() + ", " + closed + " session(s) closed");
            send(ex, 200, new JSONObject().put("success", true));
        }
    }
}
