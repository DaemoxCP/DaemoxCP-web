package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * HostPhp (PHP-JAILS.md stage 7): the server's own PHP removed once every site runs in a jail, and its way back, against
 * a fake pkg that keeps the installed packages, their locks and who depends on whom, a fake rc, and a fake
 * /usr/local/etc with the server's PHP configuration (and a link in it to a file of root's, never followed). Checked: the
 * refusals before anything (sites not moved, a site still on the server's PHP, its PHP-FPM running, the default jail not
 * running, another package depending on PHP); a removal in its order (the default version written, the configuration
 * kept in root's folder, the list to lock again written before unlocking, pkg delete, what pkg left removed); pkg delete
 * failing halfway (what went installed again, the locks put back, the server's PHP as it was); the way back (installed
 * again, the configuration put back, the locks put back, PHP-FPM left off); the state for the page; PHP using a protected
 * package that is not its own (sqlite3, PackageOrder): unlocked while PHP is installed again, or pkg puts another one in
 * its place.
 *
 * Run as root on the FreeBSD machine or anywhere: no command runs for real.
 */
public class HostPhpTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> asked = new ArrayList<>();
    static final Map<String, String> settings = new HashMap<>(), placements = new HashMap<>();
    static final TreeSet<String> installed = new TreeSet<>(), locks = new TreeSet<>();
    static final Map<String, List<String>> dependents = new HashMap<>();
    /** What a package uses that is not PHP's; pkg puts "sqlite-icu" in the place of a locked sqlite3. */
    static final Map<String, List<String>> uses = new HashMap<>();
    static boolean sqliteOlder = false;
    static boolean hostFpm = false, jailRunning = true, installFails = false;
    static final List<Boolean> unlockedWithList = new ArrayList<>();
    /** pkg delete removes this many packages, then fails (-1: never fails). */
    static int deleteFailsAfter = -1;
    static Path root;

    /** A file's text, or "" when it is not there: a check that fails, not a test that stops. */
    static String read(Path p) {
        try {
            return Files.readString(p);
        } catch (Exception e) {
            return "";
        }
    }

    static Shell.Result ok(String out) { return new Shell.Result(0, out, false, List.of()); }
    static Shell.Result no(String out) { return new Shell.Result(1, out, false, List.of()); }

    static Shell.Result answer(Duration t, Map<String, String> env, String... cmd) {
        String c = String.join(" ", cmd);
        asked.add(c);
        if (c.equals("/usr/sbin/pkg query %n")) return ok(String.join("\n", installed) + "\n");
        if (c.equals("/usr/sbin/pkg query -g %n php[0-9][0-9]*")) {
            StringBuilder sb = new StringBuilder();
            for (String n : installed) if (n.matches("php[0-9][0-9].*")) sb.append(n).append('\n');
            return ok(sb.toString());
        }
        if (c.startsWith("/usr/sbin/pkg query %rn ")) {
            // As pkg: the packages that depend on any of those named, one a line.
            StringBuilder sb = new StringBuilder();
            for (int i = 3; i < cmd.length; i++) for (String d : dependents.getOrDefault(cmd[i], List.of())) sb.append(d).append('\n');
            return ok(sb.toString());
        }
        if (c.equals("/usr/sbin/pkg query -e %k == 1 %n")) return ok(String.join("\n", locks) + "\n");
        if (c.startsWith("/usr/sbin/pkg unlock -y ")) {
            // Whether the list to lock them again was on disk when this one was unlocked.
            unlockedWithList.add(PackageQueue.statePresent());
            locks.remove(cmd[3]);
            return ok("");
        }
        if (c.startsWith("/usr/sbin/pkg lock -y ")) { if (installed.contains(cmd[3])) locks.add(cmd[3]); return ok(""); }
        if (c.startsWith("/usr/sbin/pkg delete -y ")) {
            int n = 0;
            for (int i = 3; i < cmd.length; i++) {
                // As pkg: a locked package is not removed, and the whole command fails.
                if (locks.contains(cmd[i])) return no(cmd[i] + " is locked");
                if (deleteFailsAfter >= 0 && n++ >= deleteFailsAfter) return no("pkg: failed on purpose halfway");
                installed.remove(cmd[i]);
            }
            return ok("Deinstalling...");
        }
        if (c.startsWith("/usr/sbin/pkg install -y ") && installFails) return no("pkg: no network");
        if (c.startsWith("/usr/sbin/pkg install -y ")) {
            for (int i = 3; i < cmd.length; i++) {
                installed.add(cmd[i]);
                if (uses.getOrDefault(cmd[i], List.of()).contains("sqlite3") && locks.contains("sqlite3")) installed.add("sqlite-icu");
            }
            return ok("Installing...");
        }
        if (c.equals("/usr/sbin/service php_fpm status")) return hostFpm ? ok("running") : no("not running");
        if (c.startsWith("/usr/sbin/sysrc ")) return ok("");
        if (c.startsWith("/usr/sbin/jls -j ")) return jailRunning ? ok("7") : no("jail not found");
        return no("not expected: " + c);
    }

    /** The scripts of PackagePlan.run (what PackageOrder asks, and its unlock and lock), on the same packages. */
    static Shell.Result script(Duration t, String script, String... values) {
        if (script.startsWith("pkg query '%n\t%v\t%k'")) {
            StringBuilder sb = new StringBuilder();
            for (String n : installed) sb.append(n).append("\t1.0\t").append(locks.contains(n) ? 1 : 0).append('\n');
            return ok(sb.toString());
        }
        if (script.startsWith("pkg version -U -vRL=")) return ok(sqliteOlder ? "sqlite3-1.0   <   needs updating (remote has 1.1)\n" : "");
        if (script.startsWith("pkg rquery -U '%n %dn'")) {
            StringBuilder sb = new StringBuilder();
            for (String v : values) for (String u : uses.getOrDefault(v, List.of())) sb.append(v).append(' ').append(u).append('\n');
            return ok(sb.toString());
        }
        if (script.startsWith("pkg info -e ")) return installed.contains(values[0]) ? ok("") : no("");
        if (script.startsWith("pkg unlock -y ") || script.startsWith("pkg lock -y ")) return answer(t, Map.of(), "/usr/sbin/pkg", script.split(" ")[1], "-y", values[0]);
        asked.add(script);
        return no("not expected: " + script);
    }

    static final List<String> PHP = List.of("php84", "php84-mbstring", "php84-mysqli", "php84-opcache");

    static void reset() throws Exception {
        if (root != null) try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        root = Files.createTempDirectory("hostphp");
        Files.createDirectories(root.resolve("vhosts"));
        Files.createDirectories(root.resolve("conf"));
        VirtualHost.vhosts = root.resolve("vhosts");
        PhpJails.confDir = root.resolve("conf").toString();
        PhpJails.workDir = root.resolve("work").toString();
        PackageQueue.list = root.resolve("locks-list");
        PackageQueue.turnLock = root.resolve("package-turn.lock");
        PackageQueue.snapshot = () -> new org.json.JSONObject();
        Files.writeString(root.resolve("conf/daemoxcp_php84.conf"), "x {}\n");
        Path etc = Files.createDirectories(root.resolve("etc"));
        HostPhp.etc = etc.toString();
        Files.writeString(etc.resolve("php.ini"), "memory_limit = 512M\n");
        Files.writeString(etc.resolve("php-fpm.conf"), "[global]\n");
        Files.createDirectories(etc.resolve("php-fpm.d"));
        Files.writeString(etc.resolve("php-fpm.d/www.conf"), "[www]\n");
        Files.createDirectories(etc.resolve("php"));
        Files.writeString(etc.resolve("php/ext-20-mbstring.ini"), "extension=mbstring.so\n");
        Files.writeString(root.resolve("secret"), "root's\n");
        Files.setPosixFilePermissions(root.resolve("secret"), PosixFilePermissions.fromString("rw-------"));
        Files.createSymbolicLink(etc.resolve("php/evil.ini"), root.resolve("secret"));
        Files.writeString(etc.resolve("nginx.conf"), "nginx's\n");
        asked.clear(); settings.clear(); placements.clear(); installed.clear(); locks.clear(); dependents.clear(); unlockedWithList.clear();
        installed.addAll(PHP);
        installed.addAll(List.of("nginx", "curl"));
        locks.addAll(List.of("php84", "php84-mysqli", "nginx"));
        for (String p : PHP) if (!p.equals("php84")) dependents.computeIfAbsent("php84", k -> new ArrayList<>()).add(p);
        hostFpm = false; jailRunning = true; deleteFailsAfter = -1; installFails = false; sqliteOlder = false;
        uses.clear();
        settings.put(SitesToJails.MOVED, "1");
        Files.writeString(root.resolve("vhosts/a.example.net.conf"), "server {}\n");
        placements.put("a.example.net", "8.4");
    }

    public static void main(String[] args) throws Exception {
        Path keepV = VirtualHost.vhosts, keepList = PackageQueue.list;
        String keepConf = PhpJails.confDir, keepWork = PhpJails.workDir, keepEtc = HostPhp.etc;
        PhpJails.Runner keepJ = PhpJails.runner, keepR = SitesToJails.runner;
        HostPhp.Runner keepH = HostPhp.runner;
        SitePhp.Settings keepSet = SitePhp.settings;
        var keepPlacement = SitesToJails.placement;
        var keepShell = PackagePlan.answers;
        List<String> log = new ArrayList<>();
        try {
            PhpJails.runner = HostPhpTest::answer;
            SitesToJails.runner = HostPhpTest::answer;
            HostPhp.runner = HostPhpTest::answer;
            PackagePlan.answers = HostPhpTest::script;
            SitePhp.settings = new SitePhp.Settings() {
                @Override public String get(String k) { return settings.getOrDefault(k, ""); }
                @Override public void set(String k, String v) { settings.put(k, v); }
            };
            SitesToJails.placement = placements::get;

            System.out.println("== 1. Refused before anything ==");
            for (String[] c : new String[][]{{"the sites not moved yet", "moved"}, {"a site still on the server's PHP", "onHost"},
                    {"the server's PHP-FPM running", "fpm"}, {"the default version's jail not running", "jail"}, {"another package depending on PHP", "dep"}}) {
                reset();
                switch (c[1]) {
                    case "moved" -> settings.put(SitesToJails.MOVED, "0");
                    case "onHost" -> placements.put("a.example.net", "");
                    case "fpm" -> hostFpm = true;
                    case "jail" -> jailRunning = false;
                    default -> dependents.get("php84").add("phpmyadmin5-php84");
                }
                String r = HostPhp.remove(log::add);
                check(c[0] + ": refused (" + r + "), nothing touched", r != null && installed.containsAll(PHP) && locks.contains("php84")
                        && asked.stream().noneMatch(a -> a.startsWith("/usr/sbin/pkg delete") || a.startsWith("/usr/sbin/pkg unlock"))
                        && !Files.exists(root.resolve("work/host-php")) && !settings.containsKey(HostPhp.PACKAGES));
                if (c[1].equals("dep")) check("  the package that needs it named: " + r, String.valueOf(r).contains("phpmyadmin5-php84"));
            }

            System.out.println("\n== 2. The state for the page ==");
            reset();
            Map<String, Object> st = HostPhp.state();
            check("removable, 4 packages: " + st, Boolean.TRUE.equals(st.get("removable")) && Integer.valueOf(4).equals(st.get("packages")) && !st.containsKey("removed"));
            hostFpm = true;
            st = HostPhp.state();
            check("its PHP-FPM running: not removable, and why: " + st, Boolean.FALSE.equals(st.get("removable")) && String.valueOf(st.get("notRemovable")).contains("PHP-FPM"));

            System.out.println("\n== 3. Removed ==");
            reset();
            String r = HostPhp.remove(log::add);
            check("done (" + r + "): no PHP package on the server, nginx and curl still there, nginx still locked",
                    r == null && installed.equals(new TreeSet<>(List.of("nginx", "curl"))) && locks.equals(new TreeSet<>(List.of("nginx"))));
            check("  \"Default\" written down first: 8.4 (it was the server's PHP until now)", "8.4".equals(settings.get(SitesToJails.DEFAULT))
                    && "8.4".equals(PhpJails.defaultVersion()));
            int unlock = asked.indexOf("/usr/sbin/pkg unlock -y php84"), del = -1;
            for (int i = 0; i < asked.size(); i++) if (asked.get(i).startsWith("/usr/sbin/pkg delete -y ")) del = i;
            check("  the locked ones unlocked, then pkg delete of the four: " + (del >= 0 ? asked.get(del) : "none"), unlock >= 0 && unlock < del
                    && asked.get(del).equals("/usr/sbin/pkg delete -y php84 php84-mbstring php84-mysqli php84-opcache"));
            check("  recorded for the way back: the packages, the two locked, the version", "php84,php84-mbstring,php84-mysqli,php84-opcache".equals(settings.get(HostPhp.PACKAGES))
                    && "php84,php84-mysqli".equals(settings.get(HostPhp.LOCKED)) && "8.4".equals(settings.get(HostPhp.VERSION)));
            Path kept = root.resolve("work/host-php");
            check("  the configuration kept in root's folder (rwx------): php.ini, PHP-FPM's, the pool, the scan folder; the link not followed",
                    read(kept.resolve("php.ini")).equals("memory_limit = 512M\n") && Files.isRegularFile(kept.resolve("php-fpm.d/www.conf"))
                            && Files.isRegularFile(kept.resolve("php/ext-20-mbstring.ini")) && !Files.exists(kept.resolve("php/evil.ini"), LinkOption.NOFOLLOW_LINKS)
                            && PosixFilePermissions.toString(Files.getPosixFilePermissions(kept)).equals("rwx------"));
            Path etc = Path.of(HostPhp.etc);
            check("  what pkg left removed from the server, nothing else: no php.ini, no pool; nginx.conf, the link and root's file there",
                    !Files.exists(etc.resolve("php.ini")) && !Files.exists(etc.resolve("php-fpm.d")) && Files.readString(etc.resolve("nginx.conf")).equals("nginx's\n")
                            && Files.isSymbolicLink(etc.resolve("php/evil.ini")) && Files.readString(root.resolve("secret")).equals("root's\n"));
            check("  the list to lock them again on disk before each unlock, cleared once they are gone: " + unlockedWithList,
                    unlockedWithList.size() == 2 && unlockedWithList.stream().allMatch(b -> b) && !PackageQueue.statePresent());
            st = HostPhp.state();
            check("  the state: no package, the way back to PHP 8.4 offered: " + st, Integer.valueOf(0).equals(st.get("packages")) && "8.4".equals(st.get("removed")));
            asked.clear();
            check("again: refused, nothing done", HostPhp.remove(log::add) != null && asked.stream().noneMatch(a -> a.startsWith("/usr/sbin/pkg delete")));

            System.out.println("\n== 4. The way back ==");
            Files.writeString(etc.resolve("php-fpm.conf"), "[global] as pkg installs it\n");
            r = HostPhp.reinstall(log::add);
            check("done (" + r + "): the four installed again, the two locked again", r == null && installed.containsAll(PHP)
                    && locks.containsAll(List.of("php84", "php84-mysqli", "nginx")) && !locks.contains("php84-mbstring"));
            check("  php.ini and the pool put back; PHP-FPM's as pkg installed it left as it is",
                    read(etc.resolve("php.ini")).equals("memory_limit = 512M\n") && read(etc.resolve("php-fpm.d/www.conf")).equals("[www]\n")
                            && read(etc.resolve("php-fpm.conf")).equals("[global] as pkg installs it\n"));
            check("  PHP-FPM left off (the sites stay in their jails), nothing recorded any more, root's copy gone",
                    asked.contains("/usr/sbin/sysrc php_fpm_enable=NO") && asked.stream().noneMatch(a -> a.contains("php_fpm start"))
                            && settings.get(HostPhp.PACKAGES).isEmpty() && !Files.exists(kept));
            check("again: refused (the server has its PHP)", HostPhp.reinstall(log::add) != null);

            System.out.println("\n== 5. pkg delete failing halfway ==");
            reset();
            deleteFailsAfter = 2;
            r = HostPhp.remove(log::add);
            check("said (" + r + "): the two it removed installed again, the locks put back: the server's PHP as it was",
                    r != null && r.contains("as it was") && installed.containsAll(PHP) && locks.containsAll(List.of("php84", "php84-mysqli"))
                            && !PackageQueue.statePresent() && Files.readString(Path.of(HostPhp.etc, "php.ini")).equals("memory_limit = 512M\n"));
            check("  nothing recorded for a way back that is not needed, root's copy gone", settings.getOrDefault(HostPhp.PACKAGES, "").isEmpty()
                    && !Files.exists(root.resolve("work/host-php")));
            reset();
            deleteFailsAfter = 2;
            installFails = true;
            r = HostPhp.remove(log::add);
            installFails = false;
            st = HostPhp.state();
            check("halfway and not installed again (no network): said (" + r + "), the way back offered for the missing two: " + st,
                    r != null && r.contains("NOT installed again") && "8.4".equals(st.get("removed")) && installed.containsAll(List.of("php84-mysqli", "php84-opcache")));
            asked.clear();
            r = HostPhp.reinstall(log::add);
            check("  the way back installs only those missing (" + r + "): the four there, the locks put back", r == null && installed.containsAll(PHP)
                    && asked.contains("/usr/sbin/pkg install -y php84 php84-mbstring") && locks.containsAll(List.of("php84", "php84-mysqli")));

            System.out.println("\n== 6. PHP uses a protected package that is not its own (sqlite3) ==");
            for (boolean halfway : new boolean[]{false, true}) {
                reset();
                installed.add("sqlite3");
                locks.add("sqlite3");
                uses.put("php84-mbstring", List.of("sqlite3"));
                if (halfway) deleteFailsAfter = 2;
                r = HostPhp.remove(log::add);
                if (!halfway) {
                    unlockedWithList.clear();
                    asked.clear();
                    sqliteOlder = true;
                    r = HostPhp.reinstall(log::add);
                    check("sqlite3 older than the catalogue: refused before anything (" + r + ")", r != null && r.contains("sqlite3")
                            && asked.stream().noneMatch(a -> a.contains(" install ") || a.contains(" unlock ")) && locks.contains("sqlite3"));
                    sqliteOlder = false;
                    r = HostPhp.reinstall(log::add);
                }
                check((halfway ? "a removal that stopped halfway" : "the way back") + " (" + r + "): PHP installed again, sqlite3 the only SQLite",
                        installed.containsAll(PHP) && installed.contains("sqlite3") && !installed.contains("sqlite-icu"));
                check("  sqlite3 unlocked with the list on disk " + unlockedWithList + ", locked again, no list left", asked.contains("/usr/sbin/pkg unlock -y sqlite3")
                        && unlockedWithList.stream().allMatch(b -> b) && locks.containsAll(List.of("sqlite3", "php84", "php84-mysqli")) && !PackageQueue.statePresent());
            }
        } finally {
            VirtualHost.vhosts = keepV; PackageQueue.list = keepList; PhpJails.confDir = keepConf; PhpJails.workDir = keepWork; HostPhp.etc = keepEtc;
            PackagePlan.answers = keepShell;
            PhpJails.runner = keepJ; SitesToJails.runner = keepR; HostPhp.runner = keepH; SitePhp.settings = keepSet; SitesToJails.placement = keepPlacement;
            if (root != null) try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
