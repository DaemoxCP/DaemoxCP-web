package org.daemoxcp.web.content;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
import java.util.stream.Stream;

/**
 * The README says everything the panel writes on a server, and every address it connects to. Whoever distrusts a panel
 * reads that part first, and one place left out is enough not to believe the rest. A list kept by hand is wrong at the
 * first change, so here the code is read and compared with it:
 *
 *  1. every path of the system named in the sources is in the README's table, in both languages, or in the list below of
 *     what is only read, run or temporary, with the reason;
 *  2. every host named in the sources is in the README's table of the connections, or is only a link of a page;
 *  3. nothing in the lists below is there for nothing;
 *  4. the project's public key is the same in the README, in SECURITY.md and in the update's program.
 *
 * Anywhere (it reads the sources): java -cp "tests:target/classes" org.daemoxcp.web.content.WhatItTouchesTest
 */
public class WhatItTouchesTest {

    /** Named in the code and not written by the panel on the server, by reason. A name covers what is under it. */
    static final Map<String, List<String>> NOT_WRITTEN = Map.of(
            "programs it runs, and what comes with a package", List.of("/usr/local/bin", "/usr/local/lib", "/usr/local/libexec", "/usr/local/share",
                    "/usr/local/sbin/acme.sh", "/usr/local/sbin/nginx", "/usr/local/sbin/php-fpm", "/usr/local/sbin/pkg", "/usr/local/sbin/pure-ftpd",
                    "/usr/local/etc/php.ini-development", "/usr/local/etc/php.ini-production", "/usr/local/etc/newsyslog.conf.d/acme.sh.conf",
                    "/usr/local/etc/rc.d/kafka", "/usr/local/etc/rc.d/kafka_connect", "/usr/local/etc/rc.d/mysql-server"),
            "only looked at: the mail panel's, named by a class both panels share; and the folder MySQL's package makes", List.of("/usr/local/etc/postfix/main.cf", "/usr/local/etc/postfix/master.cf", "/var/db/mysql_secure"),
            "FreeBSD's, only read", List.of("/boot/kernel", "/boot/loader.conf", "/boot/loader.conf.local", "/etc/cron.d", "/etc/crontab",
                    "/etc/freebsd-update.conf", "/etc/fstab", "/etc/jail.conf", "/etc/newsyslog.conf", "/etc/newsyslog.conf.d", "/etc/pkg/FreeBSD.conf",
                    "/etc/rc", "/etc/rc.d", "/etc/rc.shutdown", "/etc/rc.subr", "/etc/services", "/etc/ssl/cert.pem", "/var/cron/deny", "/var/empty"),
            "FreeBSD's own programs write it when the panel runs them", List.of("/var/db/freebsd-update", "/var/db/pkg", "/var/db/zoneinfo", "/var/db/locate.database"),
            "logs of the system, only read", List.of("/var/log/acme.sh.log", "/var/log/all.log", "/var/log/cron", "/var/log/daemon.log", "/var/log/messages",
                    "/var/log/nginx-error.log", "/var/log/kafka-connect.log", "/usr/local/var/log"),
            "places where a MySQL installed by somebody else keeps its settings, only read", List.of("/etc/my.cnf", "/etc/my.cnf.d", "/etc/mysql"),
            "inside a jail, not on the server", List.of("/etc/ftp.pem", "/etc/pure-ftpd.conf", "/var/sign-in", "/var/log/php-fpm.log", "/var/log/php_errors.log"),
            "gone at the next start of the server, or at the end of the work", List.of("/var/run", "/var/tmp"),
            "the names of FreeBSD Web Panel, before the panel had its own", List.of("/var/db/webpanel", "/usr/local/etc/php82-fpm.d", "/usr/local/etc/php83-fpm.d",
                    "/usr/local/etc/php84-fpm.d"));

    /** Folders others write in too: here it is not enough that the folder is in the table, the name must be. */
    static final Set<String> SHARED = Set.of("/etc/", "/usr/local/etc/", "/usr/local/sbin/", "/usr/local/etc/rc.d/", "/usr/local/etc/cron.d/", "/usr/local/etc/newsyslog.conf.d/",
            "/usr/local/etc/fail2ban/", "/etc/jail.conf.d/", "/var/log/", "/var/db/", "/var/cron/", "/boot/", "/home/", "/root/");

