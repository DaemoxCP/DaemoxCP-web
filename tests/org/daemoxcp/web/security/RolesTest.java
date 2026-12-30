package org.daemoxcp.web.security;

import com.sun.net.httpserver.HttpHandler;
import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.content.Layout;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.Access;
import org.daemoxcp.web.webserver.AuthHandlers;
import org.daemoxcp.web.webserver.Routes;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Roles and named permissions: the migration of existing administrators, the route table against
 * the menu, the check in front of every route (Access.guard) for each role, and the
 * Administrators API.
 *
 * Run it from an empty directory that holds "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.security.RolesTest)
 */
public class RolesTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;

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

    static int count(String query) throws Exception {
        try (Statement st = dbFor(query).createStatement(); ResultSet r = st.executeQuery(query)) {
            return r.next() ? r.getInt(1) : -1;
        }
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

        migration();
        permissions();
        routeTable();
        guard();
        adminsApi();
        unreadCounts();
        OUT.println(failures == 0 ? "\nAll checks passed." : "\nFailed checks: " + failures);
        if (failures > 0) System.exit(1);
    }

    // ===================== The migration on a running server =====================

    static void migration() throws Exception {
        OUT.println("== Migration: nobody loses what they could do ==");
        AuthStore.Admin first = AuthStore.adminByUsername("Admin").orElseThrow();
        check("the administrator of the old installation is superadmin", "superadmin".equals(first.role()));
        // An administrator written before roles existed (role NULL), as on a server already running.
        sql("INSERT INTO panel_admin (username, password_hash, created_at, updated_at) VALUES ('legacy', '', '2025-01-02 03:04:05', '2025-01-02 03:04:05')");
        AuthStore.migrate();
        check("an administrator from before roles becomes superadmin at the next start",
                "superadmin".equals(AuthStore.adminByUsername("legacy").orElseThrow().role()));
        check("the migration can run again with no change", count("SELECT COUNT(*) FROM panel_admin WHERE role IS NULL OR role = ''") == 0);
        // No superadmin at all (say, roles set by hand): the oldest becomes superadmin.
        sql("UPDATE panel_admin SET role = 'viewer'");
        AuthStore.migrate();
        check("no superadmin left: the oldest administrator becomes superadmin",
                "superadmin".equals(AuthStore.adminById(first.id()).orElseThrow().role())
                && "viewer".equals(AuthStore.adminByUsername("legacy").orElseThrow().role()));
        check("the old creation date is read back in ISO with Z", "2025-01-02T03:04:05Z".equals(
                AuthHandlers.AdminsApi.iso(AuthStore.adminByUsername("legacy").orElseThrow().createdAt())));
        check("an administrator created from the server menu is superadmin",
                "superadmin".equals(AuthStore.adminById(AuthStore.createAdmin("console")).orElseThrow().role()));
        AuthStore.deleteAdmin(AuthStore.adminByUsername("console").orElseThrow().id());
        AuthStore.deleteAdmin(AuthStore.adminByUsername("legacy").orElseThrow().id());
        check("the audit table exists", count("SELECT COUNT(*) FROM audit_log") == 0);
    }

    // ===================== The permissions of each role =====================

    static void permissions() {
        OUT.println("\n== Permissions by name ==");
        check("four roles, from the widest", AuthStore.ROLES.equals(java.util.List.of("superadmin", "admin", "operator", "viewer")));
        check("superadmin has every permission", AuthStore.permissionsOf("superadmin").equals(AuthStore.ALL_PERMISSIONS));
        for (String p : new String[]{"admins.manage", "settings.manage", "system.manage"})
            check("only superadmin has " + p, AuthStore.ROLES.stream().filter(r -> AuthStore.permissionsOf(r).contains(p)).toList()
                    .equals(java.util.List.of("superadmin")));
        check("admin: sites, files, databases and services, system only to look",
                AuthStore.permissionsOf("admin").containsAll(Set.of("sites.manage", "files.manage", "databases.manage", "services.manage", "system.view")));
        check("operator: files and databases, sites and services only to look",
                AuthStore.permissionsOf("operator").containsAll(Set.of("files.manage", "databases.manage", "sites.view", "services.view"))
                && !AuthStore.permissionsOf("operator").contains("sites.manage") && !AuthStore.permissionsOf("operator").contains("services.manage"));
        check("viewer: nothing that changes, and no files (they hold the sites' passwords)",
                AuthStore.permissionsOf("viewer").stream().noneMatch(p -> p.endsWith(".manage")));
        check("every role manages its own account", AuthStore.ROLES.stream().allMatch(r -> AuthStore.permissionsOf(r).contains("account.self")));
        check("a role that does not exist has no permission", AuthStore.permissionsOf("root").isEmpty() && AuthStore.permissionsOf(null).isEmpty());
        boolean typo;
        try { Access.api("sites.manag"); typo = false; } catch (IllegalArgumentException e) { typo = true; }
        check("a misspelled permission in a route stops the panel at start", typo);
    }

    // ===================== Routes and menu =====================

    static void routeTable() {
        OUT.println("\n== Route table ==");
        Map<String, Access> routes = new HashMap<>();
        boolean noDuplicates = true;
        for (Routes.Route r : Routes.all()) {
            if (routes.put(r.path(), r.access()) != null) noDuplicates = false;
        }
        check("every route declared once", noDuplicates && routes.size() > 90);
        check("every route declares who may use it", routes.values().stream().allMatch(java.util.Objects::nonNull));
        Set<String> publicRoutes = new HashSet<>();
        routes.forEach((p, a) -> { if (a.kind() == Access.Kind.PUBLIC) publicRoutes.add(p); });
        // /assets/: the panel's own scripts and styles (CLASS-SPLIT.md, stage 2), which the sign-in page loads too.
        check("public: only sign-in, static files, dictionary, language, logout, health", publicRoutes.equals(Set.of(
                "/health", "/vendor/", "/fa/", "/cm/", "/assets/", "/", "/index", "/api/passkeys/authenticate-options",
                "/api/passkeys/authenticate", "/api/login/code/request", "/api/login/code/verify",
                "/api/login/console/verify", "/logout", "/api/language", "/i18n/")));
        boolean menuMatches = true;
        StringBuilder mismatch = new StringBuilder();
        for (Layout.Section s : Layout.MENU) {
            for (Layout.Item item : s.items()) {
                Access a = routes.get(item.href());
                if (a == null || !item.view().equals(a.readPermission())) {
                    menuMatches = false;
                    mismatch.append(' ').append(item.href());
                }
            }
        }
        check("every menu item is a route asking the same permission to look" + mismatch, menuMatches);
        check("the administrators page and its API: admins.manage", "admins.manage".equals(routes.get("/admins").readPermission())
                && "admins.manage".equals(routes.get("/api/admins").writePermission()));
        Access sys = routes.get("/system_api");
        check("/system_api: reading the update status is system.view", "system.view".equals(sys.actionPermission("updates_status")));
        check("/system_api: rebooting is system.manage", "system.manage".equals(sys.actionPermission("reboot_now")));
        check("/system_api: the panel update's progress is system.view, read without a confirmation and during a scheduled restart",
                "system.view".equals(sys.actionPermission("panel_update_status")) && !sys.needsConfirmation("POST", "panel_update_status")
                && !sys.changes("POST", "panel_update_status"));
        check("/system_api: installing a release of the panel is system.manage, with a recent confirmation",
                "system.manage".equals(sys.actionPermission("panel_update_start")) && sys.needsConfirmation("POST", "panel_update_start")
                && sys.changes("POST", "panel_update_start"));
        check("/system_api: the report settings are settings.manage", "settings.manage".equals(sys.actionPermission("report_save")));
        check("/system_api: an action not in the table asks the highest permission", "system.manage".equals(sys.actionPermission("whatever")));
        Access kafka = routes.get("/kafka_api");
        check("/kafka_api: status is services.view, deleting a connector is services.manage",
                "services.view".equals(kafka.actionPermission("status")) && "services.manage".equals(kafka.actionPermission("delete_connector")));
        check("/kafka_api: a client certificate and its key (given once) are not for viewers",
                "services.manage".equals(kafka.actionPermission("mysql_ssl_generate_client_cert")));
        check("/kafka_api: revoking a client certificate is not for viewers", "services.manage".equals(kafka.actionPermission("mysql_ssl_revoke_client_cert")));
        check("/kafka_api: an account made by hand bound to its own certificate (a key given once) or given back: services.manage, with a"
                + " recent confirmation; their list only reads", "services.manage".equals(kafka.actionPermission("mysql_bind_account"))
                && "services.manage".equals(kafka.actionPermission("mysql_unbind_account")) && kafka.needsConfirmation("POST", "mysql_bind_account")
                && kafka.needsConfirmation("POST", "mysql_unbind_account") && "services.view".equals(kafka.actionPermission("mysql_hand_accounts"))
                && !kafka.needsConfirmation("POST", "mysql_hand_accounts") && !kafka.changes("POST", "mysql_hand_accounts"));
        Access php = routes.get("/php_config_api");
        check("/php_config_api: a PHP version's jail made or removed is services.manage, with a recent confirmation",
                "services.manage".equals(php.actionPermission("jail_install")) && "services.manage".equals(php.actionPermission("jail_remove"))
                && php.needsConfirmation("POST", "jail_install") && php.needsConfirmation("POST", "jail_remove"));
        check("  its job followed without asking the confirmation again", !php.needsConfirmation("POST", "jail_job_status"));
        Access users = routes.get("/api/vhost_users");
        check("/api/vhost_users: a site's PHP version moved is sites.manage, its job followed without a confirmation",
                "sites.manage".equals(users.actionPermission("php_version")) && !users.needsConfirmation("POST", "php_version_status"));
        check("file manager and backups: files.manage even to read", "files.manage".equals(routes.get("/files_api").readPermission())
                && "files.manage".equals(routes.get("/api/website_backups/download").readPermission()));
        check("SQL export download: databases.manage", "databases.manage".equals(routes.get("/api/sql/export/download").readPermission()));
        // F2, F12 (01/12/2026): what lets someone sign in as you needs a recent confirmation, whatever the role.
        List<String> signIn = List.of("/api/passkeys/register-options", "/api/passkeys/register", "/api/passkeys/delete",
                "/api/account/email/request", "/api/account/email/confirm");
        List<String> without = new ArrayList<>();
        for (String path : signIn) if (!routes.get(path).needsConfirmation("POST", null)) without.add(path);
        check("a passkey added or removed, the sign-in email changed: every role's own, with a recent confirmation" + without,
                without.isEmpty() && signIn.stream().allMatch(p -> "account.self".equals(routes.get(p).writePermission())));
        check("  the confirmation itself, the theme and the account's page: without (no loop)",
                !routes.get("/api/stepup").needsConfirmation("POST", null) && !routes.get("/api/theme").needsConfirmation("POST", null)
                        && !routes.get("/api/account").needsConfirmation("GET", null));
    }

    // ===================== The check in front of the handler =====================

    static String sessionFor(String username) {
        Object[] s = Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP);
        Main.sessionsManager.setUsername((String) s[1], username);
        return s[0] + "=" + s[1];
    }

    static int called = 0;
    static String seenBody = null;

    /** Stands for the real handler: counts the calls and echoes the body it still finds. */
    static final HttpHandler ECHO = ex -> {
        called++;
        seenBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        byte[] b = "{\"success\":true}".getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length);
        ex.getResponseBody().write(b);
    };

    static FakeExchange call(Access access, String method, String path, String body, String cookie) throws Exception {
        FakeExchange ex = new FakeExchange(method, path, body);
        if (cookie != null) ex.requestHeaders.add("Cookie", cookie);
        return FakeExchange.run(Access.guard(access, ECHO), ex);
    }

    static void guard() throws Exception {
        OUT.println("\n== Access.guard: who passes, who does not ==");
        AuthStore.createAdmin("vera", "vera@example.org", "viewer");
        AuthStore.createAdmin("otto", "otto@example.org", "operator");
        AuthStore.createAdmin("ada", "ada@example.org", "admin");
        String viewer = sessionFor("vera"), operator = sessionFor("otto"), admin = sessionFor("ada"), superadmin = sessionFor("Admin");
        Map<String, Access> routes = new HashMap<>();
        for (Routes.Route r : Routes.all()) routes.put(r.path(), r.access());

        called = 0;
        FakeExchange page = call(routes.get("/cron"), "GET", "/cron", null, null);
        check("no session, a page: 302 to the sign-in page, handler not called",
                page.status == 302 && "/index".equals(page.responseHeaders.getFirst("Location")) && called == 0);
        FakeExchange api = call(routes.get("/cron_api"), "POST", "/cron_api", "{}", null);
        check("no session, an API: 401 JSON", api.status == 401 && !api.json().optBoolean("success"));
        check("a public route needs no session", call(Access.PUBLIC, "GET", "/health", null, null).status == 200);

        called = 0;
        check("viewer opens the Cron page", call(routes.get("/cron"), "GET", "/cron", null, viewer).status == 200 && called == 1);
        FakeExchange denied = call(routes.get("/cron_api"), "POST", "/cron_api", "{\"action\":\"delete\"}", viewer);
        check("viewer cannot change a crontab: 403 forbidden, handler not called",
                denied.status == 403 && denied.json().optBoolean("forbidden") && called == 1);
        check("the refusal is in the language of the request", denied.json().optString("error").equals(I18n.tr("server.access.forbidden")));
        FakeExchange files = call(routes.get("/files"), "GET", "/files", null, viewer);
        check("viewer opening the file manager: 403 page inside the panel frame",
                files.status == 403 && (files.text().contains(I18n.t("it", "access.title")) || files.text().contains(I18n.t("en", "access.title")))
                && files.text().contains("class=\"topbar\""));
        check("... and its menu has no file manager", !files.text().contains("href=\"/files\""));
        check("... a page of its own under the strict policy (CLASS-SPLIT.md stage 2e), never kept by the browser",
                org.daemoxcp.web.webserver.Responses.STRICT_CSP.equals(files.responseHeaders.getFirst("Content-Security-Policy"))
                && "no-store".equals(files.responseHeaders.getFirst("Cache-Control")) && !files.text().contains("<script>")
                && !files.text().contains(" style=\"") && !files.text().contains(" onclick="));
        check("operator opens the file manager", call(routes.get("/files"), "GET", "/files", null, operator).status == 200);
        check("operator cannot create a virtual host", call(routes.get("/insert_vhost"), "POST", "/insert_vhost", "{}", operator).status == 403);
        check("admin can create a virtual host", call(routes.get("/insert_vhost"), "POST", "/insert_vhost", "{}", admin).status == 200);
        check("admin cannot open the administrators page", call(routes.get("/admins"), "GET", "/admins", null, admin).status == 403);

        Access sys = routes.get("/system_api");
        called = 0;
        FakeExchange status = call(sys, "POST", "/system_api", "{\"action\":\"updates_status\",\"csrf_token\":\"x\"}", viewer);
        check("viewer reads the update status", status.status == 200 && called == 1);
        check("the handler still finds the whole body after the check read it",
                "{\"action\":\"updates_status\",\"csrf_token\":\"x\"}".equals(seenBody));
        check("viewer cannot reboot", call(sys, "POST", "/system_api", "{\"action\":\"reboot_now\"}", viewer).status == 403);
        check("admin cannot reboot either (system.manage is superadmin's)", call(sys, "POST", "/system_api", "{\"action\":\"reboot_now\"}", admin).status == 403);
        // A dangerous operation also needs a recent confirmation (Access.CONFIRMED, StepUpTest): the permission alone
        // is not enough.
        FakeExchange unconfirmed = call(sys, "POST", "/system_api", "{\"action\":\"reboot_now\"}", superadmin);
        check("superadmin without a recent confirmation: 403 asking for it", unconfirmed.status == 403
                && "needed".equals(unconfirmed.responseHeaders.getFirst(org.daemoxcp.web.webserver.Access.CONFIRMATION_HEADER)));
        Main.sessionsManager.markReauthenticated(superadmin.split("=", 2)[1]);
        check("superadmin, confirmed, can", call(sys, "POST", "/system_api", "{\"action\":\"reboot_now\"}", superadmin).status == 200);
        check("viewer follows the panel update", call(sys, "POST", "/system_api", "{\"action\":\"panel_update_status\"}", viewer).status == 200);
        check("viewer and admin cannot install a release of the panel",
                call(sys, "POST", "/system_api", "{\"action\":\"panel_update_start\"}", viewer).status == 403
                && call(sys, "POST", "/system_api", "{\"action\":\"panel_update_start\"}", admin).status == 403);
        check("superadmin, confirmed, can install one", call(sys, "POST", "/system_api", "{\"action\":\"panel_update_start\"}", superadmin).status == 200);
        check("admin cannot read the report settings", call(sys, "POST", "/system_api", "{\"action\":\"report_status\"}", admin).status == 403);
        check("an unknown action asks system.manage", call(sys, "POST", "/system_api", "{\"action\":\"unknown_action\"}", admin).status == 403);
        check("a body that is not JSON asks the highest permission", call(sys, "POST", "/system_api", "action=updates_status", viewer).status == 403);
        String big = "{\"action\":\"updates_status\",\"pad\":\"" + "x".repeat(9 * 1024 * 1024) + "\"}";
        check("a body over 8 MB: 413", call(sys, "POST", "/system_api", big, superadmin).status == 413);

        // A site's key, a backup (which holds it), a site deleted or its certificate changed: a recent confirmation, a
        // sign-in alone not counting, a GET too where a secret leaves the server (SITES-OUT-OF-ROOT.md stage 6a).
        String justIn = sessionFor("Admin");
        Map<String, String[]> confirmedEvery = new java.util.LinkedHashMap<>();
        confirmedEvery.put("/api/vhost_key", new String[]{"GET", "/api/vhost_key?vhostname=example.com", null});
        confirmedEvery.put("/api/website_backups/download", new String[]{"GET", "/api/website_backups/download?file=a_20261205_101010.zip", null});
        confirmedEvery.put("/mysql_user_password", new String[]{"POST", "/mysql_user_password", "{}"});
        confirmedEvery.put("/modify_virtualhost", new String[]{"POST", "/modify_virtualhost", "{}"});
        confirmedEvery.put("/delete_vhost", new String[]{"POST", "/delete_vhost", "{}"});
        confirmedEvery.put("/api/website_backups/delete", new String[]{"POST", "/api/website_backups/delete", "{}"});
        List<String> passed = new ArrayList<>();
        for (var e : confirmedEvery.entrySet()) {
            called = 0;
            FakeExchange r = call(routes.get(e.getKey()), e.getValue()[0], e.getValue()[1], e.getValue()[2], justIn);
            if (r.status != 403 || called != 0 || !"needed".equals(r.responseHeaders.getFirst(Access.CONFIRMATION_HEADER))) passed.add(e.getKey());
        }
        check("just signed in, not confirmed: the key, a backup's download or deletion, a site deleted or changed and a database user's password ask who you are"
                + (passed.isEmpty() ? "" : " (passed: " + passed + ")"), passed.isEmpty());
        check("  the GETs that hand out a secret need it, the list of backups does not",
                routes.get("/api/vhost_key").needsConfirmation("GET", null) && routes.get("/api/website_backups/download").needsConfirmation("GET", null)
                        && !routes.get("/api/website_backups/list").needsConfirmation("GET", null)
                        && !routes.get("/mod_vhost").needsConfirmation("GET", null) && !routes.get("/get_vhosts").needsConfirmation("GET", null));
        check("  a GET that hands out a secret is no change: a scheduled restart does not stop it",
                !routes.get("/api/vhost_key").changes("GET", null) && !routes.get("/api/website_backups/download").changes("GET", null));
        check("  the key is sites.manage's, a backup files.manage's", "sites.manage".equals(routes.get("/api/vhost_key").readPermission())
                && "files.manage".equals(routes.get("/api/website_backups/download").readPermission()));
        Main.sessionsManager.markReauthenticated(justIn.split("=", 2)[1]);
        List<String> refused = new ArrayList<>();
        for (var e : confirmedEvery.entrySet()) {
            called = 0;
            FakeExchange r = call(routes.get(e.getKey()), e.getValue()[0], e.getValue()[1], e.getValue()[2], justIn);
            if (r.status != 200 || called != 1) refused.add(e.getKey() + "=" + r.status);
        }
        check("  confirmed, each reaches its handler" + (refused.isEmpty() ? "" : " (refused: " + refused + ")"), refused.isEmpty());

        // A role changed from the Administrators page applies to the next request.
        AuthStore.setRole(AuthStore.adminByUsername("vera").orElseThrow().id(), "operator");
        check("a changed role applies at the next request, no new sign-in", call(routes.get("/files"), "GET", "/files", null, viewer).status == 200);
        AuthStore.setRole(AuthStore.adminByUsername("vera").orElseThrow().id(), "viewer");

        // The session of an administrator who no longer exists.
        String ghost = sessionFor("nobody-here");
        check("a session whose administrator is gone: 401", call(routes.get("/cron_api"), "GET", "/cron_api?action=list", null, ghost).status == 401);
        check("... and the session is closed", Main.sessionsManager.getUsername(ghost.split("=", 2)[1]) == null);
        // Rule r14, since 26/11/2026: the address may change (IPv6 privacy addresses, Happy Eyeballs); the browser may not.
        FakeExchange otherBrowser = new FakeExchange("GET", "/cron", null);
        otherBrowser.requestHeaders.add("Cookie", superadmin);
        otherBrowser.requestHeaders.set("User-Agent", "Other/2.0");
        FakeExchange.run(Access.guard(routes.get("/cron"), ECHO), otherBrowser);
        check("a session cookie from another browser: back to sign-in", otherBrowser.status == 302);
        FakeExchange otherIp = new FakeExchange("GET", "/cron", null);
        otherIp.requestHeaders.add("Cookie", superadmin);
        otherIp.ip = "2001:db8:1:2::7";
        FakeExchange.run(Access.guard(routes.get("/cron"), ECHO), otherIp);
        check("the same browser from another address: the page", otherIp.status == 200);
    }

    // ===================== Counts not read =====================

    /**
     * What could not be read is said, never drawn as none (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request
     * 354): until 18/12/2026 an unreadable passkeys table was 0 passkeys on the administrators' page and "no passkey" on
     * the account page, an unreadable administrators' table an empty list.
     */
    static void unreadCounts() throws Exception {
        OUT.println("\n== Counts not read: null or refused, never 0 ==");
        String boss = sessionFor("Admin");
        FakeExchange read = admins("GET", null, boss);
        JSONArray rows = read.json().optJSONArray("admins");
        boolean numbers = rows != null && rows.length() > 0;
        for (int i = 0; numbers && i < rows.length(); i++) numbers = rows.getJSONObject(i).opt("passkeys") instanceof Integer;
        check("the passkeys read: a number for every administrator", read.status == 200 && numbers);

        sql("ALTER TABLE passkeys RENAME TO passkeys_away");
        try {
            FakeExchange unread = admins("GET", null, boss);
            JSONArray away = unread.json().optJSONArray("admins");
            boolean nulls = away != null && away.length() == rows.length();
            for (int i = 0; nulls && i < away.length(); i++) nulls = away.getJSONObject(i).isNull("passkeys");
            check("the passkeys not read: null for every administrator (the page shows -), the list itself still there",
                    unread.status == 200 && nulls);
            FakeExchange account = new FakeExchange("GET", "/api/account", null);
            account.requestHeaders.add("Cookie", boss);
            FakeExchange.run(new AuthHandlers.AccountInfo(), account);
            check("the account page: refused (500), not \"no passkey\" (" + account.status + ")",
                    account.status == 500 && !account.json().optBoolean("success", true) && !account.json().has("passkeys"));
            check("  the checks still read none (the last passkey is never removed on an unreadable table)",
                    AuthStore.passkeysOf(AuthStore.adminByUsername("Admin").orElseThrow().id()).isEmpty());
        } finally {
            sql("ALTER TABLE passkeys_away RENAME TO passkeys");
        }

        sql("ALTER TABLE panel_admin RENAME TO panel_admin_away");
        try {
            check("the administrators not read: null, not an empty list (the page says the panel's error)",
                    AuthStore.adminsRead() == null && AuthStore.admins().isEmpty());
        } finally {
            sql("ALTER TABLE panel_admin_away RENAME TO panel_admin");
        }
        check("everything back: the list read again", admins("GET", null, boss).status == 200);
    }

    // ===================== The Administrators API =====================

    /** The page's request: the "csrf_token" written next to the values goes in the X-CSRF-Token header. */
    static FakeExchange admins(String method, JSONObject body, String cookie) throws Exception {
        JSONObject values = body == null ? null : new JSONObject(body.toString());
        Object token = values == null ? null : values.remove("csrf_token");
        FakeExchange ex = new FakeExchange(method, "/api/admins", values == null ? null : values.toString());
        ex.requestHeaders.add("Cookie", cookie);
        if (token != null) ex.withToken(token.toString());
        return FakeExchange.run(new AuthHandlers.AdminsApi(), ex);
    }

    static String csrf(String cookie) { return Main.sessionsManager.getCsrfToken(cookie.split("=", 2)[1]); }

    static void adminsApi() throws Exception {
        OUT.println("\n== /api/admins ==");
        String boss = sessionFor("Admin");
        String viewer = sessionFor("vera");
        AuthStore.Admin me = AuthStore.adminByUsername("Admin").orElseThrow();

        check("a viewer calling the handler directly: 403", admins("GET", null, viewer).status == 403);
        FakeExchange list = admins("GET", null, boss);
        JSONArray rows = list.json().optJSONArray("admins");
        check("superadmin lists the administrators", list.status == 200 && rows != null && rows.length() >= 4);
        boolean meFlagged = false;
        for (int i = 0; i < rows.length(); i++)
            if (rows.getJSONObject(i).optBoolean("is_current")) meFlagged = rows.getJSONObject(i).optLong("id") == me.id();
        check("the list marks who is asking", meFlagged);
        check("the list carries no secret (no user handle, no encrypted email)",
                !list.text().contains("email_enc") && !list.text().contains("user_handle"));

        JSONObject create = new JSONObject().put("action", "create").put("username", "nina").put("email", "nina@example.org").put("role", "operator");
        check("no CSRF token: 403", admins("POST", create, boss).status == 403);
        FakeExchange made = admins("POST", new JSONObject(create.toString()).put("csrf_token", csrf(boss)), boss);
        check("superadmin creates an operator", made.status == 200 && made.json().optLong("id") > 0);
        AuthStore.Admin nina = AuthStore.adminByUsername("nina").orElseThrow();
        check("... with the role and the encrypted email", "operator".equals(nina.role()) && "nina@example.org".equals(nina.email())
                && !nina.emailEnc().contains("nina"));
        check("the same name again: 409", admins("POST", new JSONObject(create.toString()).put("email", "other@example.org")
                .put("csrf_token", csrf(boss)), boss).status == 409);
        check("the same email under another name: 409 (UNIQUE on the blind index)", admins("POST", new JSONObject(create.toString())
                .put("username", "nina2").put("email", "NINA@example.org").put("csrf_token", csrf(boss)), boss).status == 409);
        check("a role that does not exist: 400", admins("POST", new JSONObject(create.toString()).put("username", "x1").put("email", "x1@example.org")
                .put("role", "root").put("csrf_token", csrf(boss)), boss).status == 400);
        for (String bad : new String[]{"ab", "has space", "<script>", "nìna", "a".repeat(51)})
            check("username \"" + (bad.length() > 12 ? bad.substring(0, 12) + "..." : bad.matches("[\\x20-\\x7E]*") ? bad : "non-ASCII") + "\": 400",
                    admins("POST", new JSONObject(create.toString()).put("username", bad).put("email", "y@example.org")
                            .put("csrf_token", csrf(boss)), boss).status == 400);
        check("an email that is not an address: 400", admins("POST", new JSONObject(create.toString()).put("username", "x2")
                .put("email", "x2@").put("csrf_token", csrf(boss)), boss).status == 400);

        JSONObject update = new JSONObject().put("action", "update").put("id", nina.id()).put("role", "admin").put("email", "nina@example.net");
        check("superadmin changes role and email", admins("POST", new JSONObject(update.toString()).put("csrf_token", csrf(boss)), boss).status == 200
                && "admin".equals(AuthStore.adminById(nina.id()).orElseThrow().role())
                && "nina@example.net".equals(AuthStore.adminById(nina.id()).orElseThrow().email()));
        FakeExchange self = admins("POST", new JSONObject(update.toString()).put("id", me.id()).put("role", "viewer").put("csrf_token", csrf(boss)), boss);
        check("nobody changes their own account here: 409, said as such", self.status == 409
                && self.json().optString("error").equals(I18n.tr("server.admins.notSelf")) && "superadmin".equals(AuthStore.adminById(me.id()).orElseThrow().role()));
        // Role and address in one transaction (rule r16): an address that is someone else's keeps the role as it was too.
        long omar = AuthStore.createAdmin("omar", "omar@example.org", "viewer").id();
        FakeExchange taken = admins("POST", new JSONObject(update.toString()).put("role", "viewer").put("email", "OMAR@example.org")
                .put("csrf_token", csrf(boss)), boss);
        check("a new role with an address already someone else's: 409, neither saved (" + taken.status + ")", taken.status == 409
                && taken.json().optString("error").equals(I18n.tr("server.account.email.taken"))
                && "admin".equals(AuthStore.adminById(nina.id()).orElseThrow().role())
                && "nina@example.net".equals(AuthStore.adminById(nina.id()).orElseThrow().email()));
        check("  the store alike: both or neither", AuthStore.updateAdmin(nina.id(), "viewer", "omar@example.org") == AuthStore.Change.EMAIL_TAKEN
                && "admin".equals(AuthStore.adminById(nina.id()).orElseThrow().role()));
        check("  an administrator gone: not found", AuthStore.updateAdmin(999999, "viewer", "") == AuthStore.Change.NOT_FOUND
                && AuthStore.setRole(999999, "viewer") == AuthStore.Change.NOT_FOUND && AuthStore.deleteAdmin(999999) == AuthStore.Change.NOT_FOUND);
        AuthStore.deleteAdmin(omar);
        // Two superadmins: one can change the other. The last one left is protected twice: nobody
        // changes themselves, and the handler refuses to demote or delete the last superadmin.
        AuthStore.setRole(nina.id(), "superadmin");
        String ninaSession = sessionFor("nina");
        self = admins("POST", new JSONObject(update.toString()).put("id", me.id()).put("role", "viewer").put("csrf_token", csrf(boss)), boss);
        check("with another superadmin there, still nobody changes themselves: 409, the role kept", self.status == 409
                && self.json().optString("error").equals(I18n.tr("server.admins.notSelf")) && "superadmin".equals(AuthStore.adminById(me.id()).orElseThrow().role()));
        self = admins("POST", new JSONObject().put("action", "delete").put("id", me.id()).put("csrf_token", csrf(boss)), boss);
        check("  nor deletes themselves: 409, still there", self.status == 409
                && self.json().optString("error").equals(I18n.tr("server.admins.notSelf")) && AuthStore.adminById(me.id()).isPresent());
        check("a second superadmin can change the first", admins("POST", new JSONObject(update.toString()).put("id", me.id())
                .put("role", "admin").put("email", "").put("csrf_token", csrf(ninaSession)), ninaSession).status == 200
                && "admin".equals(AuthStore.adminById(me.id()).orElseThrow().role()));
        check("the demoted one loses the Administrators API at the next request", admins("GET", null, boss).status == 403);
        check("the last superadmin cannot change themselves", admins("POST", new JSONObject(update.toString()).put("id", nina.id())
                .put("role", "viewer").put("csrf_token", csrf(ninaSession)), ninaSession).status == 409
                && AuthStore.activeSuperadmins() == 1);
        // The last superadmin kept by the statement that would demote or remove them, whoever asks (rules r22, r16): until
        // 06/12/2026 only the handler counted the superadmins first, a count two requests at once could both pass.
        int ninaPasskeys = count("SELECT COUNT(*) FROM passkeys WHERE admin_id = " + nina.id());
        check("the store never demotes the last superadmin", AuthStore.setRole(nina.id(), "admin") == AuthStore.Change.LAST_SUPERADMIN
                && "superadmin".equals(AuthStore.adminById(nina.id()).orElseThrow().role()));
        check("  nor removes them: still there, their passkeys kept", AuthStore.deleteAdmin(nina.id()) == AuthStore.Change.LAST_SUPERADMIN
                && AuthStore.adminById(nina.id()).isPresent() && count("SELECT COUNT(*) FROM passkeys WHERE admin_id = " + nina.id()) == ninaPasskeys);
        check("  nor demotes them with a new address: neither saved", AuthStore.updateAdmin(nina.id(), "viewer", "nina.new@example.org")
                == AuthStore.Change.LAST_SUPERADMIN && "superadmin".equals(AuthStore.adminById(nina.id()).orElseThrow().role())
                && "nina@example.net".equals(AuthStore.adminById(nina.id()).orElseThrow().email()));
        check("  kept a superadmin: done", AuthStore.setRole(nina.id(), "superadmin") == AuthStore.Change.DONE);
        AuthStore.setRole(me.id(), "superadmin");

        // Since 06/12/2026 an id is a whole number: "5" and 5.9 were taken as 5 (AuthShapeTest checks the rest of the shape).
        check("deleted by the id written as text: 404, still there", admins("POST", new JSONObject().put("action", "delete")
                .put("id", String.valueOf(nina.id())).put("csrf_token", csrf(boss)), boss).status == 404 && AuthStore.adminById(nina.id()).isPresent());
        String ninaElsewhere = sessionFor("nina");
        FakeExchange del = admins("POST", new JSONObject().put("action", "delete").put("id", nina.id()).put("csrf_token", csrf(boss)), boss);
        check("superadmin deletes an administrator", del.status == 200 && AuthStore.adminById(nina.id()).isEmpty());
        check("... and their sessions close at once", Main.sessionsManager.getUsername(ninaElsewhere.split("=", 2)[1]) == null
                && Main.sessionsManager.getUsername(ninaSession.split("=", 2)[1]) == null);
        check("... with their passkeys and codes", count("SELECT COUNT(*) FROM passkeys WHERE admin_id = " + nina.id()) == 0);
        self = admins("POST", new JSONObject().put("action", "delete").put("id", me.id()).put("csrf_token", csrf(boss)), boss);
        check("nobody deletes themselves: 409, said as such", self.status == 409 && self.json().optString("error").equals(I18n.tr("server.admins.notSelf"))
                && AuthStore.adminById(me.id()).isPresent());
        check("an unknown id: 404", admins("POST", new JSONObject().put("action", "delete").put("id", 999999)
                .put("csrf_token", csrf(boss)), boss).status == 404);
        check("every change is in the audit log, with who did it",
                count("SELECT COUNT(*) FROM audit_log WHERE actor = 'Admin' AND action = 'ADMIN_CREATED'") == 1
                && count("SELECT COUNT(*) FROM audit_log WHERE action = 'ADMIN_UPDATED'") >= 2
                && count("SELECT COUNT(*) FROM audit_log WHERE actor = 'Admin' AND action = 'ADMIN_DELETED'") == 1);
        check("the audit log holds no email address", count("SELECT COUNT(*) FROM audit_log WHERE detail LIKE '%@%'") == 0);
        check("a successful sign-in records the last login", lastLoginAfterSignIn());
    }

    static boolean lastLoginAfterSignIn() throws Exception {
        AuthStore.Admin vera = AuthStore.adminByUsername("vera").orElseThrow();
        AuthStore.loginRecorded(vera.id());
        String last = AuthStore.adminById(vera.id()).orElseThrow().lastLogin();
        return last != null && last.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");
    }
}
