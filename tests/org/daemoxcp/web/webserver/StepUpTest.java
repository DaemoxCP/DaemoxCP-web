package org.daemoxcp.web.webserver;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.security.LoginCodes;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.system.FakeExchange;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Confirming who you are before a dangerous operation (Access.CONFIRMED, AuthHandlers.StepUp), as in DaemoxCP Mail.
 *
 *  1. which requests need it, on the real routes: a POST with system, services, settings or administrators
 *     permissions does; a GET, the actions that only read, the sites, the databases, the account and the
 *     confirmation route itself do not;
 *  2. the route check, end to end: without a recent confirmation 403 with X-Panel-Confirmation: needed and the
 *     handler never runs; the permission comes first; after the confirmation the request passes with its body
 *     intact; after 5 minutes it is asked again; it belongs to the session, not to the administrator;
 *  3. the confirmation: a code by email (once, only this flow's codes, a login code does not count and the other
 *     way round), a code from the server console (only this administrator's), the passkey (needs a domain name),
 *     the CSRF token and the session; a failure goes to the sign-in log for fail2ban.
 *
 * Run it from an empty directory that holds "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.webserver.StepUpTest)
 */
public class StepUpTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;
    static final List<String[]> MAIL = new ArrayList<>();

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static Access route(String path) {
        return Routes.all().stream().filter(r -> r.path().equals(path)).findFirst().orElseThrow().access();
    }

    static String lastCode(int digits) {
        Matcher m = Pattern.compile("\\b(\\d{" + digits + "})\\b").matcher(MAIL.get(MAIL.size() - 1)[2]);
        return m.find() ? m.group(1) : null;
    }

    /** A session for that administrator, as the login opens it; FakeExchange.cookie is set to it. */
    static String session(String username) {
        Object[] s = Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP);
        Main.sessionsManager.setUsername((String) s[1], username);
        FakeExchange.cookie = s[0] + "=" + s[1];
        return (String) s[1];
    }

    static Session sessionObject(String sid) {
        return Main.sessionsManager.sessions.stream().filter(x -> x.code.equals(sid)).findFirst().orElseThrow();
    }

    /** The handler behind the check: it records that it ran and what body it read. */
    static final List<String> REACHED = new ArrayList<>();
    static final com.sun.net.httpserver.HttpHandler STUB = ex -> {
        REACHED.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] ok = "{\"success\":true}".getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, ok.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
    };

    static FakeExchange through(String path, String method, String body) throws Exception {
        REACHED.clear();
        return FakeExchange.run(Access.guard(route(path), STUB), new FakeExchange(method, path, body).withCookie());
    }

    /** The step-up as the page asks it: the "csrf_token" written next to the values goes in the X-CSRF-Token header. */
    static FakeExchange stepUp(JSONObject body) throws Exception {
        JSONObject values = new JSONObject(body.toString());
        Object token = values.remove("csrf_token");
        FakeExchange ex = new FakeExchange("POST", "/api/stepup", values.toString()).withCookie();
        if (token != null) ex.withToken(token.toString());
        return FakeExchange.run(new AuthHandlers.StepUp(), ex);
    }

    public static void main(String[] args) throws Exception {
        org.daemoxcp.web.security.TestHooks.secretsIn(Paths.get("config"));
        PrintStream real = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();
        Main.sessionsManager = new WebSessions();
        FakeExchange.useTemporaryAuthLog();
        System.setOut(real);
        I18n.setCurrent("en");
        LoginCodes.mailer = (to, m) -> MAIL.add(new String[]{to, m.subject(), m.text(), m.html()});
        LoginCodes.synchronousMail = true;
        AuthStore.Admin admin = AuthStore.adminByUsername("Admin").orElseThrow();
        AuthStore.setEmail(admin.id(), "admin@example.org");

        which();
        guard(admin);
        confirmation(admin);
        OUT.println(failures == 0 ? "\nAll checks passed." : "\nFailed checks: " + failures);
        if (failures > 0) System.exit(1);
    }

    static void which() {
        OUT.println("== Which requests need a recent confirmation ==");
        check("PHP: saving php.ini (POST save_ini) needs it", route("/php_config_api").needsConfirmation("POST", "save_ini"));
        check("PHP: reading (GET) does not", !route("/php_config_api").needsConfirmation("GET", null));
        check("PHP: checking a text (validate, validate_security) does not",
                !route("/php_config_api").needsConfirmation("POST", "validate") && !route("/php_config_api").needsConfirmation("POST", "validate_security"));
        check("MySQL: turning remote connections on needs it", route("/mysql_config_api").needsConfirmation("POST", "set_remote_connections"));
        check("MySQL: choosing who reaches it from outside needs it", route("/mysql_config_api").needsConfirmation("POST", "set_remote_access"));
        check("MySQL: validate_mycnf does not", !route("/mysql_config_api").needsConfirmation("POST", "validate_mycnf"));
        check("system: \"Update everything\" needs it", route("/system_api").needsConfirmation("POST", "update_everything"));
        check("system: an action not in the table (the highest permission) needs it", route("/system_api").needsConfirmation("POST", "no_such_action"));
        check("system: the reads (packages_status, rc_status) do not",
                !route("/system_api").needsConfirmation("POST", "packages_status") && !route("/system_api").needsConfirmation("POST", "rc_status"));
        check("settings: saving the report needs it, reading its state does not",
                route("/system_api").needsConfirmation("POST", "report_save") && !route("/system_api").needsConfirmation("POST", "report_status"));
        check("Kafka: a change needs it, a read (status) does not",
                route("/kafka_api").needsConfirmation("POST", "migration_start") && !route("/kafka_api").needsConfirmation("POST", "status"));
        check("services: start, stop, restart need it", route("/services_action").needsConfirmation("POST", null)
                && route("/services_action").needsConfirmation("POST", "2") && route("/services_action").needsConfirmation("POST", "4"));
        check("services: the status the Home reads at every opening is a GET of its own, without it",
                !route("/services_status").needsConfirmation("GET", null) && "home.view".equals(route("/services_status").readPermission()));
        check("cron: a change needs it", route("/cron_api").needsConfirmation("POST", "save"));
        check("administrators: a change needs it, the list does not",
                route("/api/admins").needsConfirmation("POST", "create") && !route("/api/admins").needsConfirmation("GET", null));
        check("sites and databases do not (their own checks stay)",
                !route("/insert_vhost").needsConfirmation("POST", null) && !route("/delete_mysql_user").needsConfirmation("POST", null));
        check("the confirmation route itself never needs it", !route("/api/stepup").needsConfirmation("POST", "code_verify"));
        // F2, F12 (security review 01/12/2026): with the session alone a passkey or the sign-in email became a way back
        // in that outlived the session and passed every later confirmation.
        check("a passkey added or removed, the sign-in email changed: needed", route("/api/account/email/request").needsConfirmation("POST", null)
                && route("/api/account/email/confirm").needsConfirmation("POST", null) && route("/api/passkeys/delete").needsConfirmation("POST", null)
                && route("/api/passkeys/register-options").needsConfirmation("POST", null) && route("/api/passkeys/register").needsConfirmation("POST", null));
        check("the account's page and its theme: not", !route("/api/account").needsConfirmation("GET", null) && !route("/api/theme").needsConfirmation("POST", null));
        boolean pages = Routes.all().stream().filter(r -> r.access().kind() == Access.Kind.PAGE)
                .noneMatch(r -> r.access().needsConfirmation("POST", null));
        check("no page needs it, whatever the method", pages);
    }

    static void guard(AuthStore.Admin admin) throws Exception {
        OUT.println("\n== The route check, end to end ==");
        String sid = session(admin.username());
        String save = new JSONObject().put("action", "save_ini").put("content", "memory_limit = 128M").toString();
        FakeExchange no = through("/php_config_api", "POST", save);
        check("without a confirmation: 403 with X-Panel-Confirmation: needed", no.status == 403
                && "needed".equals(no.responseHeaders.getFirst(Access.CONFIRMATION_HEADER)) && no.json().optBoolean("confirmation_needed"));
        check("... the handler never ran", REACHED.isEmpty());
        check("... and the message says nothing was changed", no.json().optString("error").contains("Nothing was changed"));
        FakeExchange read = through("/php_config_api", "GET", null);
        check("a GET passes without it", read.status == 200 && REACHED.size() == 1);
        FakeExchange validate = through("/php_config_api", "POST", new JSONObject().put("action", "validate").put("content", "x").toString());
        check("validate passes without it, with its body", validate.status == 200 && REACHED.size() == 1 && REACHED.get(0).contains("\"validate\""));

        Main.sessionsManager.markReauthenticated(sid);
        FakeExchange yes = through("/php_config_api", "POST", save);
        check("after the confirmation the request passes", yes.status == 200 && REACHED.size() == 1);
        check("... and the handler reads the body intact", REACHED.size() == 1 && REACHED.get(0).equals(save));

        sessionObject(sid).reauthenticatedAt = Instant.now().minusSeconds(Access.CONFIRMATION_SECONDS + 1);
        check("after 5 minutes it is asked again", through("/php_config_api", "POST", save).status == 403 && REACHED.isEmpty());
        sessionObject(sid).reauthenticatedAt = Instant.now().minusSeconds(Access.CONFIRMATION_SECONDS - 5);
        check("just before 5 minutes it still holds", through("/php_config_api", "POST", save).status == 200);

        String other = session(admin.username());
        check("it belongs to the session: another session of the same administrator is asked",
                through("/php_config_api", "POST", save).status == 403);
        Main.sessionsManager.deleteCookie(other);

        // The permission comes first: a role without services.manage gets "forbidden", not a confirmation.
        String narrow = AuthStore.ROLES.stream().filter(r -> !AuthStore.permissionsOf(r).contains("services.manage")
                && AuthStore.permissionsOf(r).contains("services.view")).findFirst().orElse(null);
        if (narrow != null) {
            long id = AuthStore.createAdmin("Viewer");
            AuthStore.setRole(id, narrow);
            String vs = session("Viewer");
            Main.sessionsManager.markReauthenticated(vs);
            FakeExchange f = through("/php_config_api", "POST", save);
            check("a role without the permission (" + narrow + "): 403 forbidden even when confirmed", f.status == 403
                    && f.json().optBoolean("forbidden") && f.responseHeaders.getFirst(Access.CONFIRMATION_HEADER) == null && REACHED.isEmpty());
        } else check("a role with services.view and without services.manage exists", false);
        FakeExchange.cookie = "Web_Java=nothing";
        check("without a session: 401, not a confirmation", through("/php_config_api", "POST", save).status == 401);

        OUT.println("\n== Your own sign-in methods (F2, F12) ==");
        String mine = session(admin.username());
        String delete = new JSONObject().put("id", 999999).toString();
        sessionObject(mine).signedInAt = Instant.now().minusSeconds(Access.CONFIRMATION_SECONDS + 1);
        FakeExchange later = through("/api/passkeys/delete", "POST", delete);
        check("a passkey removed with a session signed in more than 5 minutes ago and no confirmation: 403, asked",
                later.status == 403 && "needed".equals(later.responseHeaders.getFirst(Access.CONFIRMATION_HEADER)) && REACHED.isEmpty());
        check("  the same for a new passkey and for the sign-in email", through("/api/passkeys/register-options", "POST", "{}").status == 403
                && through("/api/account/email/request", "POST", new JSONObject().put("email", "x@example.org").toString()).status == 403 && REACHED.isEmpty());
        sessionObject(mine).signedInAt = Instant.now().minusSeconds(Access.CONFIRMATION_SECONDS - 5);
        check("signed in less than 5 minutes ago: passes (the first passkey after a console sign-in, with nothing to confirm with)",
                through("/api/passkeys/register-options", "POST", "{}").status == 200 && REACHED.size() == 1);
        check("  but the operations of CONFIRMED still ask", through("/php_config_api", "POST", save).status == 403 && REACHED.isEmpty());
        sessionObject(mine).signedInAt = Instant.now().minusSeconds(Access.CONFIRMATION_SECONDS + 1);
        Main.sessionsManager.markReauthenticated(mine);
        check("confirmed: passes", through("/api/passkeys/delete", "POST", delete).status == 200 && REACHED.size() == 1);
        session(admin.username());
    }

    static void confirmation(AuthStore.Admin admin) throws Exception {
        OUT.println("\n== Confirming who you are ==");
        org.daemoxcp.web.security.TestHooks.resetCodeLimits();
        String sid = session(admin.username());
        String csrf = Main.sessionsManager.getCsrfToken(sid);

        check("without the CSRF token: 403", stepUp(new JSONObject().put("action", "code_request")).status == 403);
        FakeExchange.cookie = "Web_Java=nothing";
        check("without a session: 401", stepUp(new JSONObject().put("action", "code_request").put("csrf_token", csrf)).status == 401);
        session(admin.username());
        sid = FakeExchange.cookie.split("=", 2)[1];
        csrf = Main.sessionsManager.getCsrfToken(sid);

        int before = MAIL.size();
        FakeExchange sent = stepUp(new JSONObject().put("action", "code_request").put("csrf_token", csrf));
        check("a code by email: 200, to the account's own address", sent.status == 200 && MAIL.size() == before + 1
                && MAIL.get(MAIL.size() - 1)[0].equals("admin@example.org") && MAIL.get(MAIL.size() - 1)[1].equals(I18n.t("en", "mail.code.stepUp.subject",
                        java.util.Map.of("server", I18n.t("en", "mail.report.unnamedServer")))));
        String code = lastCode(6);
        String wrong = code.equals("000000") ? "111111" : "000000";
        FakeExchange bad = stepUp(new JSONObject().put("action", "code_verify").put("code", wrong).put("csrf_token", csrf));
        check("a wrong code: 401, not confirmed", bad.status == 401 && !Main.sessionsManager.reauthenticatedWithin(sid, Access.CONFIRMATION_SECONDS));
        check("... and it is a failed sign-in in the log fail2ban reads", authLogHas("LOGIN_FAILURE", "stepup-email"));
        FakeExchange good = stepUp(new JSONObject().put("action", "code_verify").put("code", code).put("csrf_token", csrf));
        check("the right code: 200, confirmed for 5 minutes", good.status == 200 && good.json().optLong("seconds") == Access.CONFIRMATION_SECONDS
                && Main.sessionsManager.reauthenticatedWithin(sid, Access.CONFIRMATION_SECONDS));
        check("the same code twice: 401", stepUp(new JSONObject().put("action", "code_verify").put("code", code).put("csrf_token", csrf)).status == 401);
        check("after it the dangerous request passes", through("/php_config_api", "POST",
                new JSONObject().put("action", "save_ini").toString()).status == 200);

        // A login code is not a confirmation code, and the other way round (one table per flow, r21).
        session(admin.username());
        sid = FakeExchange.cookie.split("=", 2)[1];
        csrf = Main.sessionsManager.getCsrfToken(sid);
        org.daemoxcp.web.security.TestHooks.resetCodeLimits();
        LoginCodes.requestEmailLogin("admin@example.org", FakeExchange.IP);
        String loginCode = lastCode(6);
        check("a sign-in code does not confirm", stepUp(new JSONObject().put("action", "code_verify").put("code", loginCode).put("csrf_token", csrf)).status == 401
                && !Main.sessionsManager.reauthenticatedWithin(sid, Access.CONFIRMATION_SECONDS));
        stepUp(new JSONObject().put("action", "code_request").put("csrf_token", csrf));
        String stepCode = lastCode(6);
        check("a confirmation code does not sign in", LoginCodes.verifyEmailLogin("admin@example.org", stepCode, FakeExchange.IP).isEmpty());
        check("... and it still confirms", stepUp(new JSONObject().put("action", "code_verify").put("code", stepCode).put("csrf_token", csrf)).status == 200);

        // The console code: only this administrator's.
        session(admin.username());
        sid = FakeExchange.cookie.split("=", 2)[1];
        csrf = Main.sessionsManager.getCsrfToken(sid);
        org.daemoxcp.web.security.TestHooks.resetCodeLimits();
        long otherId = AuthStore.adminByUsername("Other").map(AuthStore.Admin::id).orElseGet(() -> AuthStore.createAdmin("Other"));
        String othersCode = LoginCodes.issueConsoleCode(AuthStore.adminById(otherId).orElseThrow());
        check("another administrator's console code: 401", stepUp(new JSONObject().put("action", "console_verify").put("code", othersCode).put("csrf_token", csrf)).status == 401
                && !Main.sessionsManager.reauthenticatedWithin(sid, Access.CONFIRMATION_SECONDS));
        String mine = LoginCodes.issueConsoleCode(admin);
        check("its own console code, written as on the screen: 200", stepUp(new JSONObject().put("action", "console_verify")
                .put("code", mine.substring(0, 4) + " " + mine.substring(4)).put("csrf_token", csrf)).status == 200
                && Main.sessionsManager.reauthenticatedWithin(sid, Access.CONFIRMATION_SECONDS));

        // No email: the code by email is refused with its reason.
        long noMail = AuthStore.createAdmin("NoMail");
        session("NoMail");
        String nm = FakeExchange.cookie.split("=", 2)[1];
        check("an account without email: code_request 409", stepUp(new JSONObject().put("action", "code_request")
                .put("csrf_token", Main.sessionsManager.getCsrfToken(nm))).status == 409);
        check("the passkey on an IP address: 400 (a passkey needs a domain name)", stepUp(new JSONObject().put("action", "passkey_options")
                .put("csrf_token", Main.sessionsManager.getCsrfToken(nm))).status == 400);
        check("an unknown action: 400", stepUp(new JSONObject().put("action", "nothing").put("csrf_token", Main.sessionsManager.getCsrfToken(nm))).status == 400);
        check("NoMail exists only for this test", noMail > 0);
    }

    static boolean authLogHas(String event, String method) {
        try {
            java.lang.reflect.Field f = org.daemoxcp.web.system.AuthLog.class.getDeclaredField("file");
            f.setAccessible(true);
            String log = java.nio.file.Files.readString((java.nio.file.Path) f.get(null));
            return log.lines().anyMatch(l -> l.contains("[" + event + "]") && l.contains("method=" + method));
        } catch (Exception e) {
            return false;
        }
    }
}
