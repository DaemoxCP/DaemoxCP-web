package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What the weekly report of 28/12/2026 got wrong on a real server, and the panel's own name:
 *
 * <ol>
 *   <li>a service turned off on purpose is not "stopped" ({@link ReportServices});</li>
 *   <li>the PHP the sites run on, in the jails, is in the report: stopped, behind, to update, vulnerable, not read;</li>
 *   <li>no key of the language files ever ends up in the email ("server.os.svc.phpFpmAlt" did);</li>
 *   <li>the panel's name: when the administrators use another one it is said, and only a passkey's name can become it.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ReportStateTest
 */
public class ReportStateTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Map<String, Object> jail(Object... keysAndValues) {
        Map<String, Object> m = new HashMap<>(Map.of("version", "8.5", "running", true, "freebsd", "15.1-RELEASE-p8", "hostFreebsd", "15.1-RELEASE-p8",
                "behind", false, "packages", List.of(), "vulnerable", List.of()));
        for (int i = 0; i < keysAndValues.length; i += 2)
            if (keysAndValues[i + 1] == null) m.remove(keysAndValues[i]); else m.put((String) keysAndValues[i], keysAndValues[i + 1]);
        return m;
    }

    static int urgency(Map<String, Object> state, int sites) {
        JSONObject o = ReportPhp.toDo("8.5", state, sites);
        return o == null ? -1 : o.getInt("urgency");
    }

    /** What the report calls stopped when only this service is installed, and it does not run. */
    static List<String> stopped(String service, boolean startsWithServer, boolean sitesOnServersPhp) {
        ReportServices.Ask real = ReportServices.server;
        ReportServices.server = new ReportServices.Ask() {
            @Override public boolean installed(String name) { return name.equals(service); }
            @Override public boolean runs(String name) { return false; }
            @Override public String missing(String name) { return startsWithServer ? null : name + "_enable=YES"; }
        };
        try { return ReportServices.stopped(ReportServices.look(ReportPhp.services(sitesOnServersPhp))); }
        finally { ReportServices.server = real; }
    }

    static JSONObject data(JSONArray services, JSONArray jails) {
        return new JSONObject().put("services", services).put("php", new JSONObject().put("jails", jails)).put("todo", new JSONArray());
    }

    static String text(String lang, JSONObject d) {
        return ReportMail.message(new ReportMail.Context(lang, "panel.example.net", "admin@example.net", true, "weekly", ZonedDateTime.now()), d).text();
    }

    /** Every key of the language files. */
    static java.util.Set<String> keys() throws Exception {
        try (var in = ReportStateTest.class.getResourceAsStream("/lang/en.json")) {
            return new JSONObject(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).keySet();
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. Stopped, or turned off ==");
        check("php_fpm not set to start and no site on the server's PHP: turned off", stopped("php_fpm", false, false).isEmpty());
        check("php_fpm not set to start and a site on it: stopped", stopped("php_fpm", false, true).equals(List.of("php_fpm")));
        check("php_fpm set to start and not running: stopped", stopped("php_fpm", true, false).equals(List.of("php_fpm")));
        check("Kafka not set to start: turned off; set to start: stopped", stopped("kafka", false, false).isEmpty() && stopped("kafka", true, false).equals(List.of("kafka")));
        check("nginx and MySQL not running are always news", stopped("nginx", false, false).equals(List.of("nginx")) && stopped("mysql-server", false, false).equals(List.of("mysql-server")));
        check("the firewall and fail2ban are looked at too", stopped("pf", true, false).equals(List.of("pf")) && stopped("fail2ban", true, false).equals(List.of("fail2ban")));

        System.out.println("\n== 2. PHP's jails ==");
        check("all in order: nothing to do", urgency(jail(), 2) == -1);
        check("stopped with sites: the most urgent", urgency(jail("running", false), 2) == 0);
        check("stopped without sites: nothing to do", urgency(jail("running", false), 0) == -1);
        check("a vulnerable package and an update waiting: security", urgency(jail("vulnerable", List.of("php85-8.5.12"), "packages", List.of("php85")), 1) == 1);
        check("a vulnerable package with no update yet: nothing to do", urgency(jail("vulnerable", List.of("php85-8.5.12")), 1) == -1);
        check("its FreeBSD behind the server's: security", urgency(jail("behind", true, "freebsd", "15.1-RELEASE-p6"), 1) == 1);
        check("only updates: less urgent", urgency(jail("packages", List.of("a", "b")), 1) == 2);
        check("pkg did not answer: said, never \"up to date\"", urgency(jail("packages", null), 1) == 3 && urgency(jail("vulnerable", null), 1) == 3);
        JSONObject noList = ReportPhp.toDo("8.5", jail("vulnerable", null, "vulnerableListWhy", "No address record"), 1), noPackages = ReportPhp.toDo("8.5", jail("packages", null), 1);
        check("  the list of vulnerabilities missing is not \"its updates are not known\": its own title, and pkg's reason",
                !noList.getString("title").equals(noPackages.getString("title")) && noList.getString("what").contains("No address record") && !noList.getString("what").equals(noPackages.getString("what")));

        JSONObject old = ReportPhp.toDo("8.5", jail("vulnerable", List.of(), "vulnerableListWhy", "No address record"), 1);
        check("  only the newest list missing: its own title, never \"update\" (" + old.getString("title") + ")", old.getInt("urgency") == 3 && old.getString("what").contains("No address record")
                && !old.getString("title").equals(ReportPhp.toDo("8.5", jail("packages", List.of("a")), 1).getString("title")) && !old.getString("title").equals(noList.getString("title")));
        JSONObject both = ReportPhp.toDo("8.5", jail("packages", null, "vulnerable", List.of("curl-8.1")), 1);
        check("  the updates not known and a vulnerable package: it is named, without saying what the updates do (" + both.getString("what") + ")", both.getInt("urgency") == 1
                && both.getString("title").equals(noPackages.getString("title")) && both.getString("what").contains("curl-8.1"));

        System.out.println("\n== 3. The email ==");
        JSONArray services = new JSONArray();
        for (String[] s : SystemUpgrade.SERVICES)
            services.put(new JSONObject().put("name", s[0]).put("what", s[1]).put("active", s[0].equals("nginx") || s[0].equals("mysql-server"))
                    .put("off", s[0].startsWith("kafka") || s[0].equals("php_fpm")));
        JSONArray jails = new JSONArray().put(new JSONObject(jail("vulnerable", List.of("php85-8.5.12"), "packages", List.of("a", "b"))).put("sites", 3))
                .put(new JSONObject(jail("version", "8.4", "running", false)).put("sites", 1)).put(new JSONObject(jail("version", "8.3", "packages", null, "vulnerable", null)).put("sites", 0));
        for (String lang : List.of("en", "it")) {
            String t = text(lang, data(services, jails)), one = t.replaceAll("\\s+", " ");
            check(lang + ": 2 of 3 services count, the turned-off ones are apart",
                    one.contains(I18n.t(lang, "mail.report.fact.nOfTotal", Map.of("n", 2, "total", 3))) && one.contains(I18n.t(lang, "mail.report.list.turnedOff")));
            check(lang + ": each jail with its version", one.contains("PHP 8.5") && one.contains("PHP 8.4") && one.contains("PHP 8.3") && one.contains("php85-8.5.12"));
            List<String> keys = new ArrayList<>();
            for (String k : keys()) if (k.contains(".") && k.length() > 8 && t.contains(k)) keys.add(k);
            check(lang + ": no key of the language files in the email" + (keys.isEmpty() ? "" : ": " + keys), keys.isEmpty());
        }
        for (String[] s : SystemUpgrade.SERVICES) check(s[0] + " has a name, not a key", !keys().contains(s[1]));

        System.out.println("\n== 4. The panel's name ==");
        check("the passkeys are for another name: said", PanelName.usedInstead("old.example.net", List.of("new.example.net")).equals("new.example.net"));
        check("one of them is for the panel's: nothing to say", PanelName.usedInstead("Old.example.net", List.of("new.example.net", "old.example.net")).isEmpty());
        check("no passkey, or an address in place of the name: nothing to say",
                PanelName.usedInstead("old.example.net", List.of()).isEmpty() && PanelName.usedInstead("198.51.100.7", List.of("new.example.net")).isEmpty());
        check("two other names: which one is the panel's is not guessed", PanelName.usedInstead("old.example.net", List.of("a.example.net", "b.example.net")).isEmpty());
        check("the name of the request can become the panel's when a passkey was made for it",
                PanelName.canBecome("old.example.net", "new.example.net", List.of("new.example.net")));
        check("  not without one, not the same name, not an address",
                !PanelName.canBecome("old.example.net", "stranger.example.com", List.of("new.example.net")) && !PanelName.canBecome("old.example.net", "old.example.net", List.of("old.example.net"))
                        && !PanelName.canBecome("old.example.net", "198.51.100.7", List.of("198.51.100.7")));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
