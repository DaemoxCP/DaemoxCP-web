package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.handlers.account.Login;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.system.FakeExchange;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The sign-in, the Account page, the confirmation of who you are, the administrators and the language (AuthHandlers,
 * PageRenderer) in the pages' shape (PAGES-SHAPE.md section 15), through the real handlers and real sessions: a Host
 * that is not the panel's closed with no answer, before anything else (a token not used up); another method 405 with
 * Allow, in the panel's language; the token in the X-CSRF-Token header, looked at before the body, a
 * token in the body refused; the body read no further than its bound (413); a body that is not JSON 400; every answer
 * JSON with its charset, never cached; the values exactly as sent and of their type (rule r4: an address or a name with
 * a space at its edge refused, an id written as text or with decimals not taken); a passkey's name from the profile
 * passkey_name; before login every answer, a refusal too, carries the next one-time token. And in the sources: the
 * pages send no token in a body and trim nothing they send, and the page's passkey name is the server's.
 *
 * Until 06/12/2026 the token came in the body, read whole before it (cut at 4 KB for the language), a body too large
 * was a 400, the language's refusals were in English, the answers could be kept by a cache, the addresses and names
 * were trimmed, a passkey's name was up to 40 with ( ), and an id "5" or 5.9 was 5.
 *
 * From a folder that links src/, with a database/ folder of its own:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.AuthShapeTest
 */
