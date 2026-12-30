package org.daemoxcp.web.content;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.SimplePage;
import org.daemoxcp.web.webserver.WebConfig;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A server without Kafka is a server where the panel never speaks of it (26/12/2026). Kafka is a choice of the
 * installation: its page was not in the menu, but MySQL's page had its card and its warnings, the primary keys' page
 * spoke of Debezium, the check of MySQL's certificates said that Debezium's was missing, and /kafka opened by its address.
 *
 * What is tested here:
 *  - every page in every language, drawn for a server with nginx, PHP and MySQL only: the words are nowhere in what
 *    the browser gets (the trademarks' line of the footer is the law's, and stays);
 *  - the same pages with Kafka still have those parts: a page is not made silent by losing them;
 *  - the page of a service that is not installed answers "page not found", whichever it is; with it, it does not;
 *  - a page's script writes a text about Kafka only after asking panelHas('kafka');
 *  - a text that names it is one of those looked at one by one, with the reason why a server without Kafka does not show it
 *    (the packages' list still said "Java runtime: Kafka and the panel").
 *
 * Run it from the folder with src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.NotInstalledTest
 */
public class NotInstalledTest {

    private static final Pattern WORDS = Pattern.compile("(?i)kafka|debezium");
    private static final Set<String> WITHOUT = Set.of("nginx", "php", "mysql");
    /** The only pages about Kafka itself: a server without it does not have them (part 3). */
    private static final Set<String> ITS_OWN = Set.of("kafka");

    /** The texts that name Kafka or Debezium, or their family (a dot at the end), and why a server without Kafka does not read them. */
    private static final Map<String, String> LOOKED_AT = Map.ofEntries(
            Map.entry("kafka.", "Kafka's own page"), Map.entry("server.kafka.", "the answers to Kafka's own page"),
            Map.entry("nav.kafka", "its entry in the menu, only with it"), Map.entry("footer.notice", "the trademarks' line, for every server"),
            Map.entry("console.menu.", "the terminal menu's option that installs it"), Map.entry("console.kafka.", "its page there"),
            Map.entry("console.part.kafka", "that installation"),
            Map.entry("server.installCheck.memory.text", "how much memory to have before choosing it"),
            Map.entry("hand.kafka-logs", "changed by hand: only with Kafka's own folder of logs"),
            Map.entry("hand.kafka-password", "changed by hand: only with Kafka's own file, and Kafka installed"),
            Map.entry("home.connectors.", "the notice of a stopped connector"), Map.entry("mail.report.", "the report's part, with Kafka Connect only"),
            Map.entry("server.report.", "the same part"), Map.entry("my84.step1", "asks panelHas"), Map.entry("mysqlConf.", "MySQL's page, its part with Kafka"),
            Map.entry("pk.intro", "the page's text with Kafka"), Map.entry("sslPage.", "asks panelHas, or an account a connector uses"),
            Map.entry("server.mysqlSsl.", "a connector's certificate, or its account"), Map.entry("server.java.stops", "withKafka"),
            Map.entry("server.os.bootEnvironments.18", "BootEnvironments asks"), Map.entry("server.os.bootEnvironments.20", "the same"),
            Map.entry("uc.everythingJavaNote", "asks panelHas"),
            Map.entry("server.db.site.notMoved", "a connector that still uses the site's account"),
            Map.entry("server.db.reservedUserName", "the answer to a user's name that begins with cdc_"),
            Map.entry("server.versions.", "a program that is installed"), Map.entry("server.w.my84.", "the MySQL move's connectors, withKafka"),
            Map.entry("server.w.mysql84Preflight.", "the same"), Map.entry("server.w.pkgRole.java", "withKafka"),
            Map.entry("server.w.pkgRole.librdkafka", "a package that is installed"), Map.entry("server.w.useKafkaDep", "only when Kafka's package needs that Java"),
            Map.entry("server.w.turn.kafka4", "the migration of Kafka under way"), Map.entry("server.w.updatesStatus.", "Kafka's packages, or withKafka"));

    static int ok = 0, failed = 0;

    static void check(String what, boolean good) {
        System.out.println((good ? "  OK     " : "  FAILED ") + what);
        if (good) ok++; else failed++;
    }

    /** What is around the words, to find them. */
    static List<String> said(String html) {
        List<String> out = new ArrayList<>();
        Matcher m = WORDS.matcher(html);
        while (m.find() && out.size() < 5)
            out.add(html.substring(Math.max(0, m.start() - 40), Math.min(html.length(), m.end() + 40)).replaceAll("\\s+", " "));
        return out;
    }

    static String page(String raw, String lang, Set<String> installed) {
        String ready = I18n.render(Layout.expand(raw.replace("{{CSRF_TOKEN}}", "token").replace("{{SERVER_LINE}}", "a server"),
                lang, installed, PageGenerator.SUPERADMIN), lang);
        return ready.replace(I18n.escapeHtml(I18n.t(lang, "footer.notice")), "").replace(I18n.t(lang, "footer.notice"), "");
    }

    static FakeExchange ask(String path) throws IOException {
        FakeExchange e = new FakeExchange("GET", path, null);
        e.requestHeaders.set("Host", "panel.example.net:2096");
        new SimplePage(PanelContent::getHomeHtml).handle(e);
        return e;
    }

    static void installed(Set<String> services) {
        WebConfig.useSource(() -> new JSONObject().put("cookie_name", "Web_View").put("panel_host", "panel.example.net")
                .put("panel_port", "2096").put("installed", new JSONArray(services)));
    }

    public static void main(String[] args) throws Exception {
        Path pages = Path.of("src/main/resources/pages"), scripts = Path.of("src/main/resources/assets");
        if (!Files.isDirectory(pages) || !Files.isDirectory(scripts)) {
            check("the sources are here (run from the folder with src/)", false);
            System.exit(1);
        }
        installed(WITHOUT);

        System.out.println("== 1. The pages of a server without Kafka ==");
        Map<String, String> raw = new TreeMap<>();
        try (var list = Files.list(pages)) {
            for (Path p : list.filter(x -> x.toString().endsWith(".html")).toList()) {
                String name = p.getFileName().toString().replace(".html", "");
                raw.put(name, name.equals("admins") ? PanelContent.getAdminsHtml() : Pages.html(name));
            }
        }
        check("the pages are here: " + raw.size(), raw.size() >= 28);
        Set<String> withParts = new TreeSet<>();
        for (var p : raw.entrySet()) {
            if (p.getValue().contains("{{WITH")) withParts.add(p.getKey());
            for (String lang : I18n.LANGUAGES) {
                String without = page(p.getValue(), lang, WITHOUT);
                check(p.getKey() + " (" + lang + "): no mark left", !without.contains("{{") && !page(p.getValue(), lang, PageGenerator.ALL_SERVICES).contains("{{"));
                if (ITS_OWN.contains(p.getKey())) continue;
                List<String> said = said(without);
                check("  never speaks of Kafka" + (said.isEmpty() ? "" : ": " + said), said.isEmpty());
            }
        }

        System.out.println("== 2. With Kafka those parts are there ==");
        check("the pages with a part of their own: " + withParts, withParts.containsAll(Set.of("home", "mysql-config", "primary-keys")));
        for (String name : withParts)
            for (String lang : I18n.LANGUAGES)
                check(name + " (" + lang + ") speaks of it", !said(page(raw.get(name), lang, PageGenerator.ALL_SERVICES)).isEmpty());
        for (var p : raw.entrySet())
            for (Matcher m = Pattern.compile("\\{\\{WITH(?:OUT)?:([a-z]+)\\}\\}").matcher(p.getValue()); m.find(); )
                if (!PageGenerator.ALL_SERVICES.contains(m.group(1))) check(p.getKey() + ": a service the panel does not know, " + m.group(1), false);

        System.out.println("== 3. The page of a service that is not installed ==");
        for (Layout.Section s : Layout.MENU) {
            for (Layout.Item i : s.items()) {
                if (i.requires() == null) continue;
                Set<String> others = new TreeSet<>(PageGenerator.ALL_SERVICES);
                others.remove(i.requires());
                installed(others);
                FakeExchange e = ask(i.href());
                check(i.href() + " without " + i.requires() + ": page not found", e.status == 404);
                installed(PageGenerator.ALL_SERVICES);
                e = ask(i.href());
                check("  with it: not that answer (" + e.status + ")", e.status != 404 && e.status > 0);
            }
        }
        WebConfig.useSource(JSONObject::new);
        check("a panel that does not know its services yet does not say so", ask("/kafka").status != 404);

        System.out.println("== 4. The scripts ask before they write about it ==");
        JSONObject texts = new JSONObject(Files.readString(Path.of("src/main/resources/lang/en.json")));
        int found = 0;
        try (var list = Files.walk(scripts)) {
            for (Path p : list.filter(x -> x.toString().endsWith(".js") && !x.toString().contains("vendor")).sorted().toList()) {
                String name = p.getFileName().toString();
                if (name.equals("kafka.js")) continue;
                String[] lines = Files.readString(p).split("\n");
                for (int n = 0; n < lines.length; n++) {
                    for (Matcher m = Pattern.compile("['\"]([a-zA-Z0-9]+(?:\\.[a-zA-Z0-9_]+)+)['\"]").matcher(lines[n]); m.find(); ) {
                        String text = texts.optString(m.group(1), texts.optString(m.group(1) + ".one", ""));
                        if (!WORDS.matcher(text).find()) continue;
                        found++;
                        check(name + ":" + (n + 1) + " " + m.group(1), asked(lines, n));
                    }
                }
            }
        }
        check("the scripts' texts about Kafka were found: " + found, found >= 6);

        System.out.println("== 5. Every text that names it has been looked at ==");
        TreeSet<String> unknown = new TreeSet<>(), gone = new TreeSet<>(LOOKED_AT.keySet());
        for (String key : texts.keySet()) {
            if (!WORDS.matcher(texts.getString(key)).find()) continue;
            String known = LOOKED_AT.keySet().stream().filter(k -> key.equals(k) || k.endsWith(".") && key.startsWith(k)).findFirst().orElse(null);
            if (known == null) unknown.add(key); else gone.remove(known);
        }
        check("a new one: show it only where Kafka is, then add it to LOOKED_AT with the reason " + unknown, unknown.isEmpty());
        check("none of the list is gone " + gone, gone.isEmpty());

        System.out.println("\n" + ok + " OK, " + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /**
     * The line asks panelHas('kafka'), or its function does before it, or the function uses what only a server with Kafka
     * has: MySQL's page fills kafkaConfig, and opens its window, after asking.
     */
    static boolean asked(String[] lines, int at) {
        for (int n = at; n >= 0; n--) {
            if (lines[n].contains("panelHas('kafka')") || (n != at && lines[n].contains("kafkaConfig["))
                    || lines[n].contains("confirmFixKafka")) return true;
            if (lines[n].matches("\\s*(async )?function .*") && n != at) return false;
        }
        return false;
    }
}
