package org.daemoxcp.web.handlers.account;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthDatabase;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.WebConfig;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.function.Supplier;

/**
 * The theme's API (/api/theme) in the pages' shape (PAGES-SHAPE.md), on its real database (auth.db) and its real
 * sessions: the frame (another Host, no session, another method), the token only in the X-CSRF-Token header, the body
 * bounded, only "auto", "light" or "dark" saved, as they are, and a refusal never saving anything. Until 06/12/2026 the
 * token came in the body, the body had no bound, a request without a theme saved "auto", AuthStore saved any other value
 * as "auto" and said saved, another method was refused in English without Allow, and the answers had no charset and could
 * be kept by the browser.
 *
 * <p>Run in a folder of its own (database/ is made here); no root needed. Prints ALL GREEN, exit 1 otherwise.
 */
public class ThemeApiTest {

    static final PrintStream OUT = System.out;
    static int failures = 0;
    static String csrf;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static FakeExchange get() throws Exception {
        return FakeExchange.run(new ThemeApi(), new FakeExchange("GET", "/api/theme", null).withCookie());
    }

    static FakeExchange post(String body, String token) throws Exception {
        FakeExchange ex = new FakeExchange("POST", "/api/theme", body).withCookie();
        if (token != null) ex.withToken(token);
        return FakeExchange.run(new ThemeApi(), ex);
    }

    static FakeExchange post(JSONObject body) throws Exception {
        return post(body.toString(), csrf);
    }

    /** A refusal in the pages' shape: the status, {"success": false, "error": the text}, charset, never kept. */
    static boolean refused(FakeExchange ex, int status, String key) {
        if (ex.status != status || !clean(ex)) return false;
        JSONObject j;
        try { j = ex.json(); } catch (Exception e) { return false; }
        return !j.optBoolean("success", true) && I18n.tr(key).equals(j.optString("error")) && j.length() == 2;
    }

    /** The answer's headers: JSON with its charset, never kept by the browser. */
    static boolean clean(FakeExchange ex) {
        String type = ex.responseHeaders.getFirst("Content-Type");
        return type != null && type.toLowerCase().contains("charset=utf-8") && type.startsWith("application/json")
                && "no-store".equals(ex.responseHeaders.getFirst("Cache-Control"))
                && "nosniff".equals(ex.responseHeaders.getFirst("X-Content-Type-Options"));
    }

    /** The theme saved in auth.db for that administrator, as it is in the row. */
    static String stored(String username) throws Exception {
        try (PreparedStatement p = AuthDatabase.connection().prepareStatement("SELECT theme FROM panel_admin WHERE username = ?")) {
            p.setString(1, username);
            try (ResultSet r = p.executeQuery()) { return r.next() ? r.getString(1) : null; }
        }
    }

    static void store(String username, String theme) throws Exception {
        try (PreparedStatement p = AuthDatabase.connection().prepareStatement("UPDATE panel_admin SET theme = ? WHERE username = ?")) {
            p.setString(1, theme);
            p.setString(2, username);
            p.executeUpdate();
        }
    }

    static int auditLines() throws Exception {
        try (Statement st = Main.dbManager.get_connection().createStatement(); ResultSet r = st.executeQuery("SELECT COUNT(*) FROM audit_log")) {
            return r.next() ? r.getInt(1) : -1;
        }
    }