public class AuthShapeTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;
    /** The bounds, written here and not read from the classes they check. */
    static final int AUTH_BOUND = 32 * 1024, LANGUAGE_BOUND = 1000;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static String prefix;

    static String session(String username) {
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, username);
        return sid;
    }

    static FakeExchange call(HttpHandler h, String method, String path, String body, String sid, String token) throws Exception {
        FakeExchange e = new FakeExchange(method, path, body);
        if (sid != null) e.requestHeaders.add("Cookie", prefix + "=" + sid);
        if (token != null) e.withToken(token);
        return FakeExchange.run(h, e);
    }

    /** A request as call() makes it, to a Host that is not the panel's. */
    static FakeExchange elsewhere(HttpHandler h, String path, String body, String sid, String token) throws Exception {
        FakeExchange e = new FakeExchange("POST", path, body);
        if (sid != null) e.requestHeaders.add("Cookie", prefix + "=" + sid);
        if (token != null) e.withToken(token);
        e.requestHeaders.set("Host", "attacker.example.net");
        return FakeExchange.run(h, e);
    }

    static String error(FakeExchange e) {
        try { return e.json().optString("error"); } catch (Exception x) { return "(not JSON: " + e.text() + ")"; }
    }

    static boolean jsonNoStore(FakeExchange e) {
        return "application/json; charset=utf-8".equalsIgnoreCase(e.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(e.responseHeaders.getFirst("Cache-Control"));
    }

    static String big(int bytes) {
        return "{\"x\":\"" + "a".repeat(bytes) + "\"}";
    }

    /** An address of this length (at least 140): 64 characters before the @, labels of 63 at most after it. */
    static String address(int length) {
        String domain = "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(length - 65 - 63 - 1 - 63 - 1 - 4) + ".org";
        return "a".repeat(64) + "@" + domain;
    }

    static boolean newToken(FakeExchange e) {
        try { return e.json().optString("csrf_token").length() >= 32; } catch (Exception x) { return false; }
    }

    public static void main(String[] args) throws Exception {
        org.daemoxcp.web.security.TestHooks.secretsIn(Paths.get("config"));
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();
        Main.sessionsManager = new WebSessions();
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(OUT);
        I18n.setCurrent("en");
        AuthHandlers.codeRequestMinMs = 0;
        long bossId = AuthStore.createAdmin("shaper");
        AuthStore.setEmail(bossId, "shaper@example.org");

        preLogin();
        authenticated();
        waysToSignIn();
        admins(bossId);
        language();
        dictionary();
        sources();

        OUT.println(failures == 0 ? "\nALL OK" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    // ===================== Before login =====================

    static void preLogin() throws Exception {
        OUT.println("== Before login: the one-time token in its header, before the body ==");
        Map<String, HttpHandler> routes = new LinkedHashMap<>();
        routes.put("/api/passkeys/authenticate-options", new AuthHandlers.PasskeyLoginOptions());
        routes.put("/api/passkeys/authenticate", new AuthHandlers.PasskeyLogin());
        routes.put("/api/login/code/request", new AuthHandlers.EmailCodeRequest());
        routes.put("/api/login/code/verify", new AuthHandlers.EmailCodeVerify());
        routes.put("/api/login/console/verify", new AuthHandlers.ConsoleCodeVerify());
        for (var r : routes.entrySet()) {
            String path = r.getKey();
            HttpHandler h = r.getValue();
            OUT.println(" " + path);
            FakeExchange s = call(h, "GET", path, null, null, Login.generatePreLoginCsrfToken());
            check("GET: 405 with Allow POST, in the panel's language, JSON never cached", s.status == 405
                    && "POST".equals(s.responseHeaders.getFirst("Allow")) && error(s).equals(I18n.tr("server.common.methodNotAllowed"))
                    && jsonNoStore(s));
            String kept = Login.generatePreLoginCsrfToken();
            s = elsewhere(h, path, "x", null, kept);
            check("another Host: closed, no answer at all, its token not used up", s.closed && s.status == -1 && s.text().isEmpty()
                    && call(h, "POST", path, "x", null, kept).status == 400);
            s = call(h, "POST", path, big(1_000_000), null, null);
            int unread = s.getRequestBody().available();
            check("no token: 403 in the panel's language, the body not read (" + unread + " bytes left), a new token", s.status == 403
                    && error(s).equals(I18n.tr("server.login.csrf")) && unread > 999_000 && newToken(s) && jsonNoStore(s));
            String token = Login.generatePreLoginCsrfToken();
            s = call(h, "POST", path, new JSONObject().put("csrf_token", token).toString(), null, null);
            check("a good token in the body, not in its header: 403", s.status == 403);
            token = Login.generatePreLoginCsrfToken();
            s = call(h, "POST", path, big(1_000_000), null, token);
            unread = s.getRequestBody().available();
            check("a body of 1 MB: 413, read no further than its bound (" + unread + " bytes left), a new token", s.status == 413
                    && error(s).equals(I18n.tr("server.common.tooLarge")) && unread > 1_000_000 - AUTH_BOUND - 10 && newToken(s) && jsonNoStore(s));
            check("  the token used up by the refusal", call(h, "POST", path, "{}", null, token).status == 403);
            s = call(h, "POST", path, big(AUTH_BOUND - 10), null, Login.generatePreLoginCsrfToken());
            check("a body at its bound: read (" + s.status + ", not 413)", s.status != 413 && s.status != 403);
            s = call(h, "POST", path, "email=x", null, Login.generatePreLoginCsrfToken());
            check("a body that is not JSON: 400 in the panel's language, a new token", s.status == 400
                    && error(s).equals(I18n.tr("server.common.badRequest")) && newToken(s));
        }
        HttpHandler request = routes.get("/api/login/code/request");
        for (String bad : new String[] { " shaper@example.org", "shaper@example.org ", "shaper@example.org\n" }) {
            FakeExchange s = call(request, "POST", "/api/login/code/request", new JSONObject().put("email", bad).toString(), null,
                    Login.generatePreLoginCsrfToken());
            check("the address \"" + bad.replace("\n", "\\n") + "\": 400, never trimmed", s.status == 400
                    && error(s).equals(I18n.tr("server.login.code.badEmail")) && newToken(s));
        }
        FakeExchange s = call(request, "POST", "/api/login/code/request", new JSONObject().put("email", address(255)).toString(), null,
                Login.generatePreLoginCsrfToken());
        check("an address of 255 characters: 400 (an address has 254 at most)", address(255).length() == 255 && s.status == 400
                && error(s).equals(I18n.tr("server.login.code.badEmail")) && newToken(s));
        s = call(request, "POST", "/api/login/code/request", new JSONObject().put("email", address(254)).toString(), null,
                Login.generatePreLoginCsrfToken());
        check("  of 254: taken (" + s.status + ")", s.status == 200);
        s = call(request, "POST", "/api/login/code/request", new JSONObject().put("email", 12345).toString(), null,
                Login.generatePreLoginCsrfToken());
        check("an address that is a number: 400", s.status == 400);
        s = call(request, "POST", "/api/login/code/request", new JSONObject().put("email", "nobody@example.org").toString(), null,
                Login.generatePreLoginCsrfToken());
        check("a good request: 200 with the next token, JSON never cached", s.status == 200 && newToken(s) && jsonNoStore(s));
    }

    // ===================== With a session =====================

    static void authenticated() throws Exception {
        OUT.println("\n== With a session: the pages' frame ==");
        String sid = session("shaper");
        String csrf = Main.sessionsManager.getCsrfToken(sid);
        record Route(String path, String method, HttpHandler handler) {}
        Route[] routes = {
                new Route("/api/account", "GET", new AuthHandlers.AccountInfo()),
                new Route("/api/account/email/request", "POST", new AuthHandlers.EmailChangeRequest()),
                new Route("/api/account/email/confirm", "POST", new AuthHandlers.EmailChangeConfirm()),
                new Route("/api/passkeys/register-options", "POST", new AuthHandlers.PasskeyRegisterOptions()),
                new Route("/api/passkeys/register", "POST", new AuthHandlers.PasskeyRegister()),
                new Route("/api/passkeys/delete", "POST", new AuthHandlers.PasskeyDelete()),
                new Route("/api/stepup", "POST", new AuthHandlers.StepUp()) };
        for (Route r : routes) {
            OUT.println(" " + r.method() + " " + r.path());
            FakeExchange s = call(r.handler(), r.method(), r.path(), r.method().equals("GET") ? null : "{}", null, csrf);
            check("without a session: 401 in the panel's language", s.status == 401 && error(s).equals(I18n.tr("server.common.unauthorized"))
                    && jsonNoStore(s));
            String other = r.method().equals("GET") ? "POST" : "GET";
            s = call(r.handler(), other, r.path(), other.equals("GET") ? null : "{}", sid, csrf);
            check(other + ": 405 with Allow " + r.method() + ", in the panel's language", s.status == 405
                    && r.method().equals(s.responseHeaders.getFirst("Allow")) && error(s).equals(I18n.tr("server.common.methodNotAllowed")));
            if (r.method().equals("GET")) {
                s = call(r.handler(), "GET", r.path(), null, sid, null);
                check("read without a token: 200, JSON never cached", s.status == 200 && jsonNoStore(s));
                continue;
            }
            s = call(r.handler(), "POST", r.path(), big(1_000_000), sid, null);
            int unread = s.getRequestBody().available();
            check("no token: 403 in the panel's language, the body not read (" + unread + " bytes left)", s.status == 403
                    && error(s).equals(I18n.tr("server.common.invalidToken")) && unread > 999_000);
            s = call(r.handler(), "POST", r.path(), new JSONObject().put("csrf_token", csrf).toString(), sid, null);
            check("the session's token in the body, not in its header: 403", s.status == 403);
            s = call(r.handler(), "POST", r.path(), "{}", sid, Login.generatePreLoginCsrfToken());
            check("a token before login, not the session's: 403", s.status == 403);
            s = call(r.handler(), "POST", r.path(), big(1_000_000), sid, csrf);
            unread = s.getRequestBody().available();
            check("a body of 1 MB: 413, read no further than its bound (" + unread + " bytes left)", s.status == 413
                    && error(s).equals(I18n.tr("server.common.tooLarge")) && unread > 1_000_000 - AUTH_BOUND - 10);
            s = call(r.handler(), "POST", r.path(), "not json", sid, csrf);
            check("a body that is not JSON: 400", s.status == 400 && error(s).equals(I18n.tr("server.common.badRequest")));
        }
        long goneId = AuthStore.createAdmin("goner");
        String gone = session("goner");
        AuthStore.deleteAdmin(goneId);
        FakeExchange s = call(new AuthHandlers.AccountInfo(), "GET", "/api/account", null, gone, null);
        check("a session whose administrator was deleted: 401", s.status == 401);

        OUT.println(" the values");
        HttpHandler change = new AuthHandlers.EmailChangeRequest();
        for (String bad : new String[] { " new@example.org", "new@example.org " }) {
            s = call(change, "POST", "/api/account/email/request", new JSONObject().put("email", bad).toString(), sid, csrf);
            check("a new address \"" + bad + "\": 400, never trimmed", s.status == 400 && error(s).equals(I18n.tr("server.login.code.badEmail")));
        }
        s = call(change, "POST", "/api/account/email/request", new JSONObject().put("email", address(255)).toString(), sid, csrf);
        check("a new address of 255 characters: 400, no code asked", s.status == 400 && error(s).equals(I18n.tr("server.login.code.badEmail")));
        s = call(change, "POST", "/api/account/email/request", new JSONObject().put("email", 7).toString(), sid, csrf);
        check("a new address that is a number: 400", s.status == 400);
        s = call(new AuthHandlers.StepUp(), "POST", "/api/stepup", new JSONObject().put("action", "nothing").toString(), sid, csrf);
        check("an unknown confirmation: 400 in the panel's language", s.status == 400 && error(s).equals(I18n.tr("server.common.unknownRequest")));
        s = call(new AuthHandlers.StepUp(), "POST", "/api/stepup", new JSONObject().put("action", 1).toString(), sid, csrf);
        check("a confirmation that is a number: 400", s.status == 400);

        long me = AuthStore.adminByUsername("shaper").orElseThrow().id();
        AuthStore.addPasskey(me, "cred-shape-1", "cose", 0, "Laptop", "panel.example.test", "handle");
        AuthStore.addPasskey(me, "cred-shape-2", "cose", 0, "Phone", "panel.example.test", "handle");
        long key = AuthStore.passkeysOf(me).get(0).id();
        HttpHandler delete = new AuthHandlers.PasskeyDelete();
        for (Object bad : new Object[] { String.valueOf(key), key + 0.5, true }) {
            s = call(delete, "POST", "/api/passkeys/delete", new JSONObject().put("id", bad).toString(), sid, csrf);
            check("a passkey's id " + JSONObject.valueToString(bad) + ": 404, the passkey still there", s.status == 404
                    && AuthStore.passkeysOf(me).size() == 2);
        }
        s = call(delete, "POST", "/api/passkeys/delete", new JSONObject().put("id", key).toString(), sid, csrf);
        check("its id as a whole number: 200, removed", s.status == 200 && AuthStore.passkeysOf(me).size() == 1);

        HttpHandler register = new AuthHandlers.PasskeyRegister();
        JSONObject credential = new JSONObject().put("id", "x");
        for (Object bad : new Object[] { " Laptop", "Laptop ", "My  laptop", "Laptop (work)", "L".repeat(33), "Lap\ttop", "Läptop", 5 }) {
            s = call(register, "POST", "/api/passkeys/register", new JSONObject().put("credential", credential).put("name", bad).toString(), sid, csrf);
            check("a passkey's name " + JSONObject.valueToString(bad) + ": 400 with what is allowed", s.status == 400
                    && error(s).equals(I18n.tr("server.account.passkey.badName")));
        }
        for (Object good : new Object[] { "L".repeat(32), "My laptop 2", "work-phone_1.b" }) {
            s = call(register, "POST", "/api/passkeys/register", new JSONObject().put("credential", credential).put("name", good).toString(), sid, csrf);
            check("a passkey's name " + JSONObject.valueToString(good) + ": past the name (" + s.status + ", the request refused next)",
                    s.status == 400 && !error(s).equals(I18n.tr("server.account.passkey.badName")));
        }
        s = call(register, "POST", "/api/passkeys/register", new JSONObject().put("credential", credential).toString(), sid, csrf);
        check("no name: \"Passkey\", past the name", s.status == 400 && !error(s).equals(I18n.tr("server.account.passkey.badName")));
    }

    // ===================== The administrators =====================

    static void admins(long bossId) throws Exception {
        OUT.println("\n== The administrators ==");
        String boss = session("shaper");
        String csrf = Main.sessionsManager.getCsrfToken(boss);
        HttpHandler h = new AuthHandlers.AdminsApi();
        FakeExchange s = call(h, "GET", "/api/admins", null, null, null);
        check("without a session: 401 in the panel's language", s.status == 401 && error(s).equals(I18n.tr("server.common.unauthorized")));
        s = call(h, "PUT", "/api/admins", "{}", boss, csrf);
        check("PUT: 405 with Allow GET, POST, in the panel's language", s.status == 405
                && "GET, POST".equals(s.responseHeaders.getFirst("Allow")) && error(s).equals(I18n.tr("server.common.methodNotAllowed")));
        s = call(h, "GET", "/api/admins", null, boss, null);
        check("the list: 200, JSON never cached", s.status == 200 && s.json().has("admins") && jsonNoStore(s));
        AuthStore.createAdmin("viewer1", "viewer1@example.org", "viewer");
        String viewer = session("viewer1");
        s = call(h, "GET", "/api/admins", null, viewer, null);
        check("a viewer: 403", s.status == 403 && s.json().optBoolean("forbidden"));
        s = call(h, "POST", "/api/admins", big(1_000_000), boss, null);
        int unread = s.getRequestBody().available();
        check("no token: 403, the body not read (" + unread + " bytes left)", s.status == 403 && unread > 999_000);
        JSONObject create = new JSONObject().put("action", "create").put("username", "nina").put("email", "nina@example.org").put("role", "operator");
        s = call(h, "POST", "/api/admins", new JSONObject(create.toString()).put("csrf_token", csrf).toString(), boss, null);
        check("the session's token in the body, not in its header: 403, nobody made", s.status == 403 && AuthStore.adminByUsername("nina").isEmpty());
        s = call(h, "POST", "/api/admins", big(1_000_000), boss, csrf);
        unread = s.getRequestBody().available();
        check("a body of 1 MB: 413, read no further than its bound (" + unread + " bytes left)", s.status == 413
                && unread > 1_000_000 - AUTH_BOUND - 10);
        s = call(h, "POST", "/api/admins", "[1]", boss, csrf);
        check("a body that is not a JSON object: 400", s.status == 400);
        for (String[] bad : new String[][] { { " nina", "nina@example.org" }, { "nina ", "nina@example.org" },
                { "nina", " nina@example.org" }, { "nina", "nina@example.org " } }) {
            s = call(h, "POST", "/api/admins", new JSONObject(create.toString()).put("username", bad[0]).put("email", bad[1]).toString(), boss, csrf);
            check("\"" + bad[0] + "\" \"" + bad[1] + "\": 400, never trimmed, nobody made", s.status == 400
                    && AuthStore.adminByUsername("nina").isEmpty() && AuthStore.adminByUsername(bad[0]).isEmpty());
        }
        s = call(h, "POST", "/api/admins", new JSONObject(create.toString()).put("role", 1).toString(), boss, csrf);
        check("a role that is a number: 400", s.status == 400);
        // Each refusal of the store said as such: the last superadmin is refused by the statement itself (two requests at
        // once could both pass any count made before), an address taken, an administrator gone in between, a fault.
        Object[][] refusals = { { AuthStore.Change.LAST_SUPERADMIN, 409, "server.admins.lastSuperadmin" },
                { AuthStore.Change.EMAIL_TAKEN, 409, "server.account.email.taken" }, { AuthStore.Change.NOT_FOUND, 404, "server.account.badId" },
                { AuthStore.Change.FAILED, 500, "server.common.internalError" } };
        for (Object[] r : refusals) {
            FakeExchange said = new FakeExchange("POST", "/api/admins", "{}");
            check("the store's " + r[0] + ": " + r[1] + " in the panel's language, nothing done",
                    !AuthHandlers.AdminsApi.changed(said, (AuthStore.Change) r[0]) && said.status == (int) r[1]
                            && error(said).equals(I18n.tr((String) r[2])) && jsonNoStore(said));
        }
        FakeExchange done = new FakeExchange("POST", "/api/admins", "{}");
        check("  done: nothing said yet", AuthHandlers.AdminsApi.changed(done, AuthStore.Change.DONE) && done.status == -1);
        s = call(h, "POST", "/api/admins", create.toString(), boss, csrf);
        check("made: 200", s.status == 200 && AuthStore.adminByUsername("nina").isPresent());
        long nina = AuthStore.adminByUsername("nina").orElseThrow().id();
        for (Object bad : new Object[] { String.valueOf(nina), nina + 0.5 }) {
            s = call(h, "POST", "/api/admins", new JSONObject().put("action", "delete").put("id", bad).toString(), boss, csrf);
            check("deleted by the id " + JSONObject.valueToString(bad) + ": 404, still there", s.status == 404
                    && AuthStore.adminById(nina).isPresent());
            s = call(h, "POST", "/api/admins", new JSONObject().put("action", "update").put("id", bad).put("role", "viewer").toString(), boss, csrf);
            check("  changed by it: 404, the role as it was", s.status == 404 && "operator".equals(AuthStore.adminById(nina).orElseThrow().role()));
        }
        s = call(h, "POST", "/api/admins", new JSONObject().put("action", "delete").put("id", nina).toString(), boss, csrf);
        check("deleted by its id as a whole number: 200", s.status == 200 && AuthStore.adminById(nina).isEmpty());
        s = call(h, "POST", "/api/admins", new JSONObject().put("action", 3).toString(), boss, csrf);
        check("an action that is a number: 400", s.status == 400 && error(s).equals(I18n.tr("server.admins.unknownAction")));
    }

    // ===================== The language =====================

    /**
     * What the Home's notice reads (home.js, checkSignIn; 20/12/2026): /api/account says whether the administrator has a
     * sign-in email, whether an SMTP server is set, whether they may set it, the address of the request (a passkey
     * works only there; none for an IP address) and the address each passkey was made for ("" for the panel of before).
     */
    static void waysToSignIn() throws Exception {
        OUT.println("== The ways to sign in, for the Home's notice ==");
        java.util.function.Supplier<JSONObject> smtpBefore = WebConfig.smtpSource;
        try {
            long id = AuthStore.createAdmin("noemail");
            String sid = session("noemail");
            WebConfig.smtpSource = () -> new JSONObject().put("smtp_host", "");
            FakeExchange s = call(new AuthHandlers.AccountInfo(), "GET", "/api/account", null, sid, null);
            JSONObject a = s.json();
            check("no email: \"\" (" + a.opt("email") + ")", s.status == 200 && "".equals(a.optString("email", "x")));
            check("no SMTP host: smtpConfigured false", a.has("smtpConfigured") && !a.getBoolean("smtpConfigured"));
            check("a superadmin may set it: canSetSmtp true", a.optBoolean("canSetSmtp", false));
            check("asked by an IP address: no address, passkeys not available", "".equals(a.optString("address", "x"))
                    && a.has("passkeysAvailable") && !a.getBoolean("passkeysAvailable"));
            WebConfig.smtpSource = () -> new JSONObject().put("smtp_host", "   ");
            check("an SMTP host of spaces: not set", !call(new AuthHandlers.AccountInfo(), "GET", "/api/account", null, sid, null)
                    .json().optBoolean("smtpConfigured", true));
            WebConfig.smtpSource = () -> null;
            check("no SMTP settings at all: not set", !call(new AuthHandlers.AccountInfo(), "GET", "/api/account", null, sid, null)
                    .json().optBoolean("smtpConfigured", true));
            WebConfig.smtpSource = () -> new JSONObject().put("smtp_host", "smtp.example.org");
            check("an SMTP host: set", call(new AuthHandlers.AccountInfo(), "GET", "/api/account", null, sid, null)
                    .json().optBoolean("smtpConfigured", false));

            AuthStore.addPasskey(id, "cred-new-ways", "cose", 0, "New", "panel.example.test", "handle-ways");
            AuthStore.addPasskey(id, "cred-old-ways", "cose", 0, "Old", "", "handle-ways");
            FakeExchange e = new FakeExchange("GET", "/api/account", null);
            e.requestHeaders.add("Cookie", prefix + "=" + sid);
            e.requestHeaders.set("Host", "Panel.Example.Test:2096");
            // The panel set to that name, as a real panel reached by a name is: the Host check lets only its own name in.
            java.util.function.Supplier<JSONObject> sourceBefore =
                    WebConfig.useSource(() -> WebConfig.fromDatabase().put("panel_host", "panel.example.test"));
            try {
                a = FakeExchange.run(new AuthHandlers.AccountInfo(), e).json();
            } finally {
                WebConfig.useSource(sourceBefore);
            }
            check("asked by a name: that name, lowercased, without the port (" + a.optString("address") + ")",
                    "panel.example.test".equals(a.optString("address")) && a.optBoolean("passkeysAvailable", false));
            java.util.Map<String, String> made = new java.util.HashMap<>();
            for (Object o : a.getJSONArray("passkeys")) made.put(((JSONObject) o).getString("name"), ((JSONObject) o).optString("rp_id", "missing"));
            check("each passkey with the address it was made for, \"\" for one of before (" + made + ")",
                    "panel.example.test".equals(made.get("New")) && "".equals(made.get("Old")));

            AuthStore.createAdmin("viewer-ways", "viewer-ways@example.org", "viewer");
            a = call(new AuthHandlers.AccountInfo(), "GET", "/api/account", null, session("viewer-ways"), null).json();
            check("a viewer may not open Settings: canSetSmtp false", a.has("canSetSmtp") && !a.getBoolean("canSetSmtp"));
            check("a viewer's email as it is", "viewer-ways@example.org".equals(a.optString("email")));
        } finally {
            WebConfig.smtpSource = smtpBefore;
        }
    }

    static void language() throws Exception {
        OUT.println("\n== The language ==");
        HttpHandler h = new PageRenderer.LanguageApi();
        String sid = session("shaper");
        String csrf = Main.sessionsManager.getCsrfToken(sid);
        String body = new JSONObject().put("language", "it").toString();
        FakeExchange s = call(h, "GET", "/api/language", null, sid, csrf);
        check("GET: 405 with Allow POST, in the panel's language (until 06/12/2026 \"Method not allowed\")", s.status == 405
                && "POST".equals(s.responseHeaders.getFirst("Allow")) && error(s).equals(I18n.tr("server.common.methodNotAllowed")) && jsonNoStore(s));
        String languageBefore = AuthStore.adminLanguage("shaper");
        s = elsewhere(h, "/api/language", body, sid, csrf);
        check("another Host: closed, no answer at all, no cookie, the account's language as it was", s.closed && s.status == -1
                && s.text().isEmpty() && s.responseHeaders.getFirst("Set-Cookie") == null
                && java.util.Objects.equals(languageBefore, AuthStore.adminLanguage("shaper")));
        s = elsewhere(h, "/api/language", new JSONObject().put("language", "it").toString(), null, Login.generatePreLoginCsrfToken());
        check("  before login too", s.closed && s.status == -1 && s.text().isEmpty() && s.responseHeaders.getFirst("Set-Cookie") == null);
        s = call(h, "POST", "/api/language", big(1_000_000), sid, null);
        int unread = s.getRequestBody().available();
        check("no token: 403 in the panel's language (until then \"CSRF\"), the body not read (" + unread + " bytes left)", s.status == 403
                && error(s).equals(I18n.tr("server.common.invalidToken")) && unread > 999_000);
        s = call(h, "POST", "/api/language", new JSONObject().put("language", "it").put("csrf_token", csrf).toString(), sid, null);
        check("the session's token in the body, not in its header: 403, no cookie", s.status == 403
                && s.responseHeaders.getFirst("Set-Cookie") == null);
        s = call(h, "POST", "/api/language", body, sid, Login.generatePreLoginCsrfToken());
        check("with a session, a token before login: 403", s.status == 403);
        s = call(h, "POST", "/api/language", big(1_000_000), sid, csrf);
        unread = s.getRequestBody().available();
        check("a body of 1 MB: 413, read no further than its bound (" + unread + " bytes left)", s.status == 413
                && unread > 1_000_000 - LANGUAGE_BOUND - 10);
        s = call(h, "POST", "/api/language", big(5000), sid, csrf);
        check("a body of 5 KB: 413 (until then cut at 4 KB and refused as not JSON)", s.status == 413);
        s = call(h, "POST", "/api/language", "not json", sid, csrf);
        check("a body that is not JSON: 400 in the panel's language (until then \"Bad request\")", s.status == 400
                && error(s).equals(I18n.tr("server.common.badRequest")));
        for (Object bad : new Object[] { "xx", " it", "it ", "IT", 1 }) {
            s = call(h, "POST", "/api/language", new JSONObject().put("language", bad).toString(), sid, csrf);
            check("the language " + JSONObject.valueToString(bad) + ": 400 in the panel's language (until then \"Unknown language\")",
                    s.status == 400 && error(s).equals(I18n.tr("server.language.unknown")) && s.responseHeaders.getFirst("Set-Cookie") == null);
        }
        s = call(h, "POST", "/api/language", body, sid, csrf);
        check("changed with the session's token: 200, the cookie, the account's language, JSON never cached", s.status == 200
                && String.valueOf(s.responseHeaders.getFirst("Set-Cookie")).contains("=it") && "it".equals(AuthStore.adminLanguage("shaper"))
                && jsonNoStore(s));
        String token = Login.generatePreLoginCsrfToken();
        s = call(h, "POST", "/api/language", new JSONObject().put("language", "en").toString(), null, token);
        check("before login, with the sign-in page's token: 200, the cookie only", s.status == 200
                && String.valueOf(s.responseHeaders.getFirst("Set-Cookie")).contains("=en") && "it".equals(AuthStore.adminLanguage("shaper")));
        s = call(h, "POST", "/api/language", new JSONObject().put("language", "en").toString(), null, token);
        check("  that token used up: 403", s.status == 403);
        I18n.setCurrent("en");
    }

    // ===================== The scripts' dictionary =====================

    static void dictionary() throws Exception {
        OUT.println("\n== The scripts' dictionary ==");
        HttpHandler h = new PageRenderer.Dictionary();
        FakeExchange s = call(h, "GET", "/i18n/en.js", null, null, null);
        check("GET /i18n/en.js: 200, a script", s.status == 200
                && String.valueOf(s.responseHeaders.getFirst("Content-Type")).startsWith("application/javascript"));
        s = call(h, "POST", "/i18n/en.js", "{}", null, null);
        check("POST: 405 with Allow GET (until 06/12/2026 a 404)", s.status == 405 && "GET".equals(s.responseHeaders.getFirst("Allow")));
        s = call(h, "GET", "/i18n/xx.js", null, null, null);
        check("a language not there: 404", s.status == 404);
    }

    // ===================== In the sources =====================

    static void sources() throws Exception {
        OUT.println("\n== In the sources ==");
        Path assets = Path.of("src/main/resources/assets");
        if (!Files.isDirectory(assets)) {
            check("the sources are here (run from the folder with src/)", false);
            return;
        }
        for (String f : new String[] { "pages/sign-in.js", "pages/account.js", "pages/admins.js", "panel.js" }) {
            String js = Files.readString(assets.resolve(f));
            check(f + ": no token in a body", !js.contains("csrf_token:") && !js.contains("csrf_token :"));
            check(f + ": nothing typed trimmed before it is sent (rule r4)", !js.contains(".value.trim()"));
        }
        // The rules of rule r4 in one place (InputProfiles): the fields take them from the server, the scripts check a
        // value against its own field (panelFits), never against a copy of their own (until 06/12/2026 each kept one).
        for (String f : new String[] { "pages/sign-in.js", "pages/account.js", "pages/admins.js" }) {
            String js = Files.readString(assets.resolve(f));
            check(f + ": no rule of its own for a name or an address, the field's (panelFits)", js.contains("panelFits(")
                    && !java.util.regex.Pattern.compile("/\\^[^/\n]*(A-Za-z|@)[^/\n]*\\$/").matcher(js).find());
        }
        String account = Files.readString(Path.of("src/main/resources/pages/account.html"));
        String signIn = Files.readString(Path.of("src/main/resources/pages/sign-in.html"));
        check("account.html and sign-in.html: the fields' rules the profiles' (passkey_name, email), as text fields",
                account.contains("id=\"passkeyName\" {{input:passkey_name}}") && account.contains("id=\"newEmail\" {{input:email}}")
                && signIn.contains("id=\"email\" {{input:email}}") && !account.contains("type=\"email\"") && !signIn.contains("type=\"email\""));
        String auth = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/AuthHandlers.java"));
        check("AuthHandlers: no value read leniently (optString, optLong), no exception's text, nothing trimmed but headers",
                !auth.contains("optString(") && !auth.contains("optLong(") && !auth.contains("getMessage()")
                && auth.split("\\.trim\\(\\)", -1).length - 1 == 2);
        check("AuthHandlers: no answer of its own (405, a body read, a token from the body)", !auth.contains("sendResponseHeaders")
                && !auth.contains("\"csrf_token\", \"\"") && !auth.contains("getRequestBody"));
        String renderer = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/PageRenderer.java"));
        check("PageRenderer: no refusal in English, no token from the body", !renderer.contains("\"Method not allowed\"")
                && !renderer.contains("\"Bad request\"") && !renderer.contains("\"Unknown language\"") && !renderer.contains("\"CSRF\"")
                && !renderer.contains("optString(\"csrf_token\""));
    }
}
