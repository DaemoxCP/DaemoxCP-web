package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The panel on another port than the one proposed (26/12/2026).
 *  1. a port is refused when a program of this server has it, saying which and what to use instead; below 1024 because
 *     the web part is not root. The advice never names 443, which is the sites';
 *  2. no other place has the panel's port written in: the few that may are listed here, with why.
 * From a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PortsTest
 */
public class PortsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String panel(int port, String... listening) { return OwnPorts.problem(port, 2096, p -> listening.length > 0 ? listening[0] : null); }

    static String taken(int port, String program) {
        return I18n.tr("console.port.taken", Map.of("port", String.valueOf(port), "program", program, "free", "2053, 2083, 2087, 2096, 8443"));
    }

    /** The lines where a source says 2096 outside its comments. */
    static List<String> fixed(String source) {
        List<String> out = new ArrayList<>();
        for (String l : source.split("\n")) {
            String t = l.strip();
            if (t.startsWith("*") || t.startsWith("//") || t.startsWith("/*")) continue;
            int comment = t.indexOf(" // ");
            if (comment > 0) t = t.substring(0, comment);
            if (Pattern.compile("(?<![0-9])2096(?![0-9])").matcher(t).find()) out.add(t);
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        for (String l : new String[]{"en", "it"}) {
            I18n.setCurrent(l);
            System.out.println("== 1. " + l + ": the ports that can be chosen");
            for (int port : new int[]{2053, 2083, 2087, 2096, 8443, 1024, 65535}) check("on " + port + ": nothing to say", panel(port) == null);
            for (int port : new int[]{1, 21, 22, 80, 443, 1023}) check("on " + port + ": refused, only root may listen there", I18n.tr("console.cfg.portRange").equals(panel(port)));
            check("on MySQL's port: refused, saying whose it is", taken(3306, "MySQL").equals(panel(3306)));
            check("on Kafka's and Kafka Connect's: the same", taken(9092, "Kafka").equals(panel(9092)) && taken(9093, "Kafka").equals(panel(9093)) && taken(8083, "Kafka Connect").equals(panel(8083)));
            check("on the ports FTP receives the files on: the same, and not beside them", taken(2100, "FTP").equals(panel(2100)) && taken(2199, "FTP").equals(panel(2199))
                    && panel(2099) == null && panel(2200) == null);
            check("another program listens there: refused with its name", taken(9000, "grafana").equals(panel(9000, "grafana")));
            check("the panel itself, still on the port of before: nothing to say", panel(2087, "java") == null);
            check("the port it has already is not asked again", OwnPorts.problem(443, 443, p -> "nginx") == null);
            String advice = new OutsideCheck.Result(OutsideCheck.Answer.WRONG_PORT, "web1.example.net", 9443, 0, "198.51.100.7").fix();
            check("the advice for a port Cloudflare does not carry: ports the panel can have (" + advice + ")", advice.contains("2053, 2083, 2087, 2096, 8443") && !Pattern.compile("(?<![0-9])443").matcher(advice).find());
            JSONObject texts = new JSONObject(Files.readString(Path.of("src/main/resources/lang/" + l + ".json")));
            boolean good = true;
            for (Matcher m = Pattern.compile("[0-9]{2,5}").matcher(texts.getString("console.cfg.portHint")); m.find(); ) {
                int port = Integer.parseInt(m.group());
                good &= port == 1024 || port == 65535 || OutsideCheck.HTTPS_PORTS.contains(port) && OwnPorts.problem(port, -1, p -> null) == null;
            }
            check("every port proposed can be chosen and goes through Cloudflare (" + texts.getString("console.cfg.portHint") + ")", good);
            TreeSet<String> say = new TreeSet<>();
            for (String k : texts.keySet()) if (Pattern.compile("(?<![0-9])2096(?![0-9])").matcher(texts.getString(k)).find()) say.add(k);
            check("in the texts only where one is proposed " + say, say.equals(new TreeSet<>(List.of("console.cfg.portHint", "server.outside.wrongPort.fix"))));
        }
        check("a port typed", OwnPorts.number("2087") == 2087 && OwnPorts.number("0") == -1 && OwnPorts.number("70000") == -1 && OwnPorts.number("") == -1 && OwnPorts.number(null) == -1);
        String form = Files.readString(Path.of("src/main/java/org/daemoxcp/web/gui/ModifyData.java"));
        check("the form asks it before it saves", form.contains("OwnPorts.problem(port, savedPort, OwnPorts::listening)"));
        String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        String main = Files.readString(Path.of("src/main/java/org/daemoxcp/web/Main.java"));
        int repairs = start.indexOf("private static void bootRepairs()"), pf = start.indexOf("PfPolicy.ensure()", repairs);
        int common = main.indexOf("RootPartStart.startCommon()"), listens = main.indexOf("RootPartStart.startWebServer()", common);
        check("every start opens it in pf before it listens", repairs > 0 && pf > repairs && start.indexOf("\n    }\n", repairs) > pf
                && start.contains("if (Main.nonInteractive) bootRepairs();") && common > 0 && listens > common);
        if ("FreeBSD".equals(System.getProperty("os.name"))) {
            try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
                check("who listens now, from sockstat: this test itself (" + OwnPorts.listening(s.getLocalPort()) + ")", "java".equals(OwnPorts.listening(s.getLocalPort())));
            }
            check("  and nobody on a port nobody has", OwnPorts.listening(1) == null);
        }

        System.out.println("\n== 2. The port written in");
        check("the search finds one", fixed("  // 2096\n   * 2096\n  x(\"https://127.0.0.1:2096/\"); // y\n  y = 20961;").equals(List.of("x(\"https://127.0.0.1:2096/\");")));
        Map<String, String> may = Map.of("InstallCheck.java", "no port in the configuration",
                "OutsideCheck.java", "Cloudflare's list", "GuidedSetup.java", "the one proposed", "DatabaseManager.java", "the first configuration");
        TreeSet<String> found = new TreeSet<>();
        try (Stream<Path> w = Files.walk(Path.of("src/main/java").toRealPath())) {
            for (Path p : w.filter(f -> f.toString().endsWith(".java")).toList()) if (!fixed(Files.readString(p)).isEmpty()) found.add(p.getFileName().toString());
        }
        check("only where there is nothing to read it from: " + found, found.equals(new TreeSet<>(may.keySet())));
        try (Stream<Path> w = Files.walk(Path.of("src/main/resources/pages").toRealPath())) {
            List<String> pages = w.filter(f -> f.toString().matches(".*\\.(js|html)")).filter(f -> {
                try { return !fixed(Files.readString(f)).isEmpty(); } catch (java.io.IOException e) { return true; }
            }).map(f -> f.getFileName().toString()).toList();
            check("none in the pages " + pages, pages.isEmpty());
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
