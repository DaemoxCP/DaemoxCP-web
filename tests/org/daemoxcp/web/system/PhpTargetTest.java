package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * PhpTarget (PHP-JAILS.md stage 4): the PHP the PHP page acts on. Which ones there are and which the page opens on
 * (the server's PHP before the move, the default version's jail after it or with no PHP on the server); a version
 * with no jail, or the server's PHP once removed, is none; a jail's commands inside the jail (jexec, pkg -j, php as the
 * jail's nobody in a clean environment), the server's as they were (php through RunAs as nobody); its files below the
 * jail's folder, never through a link; its PHP-FPM processes counted by the jail's id, not every php-fpm of the server.
 * In the sources: nothing of the panel calls forTest; php is run only through PhpTarget.php in the PHP page.
 *
 * Runs anywhere: the commands are fakes.
 */
public class PhpTargetTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> asked = new ArrayList<>();
    static final Map<String, String> settings = new HashMap<>();
    static boolean hostPhp = true;
    static String ps = "";
    static boolean psFails = false;

    static Shell.Result answer(Duration t, String... cmd) {
        String c = String.join(" ", cmd);
        asked.add(c);
        if (c.equals("/usr/sbin/pkg query %n")) return new Shell.Result(0, hostPhp ? "php84\nphp84-gd\nnginx\n" : "nginx\n", false, List.of());
        if (c.startsWith("/usr/sbin/jls -j daemoxcp_php85 jid")) return new Shell.Result(0, "7\n", false, List.of());
        if (c.startsWith("/bin/ps")) return new Shell.Result(psFails ? 1 : 0, psFails ? "ps: kvm_getprocs: Operation not permitted\n" : ps, false, List.of());
        return new Shell.Result(0, "", false, List.of());
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("phptarget");
        String keepConf = PhpJails.confDir, keepRoot = PhpJails.jailsRoot;
        PhpJails.Runner keepJ = PhpJails.runner;
        PhpTarget.Runner keepR = PhpTarget.runner;
        PhpTarget.AsNobody keepN = PhpTarget.asNobody;
        SitePhp.Settings keepSet = SitePhp.settings;
        Path keepV = VirtualHost.vhosts;
        try {
            PhpJails.confDir = Files.createDirectories(root.resolve("conf")).toString();
            PhpJails.jailsRoot = Files.createDirectories(root.resolve("jails")).toString();
            VirtualHost.vhosts = Files.createDirectories(root.resolve("vhosts"));
            PhpJails.runner = (t, env, cmd) -> answer(t, cmd);
            PhpTarget.runner = PhpTargetTest::answer;
            PhpTarget.asNobody = (t, cmd) -> answer(t, prefix("asNobody", cmd));
            SitePhp.settings = new SitePhp.Settings() {
                @Override public String get(String k) { return settings.getOrDefault(k, ""); }
                @Override public void set(String k, String v) { settings.put(k, v); }
            };
            Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php85.conf"), "daemoxcp_php85 {}\n");
            Files.createDirectories(root.resolve("jails/php85/usr/local/etc/php-fpm.d"));
            Files.writeString(root.resolve("jails/php85/usr/local/etc/php-fpm.d/a_example_net.conf"), "[a]\n");

            System.out.println("== 1. Which PHPs, and the one the page opens on ==");
            check("the server's PHP 8.4 and PHP 8.5's jail: " + PhpTarget.all(), PhpTarget.all().size() == 2
                    && PhpTarget.all().get(0).get("id").equals("host") && PhpTarget.all().get(1).get("id").equals("8.5")
                    && PhpTarget.all().get(1).get("sites").equals(1));
            check("before the move: the server's PHP (the sites use it)", PhpTarget.preferred().id().equals("host") && PhpTarget.preferred().host());
            settings.put("php_sites_in_jails", "1");
            check("after the move with Default on 8.4 and no 8.4 jail: still the server's (no jail to open)", PhpTarget.preferred().id().equals("host"));
            settings.put("php_default_version", "8.5");
            check("after the move with Default 8.5: its jail", PhpTarget.preferred().id().equals("8.5") && !PhpTarget.preferred().host());
            settings.remove("php_sites_in_jails");
            hostPhp = false;
            check("no PHP on the server: the default version's jail, and the server's is no PHP to offer",
                    PhpTarget.preferred().id().equals("8.5") && PhpTarget.of("host") == null && PhpTarget.all().size() == 1);
            hostPhp = true;
            check("a version with no jail is none, nor a made-up one", PhpTarget.of("8.4") == null && PhpTarget.of("9.9") == null
                    && PhpTarget.of("8.5;id") == null && PhpTarget.of(null) == null);

            System.out.println("\n== 2. A jail's commands ==");
            PhpTarget j = PhpTarget.of("8.5");
            asked.clear();
            j.fpm(Duration.ofSeconds(5), "restart");
            j.pkg(Duration.ofSeconds(5), "install", "-y", "php85-gd");
            j.php(Duration.ofSeconds(5), "-m");
            check("PHP-FPM inside the jail, pkg -j, php as the jail's nobody in a clean environment: " + asked,
                    asked.equals(List.of("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm restart",
                            "/usr/sbin/pkg -j daemoxcp_php85 install -y php85-gd",
                            "/usr/sbin/jexec -U nobody daemoxcp_php85 /usr/bin/env -i PATH=/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin HOME=/ /usr/local/bin/php -m")));
            PhpTarget h = PhpTarget.of("host");
            asked.clear();
            h.fpm(Duration.ofSeconds(5), "reload");
            h.pkg(Duration.ofSeconds(5), "info", "-e", "php84-gd");
            h.php(Duration.ofSeconds(5), "-v");
            check("the server's as before: its service, its pkg, php as nobody through RunAs: " + asked,
                    asked.equals(List.of("/usr/sbin/service php_fpm reload", "/usr/sbin/pkg info -e php84-gd", "asNobody /usr/local/bin/php -v")));
            check("its files below the jail's folder; the server's where they are",
                    j.file("/usr/local/etc/php.ini").equals(root.resolve("jails/php85/usr/local/etc/php.ini")) && h.file("/usr/local/etc/php.ini").equals(Path.of("/usr/local/etc/php.ini"))
                            && j.pkgPrefix().equals("php85") && h.pkgPrefix().equals("php84"));

            System.out.println("\n== 3. Its PHP-FPM processes ==");
            ps = "0 30000 php-fpm\n0 12000 php-fpm\n7 20480 php-fpm\n7 10240 php-fpm\n7 5000 nginx\n3 9999 php-fpm\n";
            asked.clear();
            long[] jp = j.fpmProcesses(), hp = h.fpmProcesses();
            check("ps asked with one -o per column (\"-o jid=,rss=,comm=\" is a header on FreeBSD)", asked.contains("/bin/ps -ax -o jid= -o rss= -o comm="));
            check("the jail's only (its id 7): 2 processes, 30720 kB: " + jp[0] + " " + jp[1], jp[0] == 2 && jp[1] == 30720);
            check("the server's only (jail 0), not the jails': 2, 42000 kB: " + hp[0] + " " + hp[1], hp[0] == 2 && hp[1] == 42000);
            check("the jail's pools: one per site", j.sitePools() == 1 && h.sitePools() == 0);
            psFails = true;
            check("ps that failed: no count (null), not 0 processes (MAIL-PARITY.md stage 6)", j.fpmProcesses() == null && h.fpmProcesses() == null);
            psFails = false;

            System.out.println("\n== 4. Its files never through a link ==");
            Path secret = Files.writeString(root.resolve("secret"), "the server's\n");
            Files.createSymbolicLink(root.resolve("jails/php85/usr/local/etc/php.ini"), secret);
            boolean refused;
            try {
                j.read("/usr/local/etc/php.ini");
                refused = false;
            } catch (java.io.IOException e) {
                refused = true;
            }
            check("its php.ini a link to a server file: not read", refused && !j.isFile("/usr/local/etc/php.ini"));
            j.replace("/usr/local/etc/php.ini", "memory_limit = 128M\n");
            check("  replaced: the link gone, the server's file untouched", Files.readString(secret).equals("the server's\n")
                    && Files.isRegularFile(root.resolve("jails/php85/usr/local/etc/php.ini"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
            check("a copy's name with a path refused", !copyAllowed(j, "../x") && !copyAllowed(j, ".hidden"));
        } finally {
            PhpJails.confDir = keepConf; PhpJails.jailsRoot = keepRoot; PhpJails.runner = keepJ;
            PhpTarget.runner = keepR; PhpTarget.asNobody = keepN; SitePhp.settings = keepSet; VirtualHost.vhosts = keepV;
            try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }

        System.out.println("\n== 5. In the sources ==");
        List<String> callers = new ArrayList<>();
        try (Stream<Path> s = Files.walk(Path.of("src/main/java"))) {
            for (Path f : s.filter(p -> p.toString().endsWith(".java") && !p.endsWith("PhpTarget.java")).toList())
                if (Files.readString(f).contains("PhpTarget.forTest(")) callers.add(f.getFileName().toString());
        }
        check("nothing of the panel calls forTest: " + callers, callers.isEmpty());
        String target = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/PhpTarget.java"));
        check("php as nobody: the server's through RunAs, a jail's through jexec -U nobody in env -i",
                target.contains("RunAs.run(t, \"nobody\", \"nobody\", cmd)") && target.contains("JAIL_NOBODY = List.of(\"-U\", \"nobody\")")
                        && target.contains("CLEAN_ENV = List.of(\"/usr/bin/env\", \"-i\""));

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    static boolean copyAllowed(PhpTarget t, String name) {
        try {
            t.copyNew("/usr/local/etc/php.ini", name, "rw-------");
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    static String[] prefix(String p, String... cmd) {
        String[] c = new String[cmd.length + 1];
        c[0] = p;
        System.arraycopy(cmd, 0, c, 1, cmd.length);
        return c;
    }
}