    /** A session of this administrator (null: a session of before the names), its cookie made the one the requests send. */
    static void signIn(String username, String prefix) throws Exception {
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        if (username != null) Main.sessionsManager.setUsername(sid, username);
        FakeExchange.cookie = prefix + "=" + sid;
        csrf = Main.sessionsManager.getCsrfToken(sid);
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        PrintStream real = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();
        Main.sessionsManager = new WebSessions();
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(real);
        check("the administrator Admin exists, with the theme of a new account (auto)",
                AuthStore.adminByUsername("Admin").isPresent() && "auto".equals(AuthStore.adminTheme("Admin")));
        signIn("Admin", prefix);
        int auditBefore = auditLines();

        OUT.println("== The frame ==");
        FakeExchange host = new FakeExchange("GET", "/api/theme", null).withCookie();
        host.requestHeaders.set("Host", "evil.example.net");
        FakeExchange.run(new ThemeApi(), host);
        check("another Host: closed with no answer", host.closed && host.status == -1);
        FakeExchange none = FakeExchange.run(new ThemeApi(), new FakeExchange("POST", "/api/theme", "{\"theme\":\"dark\"}").withToken(csrf));
        check("no session: 401 in the shape, nothing saved", refused(none, 401, "server.common.unauthorized") && "auto".equals(stored("Admin")));
        for (String m : new String[] { "PUT", "DELETE", "PATCH" }) {
            FakeExchange other = FakeExchange.run(new ThemeApi(), new FakeExchange(m, "/api/theme", "{\"theme\":\"dark\"}").withCookie().withToken(csrf));
            check(m + ": 405 with Allow: GET, POST and the error in the panel's language (until 06/12/2026 in English, no Allow)",
                    refused(other, 405, "server.common.methodNotAllowed") && "GET, POST".equals(other.responseHeaders.getFirst("Allow")));
        }
        check("... and nothing saved", "auto".equals(stored("Admin")));

        OUT.println("== Reading ==");
        FakeExchange read = get();
        check("GET: 200 {success, theme: auto}, JSON with its charset, never kept (until 06/12/2026 no charset, no no-store)",
                read.status == 200 && clean(read) && read.json().optBoolean("success") && "auto".equals(read.json().optString("theme")));
        store("Admin", "neon");
        check("a value in the row that is not a theme: read as auto, never sent back as it is", "auto".equals(get().json().optString("theme")));
        store("Admin", "auto");

        OUT.println("== The token ==");
        check("no token: 403, nothing saved", refused(post("{\"theme\":\"dark\"}", null), 403, "server.common.invalidToken") && "auto".equals(stored("Admin")));
        check("the token in the body (until 06/12/2026 the only place): 403, nothing saved",
                refused(post(new JSONObject().put("theme", "dark").put("csrf_token", csrf).toString(), null), 403, "server.common.invalidToken")
                        && "auto".equals(stored("Admin")));
        check("another token: 403, nothing saved", refused(post("{\"theme\":\"dark\"}", "a".repeat(64)), 403, "server.common.invalidToken")
                && "auto".equals(stored("Admin")));
        check("an empty token: 403", refused(post("{\"theme\":\"dark\"}", ""), 403, "server.common.invalidToken"));

        OUT.println("== The body ==");
        check("a body beyond 256 bytes: 413, never read further, nothing saved",
                refused(post(new JSONObject().put("theme", "dark").put("pad", "x".repeat(256)).toString(), csrf), 413, "server.common.tooLarge")
                        && "auto".equals(stored("Admin")));
        check("a body that is not JSON: 400", refused(post("theme=dark", csrf), 400, "server.common.badRequest") && "auto".equals(stored("Admin")));
        check("a JSON list: 400", refused(post("[\"dark\"]", csrf), 400, "server.common.badRequest"));
        FakeExchange edge = post(new JSONObject().put("theme", "dark").put("pad", "x".repeat(256 - 32)).toString(), csrf);
        check("a body at the bound is read: 200", edge.status == 200 && "dark".equals(stored("Admin")));

        OUT.println("== Only the three themes, as they are ==");
        store("Admin", "dark");
        check("no theme (until 06/12/2026 saved as auto): 400, the theme stays dark",
                refused(post(new JSONObject()), 400, "server.common.badData") && "dark".equals(stored("Admin")));
        Object[] bad = { "blue", "DARK", " dark", "dark ", "light\n", "", 1, true, JSONObject.NULL, new JSONObject().put("x", 1) };
        for (Object b : bad) {
            String said = b instanceof String s ? "\"" + s.replace("\n", "\\n") + "\"" : String.valueOf(b);
            check("theme " + said + ": 400, never trimmed or turned into another, the theme stays dark",
                    refused(post(new JSONObject().put("theme", b)), 400, "server.common.badData") && "dark".equals(stored("Admin")));
        }
        for (String t : new String[] { "light", "auto", "dark" }) {
            FakeExchange ok = post(new JSONObject().put("theme", t));
            check("\"" + t + "\": 200 {success, theme}, saved as it is, read back by GET", ok.status == 200 && clean(ok)
                    && ok.json().optBoolean("success") && t.equals(ok.json().optString("theme")) && t.equals(stored("Admin"))
                    && t.equals(get().json().optString("theme")));
        }
        check("AuthStore refuses another value (until 06/12/2026 saved as auto and said saved): false, the row stays dark",
                !AuthStore.setAdminTheme("Admin", "blue") && !AuthStore.setAdminTheme("Admin", null) && "dark".equals(stored("Admin")));
        check("a personal view, not the machine: no line in the audit log", auditLines() == auditBefore);

        OUT.println("== Sessions without an administrator ==");
        signIn("Ghost", prefix);
        check("a session whose administrator is not in auth.db: GET auto", "auto".equals(get().json().optString("theme")));
        check("... POST: 500 \"not saved\", never \"saved\"", refused(post(new JSONObject().put("theme", "light")), 500, "server.common.saveFailed")
                && "dark".equals(stored("Admin")));
        signIn(null, prefix);
        FakeExchange legacy = post(new JSONObject().put("theme", "light"));
        check("a session of before the names: the old administrator of the configuration (Admin), their theme saved and read",
                legacy.status == 200 && "light".equals(stored("Admin")) && "light".equals(get().json().optString("theme")));
        Supplier<JSONObject> before = WebConfig.useSource(() -> WebConfig.fromDatabase().put("legacy_username", ""));
        try {
            check("... with no old administrator configured: GET auto, POST 500, Admin's theme untouched",
                    "auto".equals(get().json().optString("theme")) && refused(post(new JSONObject().put("theme", "dark")), 500, "server.common.saveFailed")
                            && "light".equals(stored("Admin")));
        } finally {
            WebConfig.useSource(before);
        }

        OUT.println("== The sources ==");
        String api = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/account/ThemeApi.java"), StandardCharsets.UTF_8);
        check("ThemeApi in the frame (ExchangeHelpers.serve), the token and the body by the helpers, no text of its own",
                api.contains("ExchangeHelpers.serve(") && api.contains("ExchangeHelpers.csrf(") && api.contains("ExchangeHelpers.request(")
                        && !api.contains("getRequestBody") && !api.contains("csrf_token") && !api.contains("Method not allowed")
                        && !api.contains("sendResponseHeaders") && !api.contains("getMessage()"));
        String js = Files.readString(Path.of("src/main/resources/assets/panel.js"), StandardCharsets.UTF_8);
        int at = js.indexOf("function toggleTheme()");
        String toggle = at < 0 ? "" : js.substring(at, js.indexOf("\n}\n", at));
        check("panel.js: the theme sent with panelPost (the token in the header), a refusal said, never a token in the body",
                toggle.contains("panelPost('/api/theme', { theme: next })") && toggle.contains("panelSay('danger'") && !toggle.contains("csrf_token"));

        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
