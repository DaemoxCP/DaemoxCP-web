package org.daemoxcp.web.handlers.services;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The Home's services in the pages' shape (PAGES-SHAPE.md): POST /services_action and GET /services_status, the real
 * handlers with the script replaced (ServiceAction.script, jails, jailFpm), then the real service_manager.sh run with
 * a "service" of the test's own, which only writes down what it was asked.
 *
 * <p>Until 06/12/2026 any number from 1 to 10 went to the script, "1" and 1.9 taken as 1 (MySQL's FLUSH commands and
 * Kafka's services with them, with MySQL's root password in the script's environment for every action), the token came
 * in the body, another method was refused in English without Allow, a failure was a bare {"error": true}, and a refused
 * status request was shown as a service stopped.
 *
 * <p>Run it from the folder with src/, with a "database/" directory there (the SQLite path is relative); it starts no
 * service and runs no command as root but sh on a script and a "service" of its own in a temporary folder.
 */
public class ServiceActionTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    /** What the script was asked, "service:action", in order. */
    static final List<String> asked = new ArrayList<>();
    static volatile String answer = "completed";
    static final List<Integer> jailAsked = new ArrayList<>();
    static volatile boolean jailAnswer = true;
    static volatile boolean moved = false;

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        ServiceAction.script = (s, a) -> { asked.add(s + ":" + a); return answer; };
        ServiceAction.jails = () -> moved;
        ServiceAction.jailFpm = a -> { jailAsked.add(a); return jailAnswer; };
        String csrf = bench();
        actions(csrf);
        status();
        script();
        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static String bench() throws Exception {
        PrintStream out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(out);
        FakeExchange.cookie = prefix + "=" + sid;
        FakeExchange.auditTable();
        return Main.sessionsManager.getCsrfToken(sid);
    }

    static FakeExchange post(String body, String token) throws Exception {
        FakeExchange ex = new FakeExchange("POST", "/services_action", body).withCookie();
        return FakeExchange.run(new ServiceAction(), token == null ? ex : ex.withToken(token));
    }

    static FakeExchange pair(Object service, Object action, String token) throws Exception {
        JSONObject b = new JSONObject();
        if (service != null) b.put("service", service);
        if (action != null) b.put("action", action);
        return post(b.toString(), token);
    }

    /** A refusal in the pages' shape: the status, {"success": false, "error": text} and nothing else. */
    static boolean refused(FakeExchange s, int status, String text) {
        JSONObject j;
        try { j = s.json(); } catch (Exception e) { return false; }
        return s.status == status && j.length() == 2 && !j.optBoolean("success", true) && text.equals(j.optString("error"))
                && "application/json; charset=utf-8".equals(s.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(s.responseHeaders.getFirst("Cache-Control"));
    }

    static void actions(String csrf) throws Exception {
        OUT.println("== POST /services_action ==");
        String[] names = {"", "nginx", "php_fpm", "mysql-server"};
        Map<Integer, String[]> verbs = Map.of(1, new String[] {"", "start", "restart", "reload", "stop"},
                2, new String[] {"", "start", "restart", "reload", "stop"}, 3, new String[] {"", "start", "restart", "stop"});
        int[][] offered = {{1, 1}, {1, 2}, {1, 3}, {1, 4}, {2, 1}, {2, 2}, {2, 3}, {2, 4}, {3, 1}, {3, 2}, {3, 3}};
        for (int[] p : offered) {
            asked.clear();
            int lines = FakeExchange.audit("SERVICE_ACTION").size();
            FakeExchange s = pair(p[0], p[1], csrf);
            List<String> written = FakeExchange.audit("SERVICE_ACTION");
            String line = "admin|service=" + names[p[0]] + " action=" + verbs.get(p[0])[p[1]] + " success=true|" + FakeExchange.IP;
            check("service " + p[0] + " action " + p[1] + " (" + names[p[0]] + " " + verbs.get(p[0])[p[1]] + "): 200 {success: true}, the script asked"
                            + " that pair once, one line in the audit log (" + (written.isEmpty() ? "" : written.get(written.size() - 1)) + ")",
                    s.status == 200 && s.json().similar(new JSONObject().put("success", true)) && asked.equals(List.of(p[0] + ":" + p[1]))
                            && written.size() == lines + 1 && written.get(written.size() - 1).equals(line)
                            && "application/json; charset=utf-8".equals(s.responseHeaders.getFirst("Content-Type"))
                            && "no-store".equals(s.responseHeaders.getFirst("Cache-Control")));
        }

        String badAction = I18n.tr("server.home.actionRefused");
        int lines = FakeExchange.audit("SERVICE_ACTION").size();
        // Pairs no button offers: a status (asked with GET /services_status), MySQL's FLUSH commands, Kafka's services,
        // numbers out of range.
        int[][] notOffered = {{1, 5}, {2, 5}, {3, 4}, {3, 5}, {3, 6}, {3, 7}, {3, 8}, {3, 9}, {4, 1}, {4, 2}, {4, 7}, {4, 9}, {4, 10},
                {0, 1}, {1, 0}, {5, 1}, {10, 10}, {-1, 1}, {1, -2}, {2, 6}, {3, 10}};
        for (int[] p : notOffered) {
            asked.clear();
            check("service " + p[0] + " action " + p[1] + ": no button's, refused (400), said, the script never asked",
                    refused(pair(p[0], p[1], csrf), 400, badAction) && asked.isEmpty());
        }
        // Two JSON integers, never read from something else (r4: refused, never cleaned). Written as text: org.json
        // would write 1.0 as 1.
        String[] shapes = {"\"1\", 1", "1, \"2\"", "1.0, 1", "1, 2.0", "1.9, 1", "1, 1.5", "1e0, 1", "true, 1", "1, false", "[1], 1",
                "{\"n\": 1}, 1", "2147483649, 1", "1, 4294967298", "\" 1\", 1", "null, 1", "1, null"};
        for (String p : shapes) {
            asked.clear();
            String[] two = p.split(", (?=[^,]*$)");
            String body = "{\"service\": " + two[0] + ", \"action\": " + two[1] + "}";
            check(body + ": not two integers, refused (400), the script never asked", refused(post(body, csrf), 400, badAction) && asked.isEmpty());
        }
        for (String body : List.of("{\"action\": 1}", "{\"service\": 1}", "{}")) {
            asked.clear();
            check(body + ": a number missing, refused (400), the script never asked", refused(post(body, csrf), 400, badAction) && asked.isEmpty());
        }
        asked.clear();
        check("an object at the top that is not JSON: 400, the script never asked",
                refused(post("service=1&action=1", csrf), 400, I18n.tr("server.common.badRequest")) && asked.isEmpty());
        check("a JSON array: 400, the script never asked",
                refused(post("[1,1]", csrf), 400, I18n.tr("server.common.badRequest")) && asked.isEmpty());
        check("a body beyond its bound (256 bytes): 413, never read further, the script never asked",
                refused(post(new JSONObject().put("service", 1).put("action", 1).put("pad", "x".repeat(300)).toString(), csrf), 413,
                        I18n.tr("server.common.tooLarge")) && asked.isEmpty());
        check("  just within it: answered", post(new JSONObject().put("service", 1).put("action", 1)
                .put("p", "x".repeat(256 - 31)).toString(), csrf).status == 200 && asked.size() == 1);
        lines = FakeExchange.audit("SERVICE_ACTION").size();   // that one was done, and written
        asked.clear();
        check("without the token in the header: 403, the script never asked",
                refused(pair(1, 2, null), 403, I18n.tr("server.common.invalidToken")) && asked.isEmpty());
        check("the token in the body as before 06/12/2026: 403 too, the script never asked",
                refused(post(new JSONObject().put("service", 1).put("action", 2).put("csrf_token", csrf).toString(), null), 403,
                        I18n.tr("server.common.invalidToken")) && asked.isEmpty());
        check("another token: 403, the script never asked",
                refused(pair(1, 2, "0".repeat(csrf.length())), 403, I18n.tr("server.common.invalidToken")) && asked.isEmpty());
        FakeExchange g = FakeExchange.run(new ServiceAction(), new FakeExchange("GET", "/services_action", null).withCookie().withToken(csrf));
        check("another method: 405 with Allow: POST, in the panel's language, the script never asked",
                refused(g, 405, I18n.tr("server.common.methodNotAllowed")) && "POST".equals(g.responseHeaders.getFirst("Allow")) && asked.isEmpty());
        FakeExchange n = FakeExchange.run(new ServiceAction(), new FakeExchange("POST", "/services_action",
                new JSONObject().put("service", 1).put("action", 2).toString()).withToken(csrf));
        check("without a session: 401, the script never asked", refused(n, 401, I18n.tr("server.common.unauthorized")) && asked.isEmpty());
        FakeExchange h = new FakeExchange("POST", "/services_action", new JSONObject().put("service", 1).put("action", 2).toString())
                .withCookie().withToken(csrf);
        h.requestHeaders.set("Host", "evil.example:2096");
        FakeExchange.run(new ServiceAction(), h);
        check("another Host: closed with no answer, the script never asked", h.closed && h.status == -1 && asked.isEmpty());
        check("no line in the audit log for any refusal", FakeExchange.audit("SERVICE_ACTION").size() == lines);

        // What failed: the service said, in the panel's language, the outcome in the audit log.
        String[] shown = {"", "NGINX", "PHP-FPM", "MySQL"};
        for (String out : List.of("failed", "", "completed.", "COMPLETED", "sh: ./install_scripts/service_manager.sh: not found")) {
            answer = out;
            for (int service = 1; service <= 3; service++) {
                asked.clear();
                FakeExchange s = pair(service, 2, csrf);
                List<String> written = FakeExchange.audit("SERVICE_ACTION");
                check("the script says \"" + out + "\" for " + shown[service] + ": 500, the service named, never the script's words,"
                                + " the audit line success=false",
                        refused(s, 500, I18n.tr("server.home.actionFailed", Map.of("service", shown[service])))
                                && !s.text().contains("sh:") && asked.equals(List.of(service + ":2"))
                                && written.get(written.size() - 1).equals("admin|service=" + names[service] + " action=restart success=false|" + FakeExchange.IP));
            }
        }
        answer = "completed";
        check("the failure's text names the service it is about, in both languages",
                I18n.tr("server.home.actionFailed", Map.of("service", "MySQL")).contains("MySQL")
                        && I18n.t("it", "server.home.actionFailed", Map.of("service", "MySQL")).contains("MySQL"));

        // PHP-FPM once every site runs in a jail: the jails', not the server's.
        moved = true;
        for (int action = 1; action <= 4; action++) {
            asked.clear();
            jailAsked.clear();
            FakeExchange s = pair(2, action, csrf);
            List<String> written = FakeExchange.audit("SERVICE_ACTION");
            check("every site in a jail, PHP-FPM action " + action + ": the jails asked, the server's script never, the line says where",
                    s.status == 200 && jailAsked.equals(List.of(action)) && asked.isEmpty()
                            && written.get(written.size() - 1).equals("admin|service=php_fpm action=" + verbs.get(2)[action]
                            + " where=jails success=true|" + FakeExchange.IP));
        }
        jailAnswer = false;
        jailAsked.clear();
        FakeExchange jf = pair(2, 2, csrf);
        List<String> jw = FakeExchange.audit("SERVICE_ACTION");
        check("  a jail that did not: 500, PHP-FPM named, the line success=false",
                refused(jf, 500, I18n.tr("server.home.actionFailed", Map.of("service", "PHP-FPM"))) && jailAsked.equals(List.of(2))
                        && jw.get(jw.size() - 1).equals("admin|service=php_fpm action=restart where=jails success=false|" + FakeExchange.IP));
        jailAnswer = true;
        asked.clear();
        jailAsked.clear();
        check("  NGINX and MySQL stay the server's", pair(1, 2, csrf).status == 200 && pair(3, 2, csrf).status == 200
                && asked.equals(List.of("1:2", "3:2")) && jailAsked.isEmpty());
        jailAsked.clear();
        check("  a pair no button offers is refused before the jails are asked", refused(pair(2, 5, csrf), 400, badAction) && jailAsked.isEmpty());
        moved = false;
    }

    static FakeExchange get(String query) throws Exception {
        return FakeExchange.run(new ServiceStatus(), new FakeExchange("GET", "/services_status" + query, null).withCookie());
    }

    static void status() throws Exception {
        OUT.println("\n== GET /services_status ==");
        Map<String, String> statusPair = Map.of("1", "1:5", "2", "2:5", "3", "3:4");
        for (String service : List.of("1", "2", "3")) {
            for (String out : List.of("completed", "failed")) {
                answer = out;
                asked.clear();
                FakeExchange s = get("?service=" + service);
                check("service " + service + ", the script says " + out + ": 200 {success: true, running: " + out.equals("completed")
                                + "}, the script asked its status (" + statusPair.get(service) + ")",
                        s.status == 200 && s.json().similar(new JSONObject().put("success", true).put("running", out.equals("completed")))
                                && asked.equals(List.of(statusPair.get(service)))
                                && "no-store".equals(s.responseHeaders.getFirst("Cache-Control")));
            }
        }
        answer = "completed";
        String bad = I18n.tr("server.common.badData");
        for (String q : List.of("", "?service=", "?service=4", "?service=0", "?service=%201", "?service=1%20", "?service=01", "?service=1.0",
                "?other=1", "?SERVICE=1")) {
            asked.clear();
            check("\"" + q + "\": refused (400), said, the script never asked", refused(get(q), 400, bad) && asked.isEmpty());
        }
        asked.clear();
        check("?service=%31 (\"1\" escaped): read once, NGINX's status", get("?service=%31").status == 200 && asked.equals(List.of("1:5")));
        asked.clear();
        check("?service=%2531 (\"%31\" escaped): read once, no service's (400), the script never asked",
                refused(get("?service=%2531"), 400, bad) && asked.isEmpty());
        asked.clear();
        check("?other=x&service=3: the service's own value", get("?other=x&service=3").status == 200 && asked.equals(List.of("3:4")));
        asked.clear();
        FakeExchange p = FakeExchange.run(new ServiceStatus(), new FakeExchange("POST", "/services_status?service=1", "{}").withCookie());
        check("another method: 405 with Allow: GET, the script never asked",
                refused(p, 405, I18n.tr("server.common.methodNotAllowed")) && "GET".equals(p.responseHeaders.getFirst("Allow")) && asked.isEmpty());
        FakeExchange n = FakeExchange.run(new ServiceStatus(), new FakeExchange("GET", "/services_status?service=1", null));
        check("without a session: 401, never \"stopped\", the script never asked",
                refused(n, 401, I18n.tr("server.common.unauthorized")) && asked.isEmpty());
        moved = true;
        for (boolean on : new boolean[] {true, false}) {
            jailAnswer = on;
            jailAsked.clear();
            asked.clear();
            FakeExchange s = get("?service=2");
            check("every site in a jail, the jails " + (on ? "running" : "not running") + ": PHP-FPM's state is theirs (status, 5), the server's never asked",
                    s.status == 200 && s.json().optBoolean("running", !on) == on && jailAsked.equals(List.of(5)) && asked.isEmpty());
        }
        jailAsked.clear();
        asked.clear();
        check("  NGINX's state stays the server's", get("?service=1").status == 200 && asked.equals(List.of("1:5")) && jailAsked.isEmpty());
        moved = false;
        jailAnswer = true;
    }

    /** The real service_manager.sh, run with sh and a "service" of the test's own that writes down its arguments. */
    static void script() throws Exception {
        OUT.println("\n== service_manager.sh ==");
        Path dir = Files.createTempDirectory("service-manager");
        Path bin = Files.createDirectories(dir.resolve("bin"));
        Path log = dir.resolve("asked");
        Path script = dir.resolve("service_manager.sh");
        Files.writeString(script, new org.daemoxcp.web.scripts.Services().getScriptContent());
        Path service = bin.resolve("service");
        Files.writeString(service, "#!/bin/sh\necho \"$*|${PANEL_MYSQL_PWD-unset}\" >> " + log + "\n[ -z \"$SERVICE_FAILS\" ]\n");
        service.toFile().setExecutable(true);
        String text = Files.readString(script);
        check("no MySQL password, no mysql, no FLUSH, no Kafka in the script",
                !text.contains("PANEL_MYSQL_PWD") && !text.contains("mysql ") && !text.contains("FLUSH") && !text.contains("kafka"));

        Map<String, String> expected = new java.util.HashMap<>();
        String[] web = {"", "start", "restart", "reload", "stop", "status"};
        for (int a = 1; a <= 5; a++) { expected.put("1:" + a, "nginx " + web[a]); expected.put("2:" + a, "php_fpm " + web[a]); }
        String[] mysql = {"", "start", "restart", "stop", "status"};
        for (int a = 1; a <= 4; a++) expected.put("3:" + a, "mysql-server " + mysql[a]);
        Set<String> handlerPairs = new java.util.HashSet<>();
        ServiceAction.OFFERED.forEach((s, as) -> as.forEach(a -> handlerPairs.add(s + ":" + a)));
        handlerPairs.addAll(Set.of("1:5", "2:5", "3:4"));
        check("the script's pairs are exactly the Home's buttons and its three states", handlerPairs.equals(expected.keySet()));

        for (String fails : new String[] {"", "1"}) {
            List<String> wrong = new ArrayList<>();
            for (int s = 0; s <= 5; s++) {
                for (int a = 0; a <= 11; a++) {
                    Files.deleteIfExists(log);
                    String[] r = run(script, bin, fails, String.valueOf(s), String.valueOf(a));
                    String want = expected.get(s + ":" + a);
                    String said = Files.exists(log) ? Files.readString(log).trim() : "";
                    boolean ok = want == null
                            ? r[0].equals("failed") && r[1].equals("1") && said.isEmpty()
                            : said.equals(want + "|unset") && (fails.isEmpty() ? r[0].equals("completed") && r[1].equals("0")
                                    : r[0].equals("failed") && r[1].equals("1"));
                    if (!ok) wrong.add(s + ":" + a + " -> " + r[0] + "/" + r[1] + "/" + said);
                }
            }
            check((fails.isEmpty() ? "the service does it" : "the service refuses") + ": each pair of the Home runs its service's"
                    + " verb once, nothing else runs anything, \"" + (fails.isEmpty() ? "completed" : "failed") + "\" said"
                    + (wrong.isEmpty() ? "" : " (" + wrong + ")"), wrong.isEmpty());
        }
        for (String[] argv : new String[][] {{}, {"1"}, {"1", "2", "3"}, {"1;id", "1"}, {"1", "1 2"}, {"1:1", ""}, {"1|2", "1"}}) {
            Files.deleteIfExists(log);
            String[] r = run(script, bin, "", argv);
            check("arguments " + java.util.Arrays.toString(argv) + ": \"failed\", nothing run",
                    r[0].equals("failed") && r[1].equals("1") && !Files.exists(log));
        }

        // executeScript, the real one: the last line when it ran, "failed" when it could not.
        Path ok = dir.resolve("ok.sh");
        Files.writeString(ok, "echo completed\n");
        Path quiet = dir.resolve("quiet.sh");
        Files.writeString(quiet, "exit 3\n");
        check("executeScript: a script that says completed", "completed".equals(ServiceAction.executeScript(ok.toString(), "1", "1")));
        check("executeScript: a script that fails saying nothing: \"failed\"", "failed".equals(ServiceAction.executeScript(quiet.toString(), "1", "1")));
        check("executeScript: a script that is not there: not \"completed\"",
                !"completed".equals(ServiceAction.executeScript(dir.resolve("absent.sh").toString(), "1", "1")));
        try (var w = Files.walk(dir)) { for (Path q : w.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(q); }
    }

    /** sh script args, with the test's bin first in PATH and MySQL's old variable set: its output and exit code. */
    static String[] run(Path script, Path bin, String fails, String... argv) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("sh", script.toString()));
        cmd.addAll(List.of(argv));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":/usr/bin:/bin:/usr/sbin:/sbin");
        pb.environment().remove("PANEL_MYSQL_PWD");
        if (!fails.isEmpty()) pb.environment().put("SERVICE_FAILS", fails); else pb.environment().remove("SERVICE_FAILS");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        return new String[] {out, String.valueOf(p.waitFor())};
    }
}
