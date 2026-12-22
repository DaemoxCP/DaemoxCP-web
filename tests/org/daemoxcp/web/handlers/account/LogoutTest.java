package org.daemoxcp.web.handlers.account;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;

/**
 * The logout (rule r14) in the pages' shape (PAGES-SHAPE.md section 14), through the real handler and real sessions:
 * the current session only, the others of the same administrator left as they are; the token in its header and looked
 * at before the body; the body read no further than its bound; the session's cookie expired empty, never the token sent
 * back; Clear-Site-Data for the cache and the storage, never the cookies of the whole domain. Until 06/12/2026 another
 * method was refused in English, the token came in the body and nothing asked the browser to forget.
 *
 * From a folder that links src/, with a database/ folder of its own:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.account.LogoutTest
 */
public class LogoutTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static String prefix;

    static String session() {
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "admin");
        return sid;
    }

    static boolean alive(String sid) throws Exception {
        return Main.sessionsManager.checkExistingSession(sid, FakeExchange.UA, FakeExchange.IP);
    }

    static FakeExchange logout(String sid, String body, String token) throws Exception {
        FakeExchange e = new FakeExchange("POST", "/logout", body);
        if (sid != null) e.requestHeaders.add("Cookie", prefix + "=" + sid);
        if (token != null) e.withToken(token);
        return FakeExchange.run(new Logout(), e);
    }

    static String error(FakeExchange e) {
        try { return e.json().optString("error"); } catch (Exception x) { return "(not JSON: " + e.text() + ")"; }
    }

    public static void main(String[] args) throws Exception {
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        org.daemoxcp.web.security.AuthStore.migrate();
        org.daemoxcp.web.security.AuthStore.createAdmin("admin");
        Main.sessionsManager = new WebSessions();
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        String sid = session(), other = session();
        String csrf = Main.sessionsManager.getCsrfToken(sid);

        System.out.println("== Refused, the session still there");
        FakeExchange s = logout(null, "{}", csrf);
        check("without a session: 401 in the panel's language (" + error(s) + ")", s.status == 401 && !error(s).isEmpty()
                && !error(s).toLowerCase().contains("unauthorized"));
        FakeExchange get = new FakeExchange("GET", "/logout", null);
        get.requestHeaders.add("Cookie", prefix + "=" + sid);
        s = FakeExchange.run(new Logout(), get);
        check("GET: 405 with Allow POST, in the panel's language (" + error(s) + ")", s.status == 405
                && "POST".equals(s.responseHeaders.getFirst("Allow")) && error(s).equals(I18n.tr("server.common.methodNotAllowed")));
        s = logout(sid, "{}", null);
        check("no token: 403, the session still there", s.status == 403 && alive(sid));
        s = logout(sid, "{}", "wrong");
        check("a wrong token: 403", s.status == 403 && alive(sid));
        s = logout(sid, new JSONObject().put("csrf_token", csrf).toString(), null);
        check("the token in the body, as until 06/12/2026: 403", s.status == 403 && alive(sid));
        s = logout(sid, "{\"x\":\"" + "a".repeat(1_000_000) + "\"}", csrf);
        int unread = s.getRequestBody().available();
        check("a body of 1 MB: 413, read no further than its bound (" + unread + " bytes left), the session still there",
                s.status == 413 && unread > 990_000 && alive(sid));
        s = logout(sid, "{\"x\":\"" + "a".repeat(1_000_000) + "\"}", null);
        unread = s.getRequestBody().available();
        check("  the same without the token: 403, the body not read (" + unread + " bytes left)", s.status == 403 && unread > 999_000);
        s = logout(sid, "not json", csrf);
        check("a body that is not JSON: 400", s.status == 400 && alive(sid));
        check("  nothing asked of the browser on a refusal", s.responseHeaders.getFirst("Clear-Site-Data") == null
                && s.responseHeaders.getFirst("Set-Cookie") == null);

        System.out.println("\n== The logout");
        s = logout(sid, "{}", csrf);
        String cookie = String.valueOf(s.responseHeaders.getFirst("Set-Cookie"));
        check("200 (" + s.text() + ")", s.status == 200 && s.json().optBoolean("success"));
        check("  the session gone", !alive(sid));
        check("  the other session of the same administrator still there (rule r14: no other revoked)", alive(other));
        check("  its cookie expired empty, never the token sent back: " + cookie, cookie.startsWith(prefix + "=;")
                && cookie.contains("Max-Age=0") && cookie.contains("HttpOnly") && cookie.contains("Secure")
                && cookie.contains("SameSite=Strict") && !cookie.contains(sid));
        String clear = s.responseHeaders.getFirst("Clear-Site-Data");
        check("  Clear-Site-Data for the cache and the storage, never the domain's cookies: " + clear,
                "\"cache\", \"storage\"".equals(clear));
        check("  JSON, never cached", "application/json; charset=utf-8".equalsIgnoreCase(s.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(s.responseHeaders.getFirst("Cache-Control")));
        s = logout(sid, "{}", csrf);
        check("the same session again: 401", s.status == 401);

        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
