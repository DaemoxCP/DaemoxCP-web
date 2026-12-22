package org.daemoxcp.web.security;

import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.AuthHandlers;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.daemoxcp.web.handlers.account.Login;

/**
 * The login and Account routes through the real handlers of AuthHandlers: pre-login CSRF tokens,
 * the same answer for every address, the session cookie, the Account page, passkeys over HTTP.
 * LoginSecurityTest checks the services underneath; this checks what a browser (or an attacker)
 * sees on the wire. Since PAGES-SHAPE.md section 15 (06/12/2026) the token travels in the X-CSRF-Token header: the
 * checks write it next to the values, and post() sends it in its header, where the pages send it; a token left in the
 * body is refused (AuthShapeTest checks the rest of the shape).
 *
 * Run it from an empty directory that holds "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.security.AuthRoutesTest)
 */
public class AuthRoutesTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;
    static final String DOMAIN = "panel.example.test";
    static final List<String[]> MAIL = new ArrayList<>();

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    /** The sign-in's tables are in auth.db (AuthDatabase), the rest in the panel's database. */
    static Connection dbFor(String sql) {
        return org.daemoxcp.web.security.AuthDatabase.TABLES.stream().anyMatch(sql::contains)
                ? org.daemoxcp.web.security.AuthDatabase.connection() : Main.dbManager.get_connection();
    }

    static void sql(String s) throws Exception {
        try (Statement st = dbFor(s).createStatement()) { st.executeUpdate(s); }
    }

    static String token() { return Login.generatePreLoginCsrfToken(); }

    /** A request as the page sends it: the "csrf_token" written in the body goes in the X-CSRF-Token header. */
    static FakeExchange request(String path, JSONObject body) {
        JSONObject values = new JSONObject(body.toString());
        Object token = values.remove("csrf_token");
        FakeExchange ex = new FakeExchange("POST", path, values.toString());
        if (token != null) ex.withToken(token.toString());
        return ex;
    }

    static FakeExchange post(com.sun.net.httpserver.HttpHandler h, String path, JSONObject body) throws Exception {
        return FakeExchange.run(h, request(path, body));
    }

    static FakeExchange postWithCookie(com.sun.net.httpserver.HttpHandler h, String path, JSONObject body, String host) throws Exception {
        FakeExchange ex = request(path, body).withCookie();
        if (host != null) ex.requestHeaders.set("Host", host);
        return FakeExchange.run(h, ex);
    }

    static String lastCode(int digits) {
        Matcher m = Pattern.compile("\\b(\\d{" + digits + "})\\b").matcher(MAIL.get(MAIL.size() - 1)[2]);
        return m.find() ? m.group(1) : null;
    }

    /** The session the response opened, as the Cookie header the browser sends back. */
    static String cookieOf(FakeExchange ex) {
        String set = ex.responseHeaders.getFirst("Set-Cookie");
        return set == null ? null : set.split(";", 2)[0];
    }

    /** The JSON without the one-time token, which is (rightly) different every time. */
    static String withoutToken(FakeExchange ex) {
        JSONObject j = ex.json();
        j.remove("csrf_token");
        return j.toString();
    }

    public static void main(String[] args) throws Exception {
        PanelSecrets.dir = Paths.get("config");
        PrintStream real = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();
        Main.sessionsManager = new WebSessions();
        System.setOut(real);
        I18n.setCurrent("en");
        LoginCodes.mailer = (to, m) -> MAIL.add(new String[]{to, m.subject(), m.text(), m.html()});
        LoginCodes.synchronousMail = true;
        AuthHandlers.codeRequestMinMs = 300;

        AuthStore.Admin admin = AuthStore.adminByUsername("Admin").orElseThrow();
        AuthStore.setEmail(admin.id(), "admin@example.org");

        preLogin();
        String cookie = emailLogin(admin);
        consoleLogin();
        account(cookie);
        passkeys(admin);
        OUT.println(failures == 0 ? "\nAll checks passed." : "\nFailed checks: " + failures);
        if (failures > 0) System.exit(1);
    }

    // ===================== Before the login: tokens, methods, Host =====================

    static void preLogin() throws Exception {
        OUT.println("== Before the login: one-time CSRF tokens, method, Host, body ==");
        AuthHandlers.EmailCodeRequest req = new AuthHandlers.EmailCodeRequest();
        FakeExchange get = FakeExchange.run(req, new FakeExchange("GET", "/api/login/code/request", null));
        check("GET: 405, Allow: POST", get.status == 405 && "POST".equals(get.responseHeaders.getFirst("Allow")));
        check("security headers on every answer (nosniff, frame denial, the browsers' old XSS auditor off)",
                "nosniff".equals(get.responseHeaders.getFirst("X-Content-Type-Options")) && get.responseHeaders.getFirst("X-Frame-Options") != null
                        && "0".equals(get.responseHeaders.getFirst("X-XSS-Protection")));

        FakeExchange noToken = post(req, "/api/login/code/request", new JSONObject().put("email", "admin@example.org"));
        check("no CSRF token: 403, and a new token to try again", noToken.status == 403 && noToken.json().optString("csrf_token").length() >= 32);
        String t = token();
        post(req, "/api/login/code/request", new JSONObject().put("email", "nobody@example.org").put("csrf_token", t));
        check("a token is good once: the second use is 403", post(req, "/api/login/code/request",
                new JSONObject().put("email", "nobody@example.org").put("csrf_token", t)).status == 403);
        check("a token invented by the client: 403", post(req, "/api/login/code/request",
                new JSONObject().put("email", "nobody@example.org").put("csrf_token", "a".repeat(64))).status == 403);
        check("a good token in the body, as until 06/12/2026, not in its header: 403", FakeExchange.run(req, new FakeExchange("POST",
                "/api/login/code/request", new JSONObject().put("email", "nobody@example.org").put("csrf_token", token()).toString())).status == 403);
        FakeExchange notJson = FakeExchange.run(req, new FakeExchange("POST", "/api/login/code/request", "email=x").withToken(token()));
        check("a body that is not JSON: 400, and a new token", notJson.status == 400 && notJson.json().optString("csrf_token").length() >= 32);
        FakeExchange big = post(req, "/api/login/code/request",
                new JSONObject().put("email", "a@b.it").put("pad", "x".repeat(40_000)).put("csrf_token", token()));
        check("a body over 32 KB: 413, and a new token", big.status == 413 && big.json().optString("csrf_token").length() >= 32);
        FakeExchange host = request("/api/login/code/request", new JSONObject().put("email", "admin@example.org").put("csrf_token", token()));
        host.requestHeaders.set("Host", "evil.example.net");
        FakeExchange.run(req, host);
        check("another Host: closed with no answer", host.closed && host.status == -1);
        for (String bad : new String[] { "admin", "admin@example", "àdmin@example.org", "admin@exa mple.org", "a".repeat(250) + "@example.org",
                " admin@example.org", "admin@example.org " }) {
            FakeExchange r = post(req, "/api/login/code/request", new JSONObject().put("email", bad).put("csrf_token", token()));
            String label = bad.length() > 30 ? bad.substring(0, 12) + "..." : bad.matches("[\\x20-\\x7E]*") ? bad : "non-ASCII letter";
            check("not an address (\"" + label + "\"): 400, no email", r.status == 400);
        }
        check("... and nothing was sent", MAIL.isEmpty());

        // Security review 01/12/2026, F41: every load of the sign-in page made a token, kept in a map with no limit.
        String firstToken = token();
        long t0 = System.nanoTime();
        for (int i = 0; i < 3 * Login.MAX_PRE_LOGIN_TOKENS; i++) token();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        String lastToken = token();
        check("sign-in page loaded " + 3 * Login.MAX_PRE_LOGIN_TOKENS + " times (" + ms + " ms): at most " + Login.MAX_PRE_LOGIN_TOKENS
                + " tokens kept (" + Login.preLoginTokens() + ", F41)", Login.preLoginTokens() <= Login.MAX_PRE_LOGIN_TOKENS);
        check("the oldest made room, the newest is good", !Login.validatePreLoginCsrfToken(firstToken) && Login.validatePreLoginCsrfToken(lastToken));
        long later = System.currentTimeMillis() + 6 * 60_000L;
        Login.tokenClock = () -> later;
        String afterExpiry = token();
        check("six minutes later the expired ones are gone at the next token (" + Login.preLoginTokens() + " kept)", Login.preLoginTokens() == 1);
        check("and the new one is good", Login.validatePreLoginCsrfToken(afterExpiry));
        Login.tokenClock = System::currentTimeMillis;
    }

    // ===================== Email code: the same answer for everybody =====================

    static String emailLogin(AuthStore.Admin admin) throws Exception {
        OUT.println("\n== Sign-in code by email: nothing tells who has an account ==");
        LoginCodes.resetLimits();
        AuthHandlers.EmailCodeRequest req = new AuthHandlers.EmailCodeRequest();
        long t0 = System.nanoTime();
        FakeExchange nobody = post(req, "/api/login/code/request", new JSONObject().put("email", "nobody@example.org").put("csrf_token", token()));
        long tNobody = (System.nanoTime() - t0) / 1_000_000;
        t0 = System.nanoTime();
        FakeExchange known = post(req, "/api/login/code/request", new JSONObject().put("email", "ADMIN@example.org").put("csrf_token", token()));
        long tKnown = (System.nanoTime() - t0) / 1_000_000;
        check("an address of nobody and the admin's: same status, same message, same length",
                nobody.status == 200 && known.status == 200 && withoutToken(nobody).equals(withoutToken(known))
                && nobody.text().length() == known.text().length());
        check("both take at least the minimum time (" + tNobody + " ms and " + tKnown + " ms)",
                tNobody >= AuthHandlers.codeRequestMinMs && tKnown >= AuthHandlers.codeRequestMinMs);
        check("only the admin got an email, at the stored address", MAIL.size() == 1 && MAIL.get(0)[0].equals("admin@example.org"));
        check("no session from asking for a code", known.responseHeaders.getFirst("Set-Cookie") == null);

        for (int i = 0; i < 6; i++) post(req, "/api/login/code/request", new JSONObject().put("email", "admin@example.org").put("csrf_token", token()));
        FakeExchange over = post(req, "/api/login/code/request", new JSONObject().put("email", "admin@example.org").put("csrf_token", token()));
        check("over the limit: still the same 200 answer (the limit is not a signal either)",
                over.status == 200 && withoutToken(over).equals(withoutToken(nobody)));
        check("... but no more emails than the limit", MAIL.size() == 3);

        AuthHandlers.EmailCodeVerify verify = new AuthHandlers.EmailCodeVerify();
        String code = lastCode(6);
        String wrong = code.equals("000000") ? "111111" : "000000";
        t0 = System.nanoTime();
        FakeExchange vNobody = post(verify, "/api/login/code/verify", new JSONObject().put("email", "nobody@example.org").put("code", wrong).put("csrf_token", token()));
        long tvNobody = (System.nanoTime() - t0) / 1_000_000;
        t0 = System.nanoTime();
        FakeExchange vWrong = post(verify, "/api/login/code/verify", new JSONObject().put("email", "admin@example.org").put("code", wrong).put("csrf_token", token()));
        long tvWrong = (System.nanoTime() - t0) / 1_000_000;
        check("wrong code for nobody and for the admin: same 401, same message",
                vNobody.status == 401 && vWrong.status == 401 && withoutToken(vNobody).equals(withoutToken(vWrong)));
        check("... in the same minimum time (" + tvNobody + " ms and " + tvWrong + " ms)",
                tvNobody >= AuthHandlers.codeRequestMinMs && tvWrong >= AuthHandlers.codeRequestMinMs);
        check("... and no session", vWrong.responseHeaders.getFirst("Set-Cookie") == null);

        FakeExchange ok = post(verify, "/api/login/code/verify", new JSONObject().put("email", "admin@example.org").put("code", code).put("csrf_token", token()));
        String set = ok.responseHeaders.getFirst("Set-Cookie");
        check("right code: 200 and a session cookie", ok.status == 200 && set != null);
        // A browser-session cookie since 18/12/2026 (MAIL-PARITY.md stage 6): the server alone ends the session.
        check("the cookie is HttpOnly, Secure, SameSite=Strict, Path=/, with no Max-Age nor Expires",
                set != null && set.contains("; HttpOnly") && set.contains("; Secure") && set.contains("; SameSite=Strict")
                && set.contains("; Path=/") && !set.contains("Max-Age") && !set.contains("Expires"));
        check("no passkey yet: the page goes to Account to create one", "/account?setup=passkey".equals(ok.json().optString("redirect")));
        String cookie = cookieOf(ok);
        String sid = cookie.split("=", 2)[1];
        check("the session belongs to the admin; its CSRF token not in the answer (the next page carries it)",
                "Admin".equals(Main.sessionsManager.getUsername(sid)) && !ok.json().has("csrf_token"));
        check("the same code again: 401", post(verify, "/api/login/code/verify",
                new JSONObject().put("email", "admin@example.org").put("code", code).put("csrf_token", token())).status == 401);
        return cookie;
    }

    // ===================== Console code =====================

    static void consoleLogin() throws Exception {
        OUT.println("\n== Code from the server console ==");
        LoginCodes.resetLimits();
        AuthStore.Admin admin = AuthStore.adminByUsername("Admin").orElseThrow();
        String code = LoginCodes.issueConsoleCode(admin);
        AuthHandlers.ConsoleCodeVerify verify = new AuthHandlers.ConsoleCodeVerify();
        String wrong = code.equals("000000000000") ? "111111111111" : "000000000000";
        FakeExchange bad = post(verify, "/api/login/console/verify", new JSONObject().put("code", wrong).put("csrf_token", token()));
        check("wrong console code: 401, no session", bad.status == 401 && bad.responseHeaders.getFirst("Set-Cookie") == null);
        FakeExchange ok = post(verify, "/api/login/console/verify", new JSONObject().put("code", code.substring(0, 4) + " " + code.substring(4)).put("csrf_token", token()));
        check("right console code (written as on the screen, \"1234 5678\"): 200 and a session", ok.status == 200 && cookieOf(ok) != null);
        check("used once: 401", post(verify, "/api/login/console/verify", new JSONObject().put("code", code).put("csrf_token", token())).status == 401);
    }

    // ===================== Account =====================

    static void account(String cookie) throws Exception {
        OUT.println("\n== Account: session and CSRF ==");
        FakeExchange.cookie = cookie;
        String sid = cookie.split("=", 2)[1];
        String csrf = Main.sessionsManager.getCsrfToken(sid);
        AuthHandlers.AccountInfo info = new AuthHandlers.AccountInfo();
        check("without the cookie: 401", FakeExchange.run(info, new FakeExchange("GET", "/api/account", null)).status == 401);
        FakeExchange otherUa = new FakeExchange("GET", "/api/account", null).withCookie();
        otherUa.requestHeaders.set("User-Agent", "Other/2.0");
        check("the cookie from another browser: 401", FakeExchange.run(info, otherUa).status == 401);
        FakeExchange otherIp = new FakeExchange("GET", "/api/account", null).withCookie();
        otherIp.ip = "198.51.100.77";
        // Rule r14, since 26/11/2026: no hard binding to the IP (IPv6 privacy addresses, Happy Eyeballs). The browser counts.
        check("the cookie from another address, same browser: it goes on", FakeExchange.run(info, otherIp).status == 200);
        FakeExchange me = FakeExchange.run(info, new FakeExchange("GET", "/api/account", null).withCookie());
        check("with the session: name, email, no passkeys; passkeys unavailable on an IP address",
                me.status == 200 && "Admin".equals(me.json().getString("username")) && "admin@example.org".equals(me.json().getString("email"))
                && me.json().getJSONArray("passkeys").isEmpty() && !me.json().getBoolean("passkeysAvailable"));
        check("POST on the read-only route: 405", FakeExchange.run(info, new FakeExchange("POST", "/api/account", "{}").withCookie()).status == 405);

        AuthHandlers.EmailChangeRequest change = new AuthHandlers.EmailChangeRequest();
        check("email change without the CSRF token: 403",
                postWithCookie(change, "/api/account/email/request", new JSONObject().put("email", "new@example.org"), null).status == 403);
        check("with a wrong token: 403",
                postWithCookie(change, "/api/account/email/request", new JSONObject().put("email", "new@example.org").put("csrf_token", "x".repeat(64)), null).status == 403);
        check("the session's token in the body, as until 06/12/2026, not in its header: 403", FakeExchange.run(change, new FakeExchange("POST",
                "/api/account/email/request", new JSONObject().put("email", "new@example.org").put("csrf_token", csrf).toString()).withCookie()).status == 403);
        check("with a pre-login token (not the session's): 403",
                postWithCookie(change, "/api/account/email/request", new JSONObject().put("email", "new@example.org").put("csrf_token", token()), null).status == 403);
        check("not an address: 400",
                postWithCookie(change, "/api/account/email/request", new JSONObject().put("email", "new@").put("csrf_token", csrf), null).status == 400);
        long other = AuthStore.createAdmin("Other");
        AuthStore.setEmail(other, "other@example.org");
        check("another admin's address: 409",
                postWithCookie(change, "/api/account/email/request", new JSONObject().put("email", "Other@example.org").put("csrf_token", csrf), null).status == 409);
        int before = MAIL.size();
        FakeExchange sent = postWithCookie(change, "/api/account/email/request", new JSONObject().put("email", "new@example.org").put("csrf_token", csrf), null);
        check("a new address: 200, the code goes to the new address", sent.status == 200 && MAIL.size() == before + 1
                && MAIL.get(MAIL.size() - 1)[0].equals("new@example.org"));
        AuthHandlers.EmailChangeConfirm confirm = new AuthHandlers.EmailChangeConfirm();
        String code = lastCode(6);
        String wrong = code.equals("000000") ? "111111" : "000000";
        check("wrong code: 400, email unchanged",
                postWithCookie(confirm, "/api/account/email/confirm", new JSONObject().put("code", wrong).put("csrf_token", csrf), null).status == 400
                && AuthStore.adminByUsername("Admin").orElseThrow().email().equals("admin@example.org"));
        FakeExchange done = postWithCookie(confirm, "/api/account/email/confirm", new JSONObject().put("code", code).put("csrf_token", csrf), null);
        check("right code: 200, the new email", done.status == 200 && "new@example.org".equals(done.json().getString("email"))
                && AuthStore.adminByEmail("new@example.org").isPresent() && AuthStore.adminByEmail("admin@example.org").isEmpty());

        check("passkey options on an IP address: 400 (a passkey needs a domain name)",
                postWithCookie(new AuthHandlers.PasskeyRegisterOptions(), "/api/passkeys/register-options", new JSONObject().put("csrf_token", csrf), null).status == 400);
    }

    // ===================== Passkeys over HTTP =====================

    static void passkeys(AuthStore.Admin admin) throws Exception {
        OUT.println("\n== Passkeys over HTTP, on a domain name ==");
        sql("UPDATE config SET panel_ip = '" + DOMAIN + "'");
        String host = DOMAIN + ":2096";
        String origin = "http://" + host;      // FakeExchange is not an HttpsExchange
        String sid = FakeExchange.cookie.split("=", 2)[1];
        String csrf = Main.sessionsManager.getCsrfToken(sid);

        FakeExchange opts = postWithCookie(new AuthHandlers.PasskeyRegisterOptions(), "/api/passkeys/register-options", new JSONObject().put("csrf_token", csrf), host);
        check("registration options: 200, rp is the domain", opts.status == 200
                && DOMAIN.equals(opts.json().getJSONObject("options").getJSONObject("publicKey").getJSONObject("rp").getString("id")));
        SoftAuthenticator laptop = new SoftAuthenticator();
        String created = laptop.register(opts.json().getJSONObject("options").toString(), origin);
        AuthHandlers.PasskeyRegister register = new AuthHandlers.PasskeyRegister();
        check("a name with markup: 400", postWithCookie(register, "/api/passkeys/register", new JSONObject()
                .put("request", opts.json().getString("request")).put("credential", new JSONObject(created))
                .put("name", "<img src=x onerror=alert(1)>").put("csrf_token", csrf), host).status == 400);
        // Rule r4, profile passkey_name: refused, never trimmed or cut (until 06/12/2026 trimmed, and up to 40 with ( )).
        for (Object bad : new Object[] { " Laptop", "Laptop ", "My  laptop", "Laptop (work)", "L".repeat(33), "Lap\ttop", 7 }) {
            check("the name " + (bad instanceof String b ? "\"" + b.replace("\t", "\\t") + "\"" : "as a number") + ": 400, not registered",
                    postWithCookie(register, "/api/passkeys/register", new JSONObject().put("request", opts.json().getString("request"))
                    .put("credential", new JSONObject(created)).put("name", bad).put("csrf_token", csrf), host).status == 400
                    && AuthStore.passkeysOf(admin.id()).isEmpty());
        }
        check("without the CSRF token: 403", postWithCookie(register, "/api/passkeys/register", new JSONObject()
                .put("request", opts.json().getString("request")).put("credential", new JSONObject(created)).put("name", "Laptop"), host).status == 403);
        FakeExchange reg = postWithCookie(register, "/api/passkeys/register", new JSONObject()
                .put("request", opts.json().getString("request")).put("credential", new JSONObject(created))
                .put("name", "Laptop").put("csrf_token", csrf), host);
        check("registered: 200, the Account page lists it", reg.status == 200
                && AuthStore.passkeysOf(admin.id()).size() == 1 && "Laptop".equals(AuthStore.passkeysOf(admin.id()).get(0).name()));

        AuthHandlers.PasskeyLoginOptions loginOpts = new AuthHandlers.PasskeyLoginOptions();
        FakeExchange lo = FakeExchange.run(loginOpts, withHost(request("/api/passkeys/authenticate-options",
                new JSONObject().put("csrf_token", token())), host));
        check("login options: 200, a challenge, no list of credentials", lo.status == 200
                && lo.json().getJSONObject("options").getJSONObject("publicKey").optJSONArray("allowCredentials", new org.json.JSONArray()).isEmpty()
                && lo.json().optString("csrf_token").length() >= 32);
        String assertion = laptop.assertion(lo.json().getJSONObject("options").toString(), origin);
        AuthHandlers.PasskeyLogin login = new AuthHandlers.PasskeyLogin();
        FakeExchange in = FakeExchange.run(login, withHost(request("/api/passkeys/authenticate",
                new JSONObject().put("request", lo.json().getString("request")).put("credential", new JSONObject(assertion))
                        .put("csrf_token", lo.json().getString("csrf_token"))), host));
        check("login with the passkey: 200, a session, straight to /home", in.status == 200 && cookieOf(in) != null
                && "/home".equals(in.json().optString("redirect")));
        FakeExchange again = FakeExchange.run(login, withHost(request("/api/passkeys/authenticate",
                new JSONObject().put("request", lo.json().getString("request")).put("credential", new JSONObject(assertion))
                        .put("csrf_token", token())), host));
        check("the same assertion again: 401, no session", again.status == 401 && again.responseHeaders.getFirst("Set-Cookie") == null);

        // Another admin, no email, one passkey: that last one cannot go, or nobody gets in.
        AuthStore.Admin other = AuthStore.adminByUsername("Other").orElseThrow();
        sql("UPDATE panel_admin SET email_enc = NULL, email_index = NULL WHERE username = 'Other'");
        String oc = LoginCodes.issueConsoleCode(other);
        LoginCodes.resetLimits();
        FakeExchange otherIn = FakeExchange.run(new AuthHandlers.ConsoleCodeVerify(), withHost(request("/api/login/console/verify",
                new JSONObject().put("code", oc).put("csrf_token", token())), host));
        String otherCookie = cookieOf(otherIn);
        String otherCsrf = Main.sessionsManager.getCsrfToken(otherCookie.split("=", 2)[1]);
        String mine = FakeExchange.cookie;
        FakeExchange.cookie = otherCookie;
        FakeExchange o2 = postWithCookie(new AuthHandlers.PasskeyRegisterOptions(), "/api/passkeys/register-options", new JSONObject().put("csrf_token", otherCsrf), host);
        SoftAuthenticator phone = new SoftAuthenticator();
        postWithCookie(register, "/api/passkeys/register", new JSONObject().put("request", o2.json().getString("request"))
                .put("credential", new JSONObject(phone.register(o2.json().getJSONObject("options").toString(), origin)))
                .put("name", "Phone").put("csrf_token", otherCsrf), host);
        long otherKey = AuthStore.passkeysOf(other.id()).get(0).id();
        AuthHandlers.PasskeyDelete delete = new AuthHandlers.PasskeyDelete();
        check("the last passkey of an admin with no email: 409, it stays",
                postWithCookie(delete, "/api/passkeys/delete", new JSONObject().put("id", otherKey).put("csrf_token", otherCsrf), host).status == 409
                && AuthStore.passkeysOf(other.id()).size() == 1);

        FakeExchange.cookie = mine;
        check("someone else's passkey: 404, it stays",
                postWithCookie(delete, "/api/passkeys/delete", new JSONObject().put("id", otherKey).put("csrf_token", csrf), host).status == 404
                && AuthStore.passkeysOf(other.id()).size() == 1);
        long myKey = AuthStore.passkeysOf(admin.id()).get(0).id();
        check("my last passkey, with an email to get in: 200, removed",
                postWithCookie(delete, "/api/passkeys/delete", new JSONObject().put("id", myKey).put("csrf_token", csrf), host).status == 200
                && AuthStore.passkeysOf(admin.id()).isEmpty());
        sql("UPDATE config SET panel_ip = '127.0.0.1'");
        FakeExchange viaIp = FakeExchange.run(loginOpts, request("/api/passkeys/authenticate-options",
                new JSONObject().put("csrf_token", token())));
        check("login options on an IP address: 400 (the page shows the email way)", viaIp.status == 400);
    }

    static FakeExchange withHost(FakeExchange ex, String host) {
        ex.requestHeaders.set("Host", host);
        return ex;
    }
}