    /** The class that holds the links at the foot of every page (the support, the author, Telegram): nobody connects to them. */
    static final String ONLY_LINKS = "Pages.java";

    /** Hosts asked by FreeBSD's programs when the panel runs them: the sources do not name them. */
    static final Map<String, String> THROUGH_PROGRAMS = Map.of("\"audit\", \"-F\"", "vuxml.freebsd.org");

    static final Pattern PATHS = Pattern.compile("(?<![A-Za-z0-9_.}$/-])/(?:etc|boot|var|usr/local|home|root)/[A-Za-z0-9_@%.+-]+(?:/[A-Za-z0-9_@%.+-]+)*");
    static final Pattern HOSTS = Pattern.compile("https?://([A-Za-z0-9.-]*[A-Za-z][A-Za-z0-9.-]*)");
    static final Pattern CODE = Pattern.compile("`([^`]+)`");

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The code without its comments: a comment may name a path of another program. */
    static String code(Path file) throws IOException {
        String t = Files.readString(file, StandardCharsets.UTF_8);
        if (file.toString().endsWith(".java")) t = t.replaceAll("(?s)/\\*.*?\\*/", "");
        StringBuilder out = new StringBuilder();
        for (String l : t.split("\n")) if (!l.matches("\\s*(//|#).*")) out.append(l).append('\n');
        return out.toString();
    }

    static String part(String text, String from, String to) {
        int a = text.indexOf("\n" + from + "\n"), b = text.indexOf("\n" + to + "\n", a + 1);
        return a < 0 || b < 0 ? "" : text.substring(a, b);
    }

    /** What the table says is written: the names in the first column, and those of the second under a shared folder. */
    static Set<String> written(String table) {
        Set<String> out = new TreeSet<>();
        for (String row : table.split("\n")) {
            if (!row.startsWith("| ")) continue;
            String[] cell = row.split(" \\| ", 2);
            List<String> folders = new ArrayList<>();
            for (Matcher m = CODE.matcher(cell[0]); m.find(); ) {
                if (!m.group(1).startsWith("/")) continue;
                out.add(m.group(1));
                if (m.group(1).endsWith("/")) folders.add(m.group(1));
            }
            for (Matcher m = CODE.matcher(cell.length > 1 ? cell[1] : ""); m.find(); ) {
                String name = m.group(1);
                if (name.startsWith("/")) out.add(name);
                else for (String f : folders) out.add(f + name);
            }
        }
        return out;
    }

    static boolean covered(String path, Set<String> written) {
        for (String w : written) {
            if (path.equals(w) || (path + "/").equals(w) || w.startsWith(path + "/")) return true;
            if (!SHARED.contains(w) && path.startsWith(w.endsWith("/") ? w : w + "/")) return true;
            int hole = w.indexOf('<');
            if (hole > 0 && path.startsWith(w.substring(0, hole))) return true;
        }
        return false;
    }

    static String notWritten(String path) {
        for (List<String> names : NOT_WRITTEN.values()) for (String n : names) if (path.equals(n) || path.startsWith(n + "/")) return n;
        return null;
    }

    /** The headings of a README, those in its examples left out. */
    static List<String> headings(String file) throws IOException {
        return Files.readString(Path.of(file)).replaceAll("(?sm)^```.*?^```", "").lines().filter(l -> l.matches("#+ .*")).toList();
    }

