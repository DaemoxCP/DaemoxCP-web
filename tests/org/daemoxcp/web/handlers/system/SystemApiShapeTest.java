package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.WebSessions;
import org.daemoxcp.web.system.FakeExchange;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;

/**
 * /system_api in the pages' shape (PAGES-SHAPE.md section 12), through the real handler and a real session: what every
 * action of the Home, Updates, Server and Settings pages goes through before its own code. Until 06/12/2026 another
 * method was refused in English and without Allow, the body was read whole and measured after, the token came in the
 * body, and an action of no one's was a 200.
 *
 * The action that runs is update_job_status, which only reads a job kept in memory: nothing else runs on the machine.
 *
 * From a folder that links src/, with a database/ folder of its own:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.SystemApiShapeTest
 */
public class SystemApiShapeTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static FakeExchange post(String body, String token) throws Exception {
        FakeExchange e = new FakeExchange("POST", "/system_api", body).withCookie();
        if (token != null) e.withToken(token);
        return FakeExchange.run(new SystemApi(), e);
    }

    static String error(FakeExchange e) {
        try { return e.json().optString("error"); } catch (Exception x) { return "(not JSON: " + e.text() + ")"; }
    }

    public static void main(String[] args) throws Exception {
        String locks = "Currently locked packages:\nnginx-1.28.0_3,3\nphp84-curl-8.4.19\npython3-3_4\n";
        check("a package is locked when its own line says it, never because of another that begins with its name", SystemApi.isLockedIn(locks, "nginx")
                && SystemApi.isLockedIn(locks, "php84-curl") && SystemApi.isLockedIn(locks, "python3") && !SystemApi.isLockedIn(locks, "php84") && !SystemApi.isLockedIn(locks, "curl"));

        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        org.daemoxcp.web.security.AuthStore.migrate();
        org.daemoxcp.web.security.AuthStore.createAdmin("admin");
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        FakeExchange.cookie = prefix + "=" + sid;
        String csrf = Main.sessionsManager.getCsrfToken(sid);
        KafkaJob job = new KafkaJob("shape-test-job", "test", "nothing");
        SystemApi.sysJobs.put("shape-test-job", job);
        String status = new JSONObject().put("action", "update_job_status").put("jobId", "shape-test-job").toString();
        // The bound as the page's API states it (PAGES-SHAPE.md section 12), written here: never read from the class.
        // 200 000 since 21/12/2026 ("Update everything" sends the changes its confirmation showed), 20 000 before.
        int bound = 200_000;

        System.out.println("== The frame: session, method, token, body");
        FakeExchange s = FakeExchange.run(new SystemApi(), new FakeExchange("POST", "/system_api", status).withToken(csrf));
        check("without a session: 401", s.status == 401);
        FakeExchange otherHost = new FakeExchange("POST", "/system_api", status).withCookie().withToken(csrf);
        otherHost.requestHeaders.set("Host", "evil.example");
        s = FakeExchange.run(new SystemApi(), otherHost);
        check("another Host: 421 and one sentence", s.misdirected());
        s = FakeExchange.run(new SystemApi(), new FakeExchange("GET", "/system_api", null).withCookie().withToken(csrf));
        check("GET: 405 with Allow POST, in the panel's language (" + error(s) + ")", s.status == 405
                && "POST".equals(s.responseHeaders.getFirst("Allow")) && error(s).equals(I18n.tr("server.common.methodNotAllowed")));
        s = post(status, null);
        check("no token: 403", s.status == 403);
        s = post(status, "wrong");
        check("a wrong token: 403", s.status == 403);
        s = post(new JSONObject(status).put("csrf_token", csrf).toString(), null);
        check("the token in the body, as until 06/12/2026: 403", s.status == 403);
        s = post("{\"action\":\"update_job_status\",\"x\":\"" + "a".repeat(bound) + "\"}", csrf);
        check("a body over " + bound + " bytes: 413", s.status == 413);
        s = post("{\"action\":\"update_job_status\",\"x\":\"" + "a".repeat(bound) + "\"}", null);
        check("  the same body without the token: 403, the token looked at before the body", s.status == 403);
        s = post("{\"action\":\"update_job_status\",\"x\":\"" + "a".repeat(bound - 100) + "\",\"jobId\":\"shape-test-job\"}", csrf);
        check("a body just under the bound: answered (" + s.status + ")", s.status == 200 && s.json().optBoolean("success"));
        s = post("not json", csrf);
        check("a body that is not JSON: 400", s.status == 400);

        System.out.println("\n== The action");
        String unknown = I18n.tr("server.w.System_API.23");
        s = post(new JSONObject().put("action", "format_disk").toString(), csrf);
        check("an action of no one's: 400, said (" + error(s) + ")", s.status == 400 && error(s).equals(unknown));
        s = post(new JSONObject().put("action", 5).toString(), csrf);
        check("an action that is a number: 400", s.status == 400 && error(s).equals(unknown));
        s = post(new JSONObject().put("action", new org.json.JSONArray().put("update_job_status")).toString(), csrf);
        check("an action that is a list: 400", s.status == 400 && error(s).equals(unknown));
        s = post("{}", csrf);
        check("no action: 400", s.status == 400 && error(s).equals(unknown));
        s = post(status, csrf);
        check("update_job_status with the token in its header: 200, the job", s.status == 200 && s.json().optBoolean("success")
                && s.json().getJSONObject("job").toString().contains("shape-test-job")
                && "application/json; charset=utf-8".equalsIgnoreCase(s.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(s.responseHeaders.getFirst("Cache-Control")));
        check("  no token in the answer", !s.text().contains(csrf));
        s = post(new JSONObject().put("action", "update_job_status").put("jobId", "gone").toString(), csrf);
        check("a job not there: the action's own answer (success false, said)", s.status == 200 && !s.json().optBoolean("success")
                && error(s).equals(I18n.tr("server.w.System_API.18")));

        SystemApi.sysJobs.remove("shape-test-job");
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