    /** The file, then its headings that stand where these stand in README.md: the two READMEs have the same parts in the same order. */
    static String[] named(String file, String... english) throws IOException {
        List<String> first = headings("README.md"), here = headings(file), out = new ArrayList<>(List.of(file));
        if (first.size() != here.size()) throw new IllegalStateException(file + ": " + here.size() + " headings, README.md " + first.size());
        for (String e : english) {
            if (!first.contains(e)) throw new IllegalStateException("README.md has no \"" + e + "\"");
            out.add(here.get(first.indexOf(e)));
        }
        return out.toArray(new String[0]);
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> paths = new TreeMap<>(), hosts = new TreeMap<>();
        List<Path> sources;
        try (Stream<Path> s = Files.walk(Path.of("src/main"))) {
            sources = s.filter(p -> p.toString().matches(".*\\.(java|sh|conf|py|php)")).sorted().toList();
        }
        for (Path f : sources) {
            String text = code(f);
            if (f.endsWith("PathMigration.java")) text = text.replaceAll("rename\\(\"[^\"]*\"", "");    // what it moves away from
            for (Matcher m = PATHS.matcher(text); m.find(); ) paths.putIfAbsent(m.group().replaceAll("(\\.X{6}|[.%])+$", ""), f.getFileName().toString());
            for (Map.Entry<String, String> p : THROUGH_PROGRAMS.entrySet()) if (text.contains(p.getKey())) hosts.putIfAbsent(p.getValue(), f.getFileName().toString());
            if (!f.endsWith(ONLY_LINKS)) for (Matcher m = HOSTS.matcher(text); m.find(); ) hosts.putIfAbsent(m.group(1).toLowerCase(java.util.Locale.ROOT), f.getFileName().toString());
        }
        check("the sources read: " + sources.size() + " files, " + paths.size() + " paths, " + hosts.size() + " hosts", sources.size() > 200 && paths.size() > 100 && hosts.size() > 7);

        Set<String> used = new TreeSet<>();
        String[] parts = {"### What it changes", "### Your own firewall rules", "### What it connects to", "### Removing the panel, keeping the sites"};
        for (String[] g : new String[][]{named("README.md", parts), named("README.it.md", parts)}) {
            String readme = Files.readString(Path.of(g[0]));
            Set<String> written = written(part(readme, g[1], g[2]));
            check(g[0] + ": its table names " + written.size() + " places", written.size() > 60);
            List<String> missing = new ArrayList<>();
            for (Map.Entry<String, String> e : paths.entrySet()) {
                String n = notWritten(e.getKey());
                if (n != null) used.add(n);
                else if (!covered(e.getKey(), written)) missing.add(e.getKey() + " (" + e.getValue() + ")");
            }
            check(g[0] + ": every place the code names is in the table " + missing, missing.isEmpty());
            String table = part(readme, g[3], g[4]).toLowerCase(java.util.Locale.ROOT);
            List<String> unsaid = new ArrayList<>();
            for (Map.Entry<String, String> e : hosts.entrySet()) {
                String h = e.getKey();
                if (h.equals("localhost") || h.matches("127\\..*")) continue;
                if (!table.contains("`" + h + "`")) unsaid.add(h + " (" + e.getValue() + ")");
            }
            check(g[0] + ": every host the code names is in the table of the connections " + unsaid, unsaid.isEmpty());
        }
        List<String> idle = new ArrayList<>();
        for (List<String> names : NOT_WRITTEN.values()) for (String n : names) if (!used.contains(n)) idle.add(n);
        check("nothing in the list of what is not written is there for nothing " + idle, idle.isEmpty());
        check("the class with the links of the pages is there", sources.stream().anyMatch(p -> p.endsWith(ONLY_LINKS)));

        // The net itself: a place that is not said must be seen.
        check("a place the table does not name is seen", !covered("/etc/ntp.conf", written(part(Files.readString(Path.of("README.md")), "### What it changes", "### Your own firewall rules")))
                && notWritten("/etc/ntp.conf") == null);

        Matcher key = Pattern.compile("BEGIN PUBLIC KEY-----\\s+([A-Za-z0-9+/=]{40,})\\s+-----END").matcher(Files.readString(Path.of("src/main/resources/upgrade/daemoxcp-web-update.sh")));
        check("the update's program has the project's public key", key.find());
        for (String f : List.of("README.md", "README.it.md", "SECURITY.md", "SECURITY.it.md"))
            check(f + ": the same key", Files.readString(Path.of(f)).contains(key.group(1)));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
