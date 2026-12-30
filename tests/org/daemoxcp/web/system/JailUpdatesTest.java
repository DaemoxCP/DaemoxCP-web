package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * JailUpdates (PHP-JAILS.md stage 6, part a): a PHP jail's FreeBSD patches and packages, with a snapshot of its dataset
 * first as the way back. Against a fake system that keeps the jail's patch level, its packages to upgrade, its
 * snapshots (with the sites recorded), its PHP-FPM and a site's crontab: the pure parts (a patch level, pkg upgrade -n's
 * list); the state for the page; an update in its order (snapshot with the sites, freebsd-update -j, pkg -j upgrade,
 * php-fpm -t, a graceful reload not a restart, the sites' sockets, php as nobody), nothing to do without a snapshot, the
 * last three snapshots kept; refused for another release or a jail newer than the server; a failing step putting the
 * jail back to the snapshot with the site's crontab kept; the way back by hand refused when the jail's sites changed.
 *
 * Runs anywhere: the commands are fakes, the jail a temporary folder.
 */
public class JailUpdatesTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> asked = new ArrayList<>();
    /** The time limit each command was given, the last one for each. */
    static final Map<String, Duration> limits = new java.util.HashMap<>();
    static int jailPatch = 6, hostPatch = 7;
    static String jailRelease = "15.1-RELEASE";
    static List<String> outdated = new ArrayList<>(List.of("php85-ctype: 8.5.12 -> 8.5.13 [FreeBSD-ports]"));
    static final List<String[]> snaps = new ArrayList<>();
    static String failOn = null;
    static boolean fpmRunning = true;
    static Path jail;
    static int clock = 0;
    static String hostRelease = "15.1-RELEASE";
    static int installs = 0;
    static String upgradeInput = null;

    static Shell.Result ok(String out) { return new Shell.Result(0, out, false, List.of()); }
    static Shell.Result no(String out) { return new Shell.Result(1, out, false, List.of()); }

    static String fv(String rel, int p) { return rel + (p == 0 ? "" : "-p" + p); }

    static java.util.function.Consumer<String> onCommand = c -> { };

    static Shell.Result answer(Duration t, Map<String, String> env, String... cmd) {
        String c = String.join(" ", cmd);
        asked.add(c);
        onCommand.accept(c);
        limits.put(c, t);
        try {
            if (failOn != null && c.startsWith(failOn)) return no("failed on purpose");
            if (c.equals("/sbin/zfs list -H -o name /")) return ok("zroot/ROOT/default");
            if (c.startsWith("/usr/sbin/jls -j daemoxcp_php85")) return ok("7");
            if (c.equals("/usr/sbin/jexec daemoxcp_php85 /bin/freebsd-version -u")) return ok(fv(jailRelease, jailPatch));
            if (c.equals("/bin/freebsd-version -u")) return ok(fv(hostRelease, hostPatch));
            // A release upgrade (part b), with the panel's configuration.
            if (c.startsWith("/usr/sbin/freebsd-update -f ") && c.endsWith(" --not-running-from-cron upgrade")) return ok("Fetching ... done.");
            if (c.startsWith("/usr/sbin/freebsd-update -f ") && c.endsWith(" install")) {
                if (installs++ == 0) { jailRelease = hostRelease; jailPatch = hostPatch; return ok("Installing updates... done."); }
                return ok("No updates are available to install.");
            }
            if (c.equals("/usr/sbin/pkg -j daemoxcp_php85 upgrade -f -y")) return ok("reinstalled");
            if (c.equals("/usr/sbin/pkg -j daemoxcp_php85 update -q")) return ok("");
            // Only with -U: a simulation without it would start a catalog update of its own (pkg 2.9 takes minutes).
            if (c.equals("/usr/sbin/pkg -j daemoxcp_php85 upgrade -n -U")) {
                if (outdated.isEmpty()) return ok("Checking for upgrades (0 candidates): . done\nYour packages are up to date.\n");
                // pkg exits with 1 when there is something to upgrade (pkg-upgrade(8), measured on the VM).
                return no("Checking for upgrades (1 candidates): 100%\nThe following 1 package(s) will be affected (of 0 checked):\n\nInstalled packages to be UPGRADED:\n\t"
                        + String.join("\n\t", outdated) + "\n\nNumber of packages to be upgraded: " + outdated.size() + "\n");
            }
            if (c.equals("/usr/sbin/pkg -j daemoxcp_php85 upgrade -y")) { outdated.clear(); return ok("upgraded"); }
            // pkg audit exits with 1 when it finds vulnerable packages, as SystemStatus reads it.
            if (c.equals("/usr/sbin/pkg -j daemoxcp_php85 audit -F -q") || c.equals("/usr/sbin/pkg -j daemoxcp_php85 audit -q")) return no("php85-ctype-8.5.12\n");
            if (c.startsWith("/usr/sbin/freebsd-update -j daemoxcp_php85 --not-running-from-cron fetch")) return ok("fetched");
            if (c.equals("/usr/sbin/freebsd-update -j daemoxcp_php85 install")) { jailPatch = hostPatch; return ok("Installing updates... done."); }
            if (c.startsWith("/sbin/zfs snapshot -o daemoxcp:pools=")) {
                String pools = cmd[3].substring("daemoxcp:pools=".length());
                snaps.add(new String[]{cmd[4].substring(cmd[4].indexOf('@') + 1), String.valueOf(1000 + clock++), pools, String.valueOf(jailPatch),
                        String.join("|", outdated), Files.readString(jail.resolve("var/cron/tabs/a_example_net")), jailRelease});
                return ok("");
            }
            if (c.startsWith("/sbin/zfs list -H -p -t snapshot")) {
                StringBuilder sb = new StringBuilder();
                for (String[] s : snaps) sb.append("zroot/daemoxcp_php/php85@").append(s[0]).append('\t').append(s[1]).append('\t').append(s[2]).append('\n');
                return ok(sb.toString());
            }
            if (c.startsWith("/sbin/zfs destroy zroot/daemoxcp_php/php85@")) { String n = c.substring(c.indexOf('@') + 1); snaps.removeIf(s -> s[0].equals(n)); return ok(""); }
            if (c.startsWith("/sbin/zfs rollback -r zroot/daemoxcp_php/php85@")) {
                String n = c.substring(c.indexOf('@') + 1);
                int i = -1;
                for (int k = 0; k < snaps.size(); k++) if (snaps.get(k)[0].equals(n)) i = k;
                String[] s = snaps.get(i);
                jailPatch = Integer.parseInt(s[3]);
                jailRelease = s[6];
                outdated = new ArrayList<>(s[4].isEmpty() ? List.of() : List.of(s[4].split("\\|")));
                // The jail's files as they were, the site's crontab of then among them.
                Files.writeString(jail.resolve("var/cron/tabs/a_example_net"), s[5]);
                while (snaps.size() > i + 1) snaps.remove(snaps.size() - 1);
                return ok("");
            }
            if (c.startsWith("/usr/sbin/service jail ")) return ok("");
            if (c.equals("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm status")) return fpmRunning ? ok("running") : no("not running");
            if (c.equals("/usr/sbin/jexec daemoxcp_php85 /usr/local/sbin/php-fpm -t")) return ok("test is successful");
            if (c.equals("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm reload")) return ok("");
            if (c.startsWith("/usr/sbin/jexec -U nobody daemoxcp_php85 /usr/bin/env -i")) return ok("PHP 8.5.13 (cli) (built: Nov 20 2026)\n");
            if (c.startsWith("/usr/sbin/jexec daemoxcp_php85 /usr/bin/crontab -u a_example_net -")) { asked.add("crontab installed"); return ok(""); }
            return no("not expected: " + c);
        } catch (Exception e) {
            return no(e.toString());
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. Pure ==");
        check("a patch level: p7, 0 for a release with none, null for something else", JailUpdates.patch("15.1-RELEASE-p7") == 7
                && JailUpdates.patch("15.1-RELEASE") == 0 && JailUpdates.patch("15.1-STABLE") == null && JailUpdates.patch(null) == null);
        check("pkg upgrade -n's packages, upgraded and reinstalled, nothing else", JailUpdates.toUpgrade("Updating x\nInstalled packages to be UPGRADED:\n"
                + "\tphp85-ctype: 8.5.12 -> 8.5.13 [FreeBSD-ports]\n\tphp85: 8.5.12 -> 8.5.13 [FreeBSD-ports]\n\nInstalled packages to be REINSTALLED:\n"
                + "\tcurl-8.11.0 [FreeBSD-ports] (options changed)\n\nNumber of packages to be upgraded: 2\n").equals(List.of(
                "php85-ctype: 8.5.12 -> 8.5.13 [FreeBSD-ports]", "php85: 8.5.12 -> 8.5.13 [FreeBSD-ports]"))
                && JailUpdates.toUpgrade("Your packages are up to date.\n").isEmpty());

        // What is not read is never "nothing" (DaemoxCP Mail's pull request 354): pkg exits 1 with packages to upgrade, and 1
        // when it fails too.
        String listed = "Installed packages to be UPGRADED:\n\tphp85: 8.5.12 -> 8.5.13 [FreeBSD-ports]\n";
        check("pkg upgrade -n: 0 and nothing listed is up to date; 1 (or 0) with packages is them",
                JailUpdates.pendingUpgrades(ok("Your packages are up to date.\n")).isEmpty() && JailUpdates.pendingUpgrades(no(listed)).size() == 1
                        && JailUpdates.pendingUpgrades(ok(listed)).size() == 1);
        check("  1 with nothing listed, another code, or out of time: not read (null), never up to date",
                JailUpdates.pendingUpgrades(no("pkg: Repository FreeBSD cannot be opened. 'pkg update' required\n")) == null
                        && JailUpdates.pendingUpgrades(no("pkg: jail \"daemoxcp_php85\" not found\n")) == null
                        && JailUpdates.pendingUpgrades(new Shell.Result(3, listed, false, List.of())) == null
                        && JailUpdates.pendingUpgrades(new Shell.Result(-1, "", true, List.of())) == null && JailUpdates.pendingUpgrades(null) == null);
        check("freebsd-version's answer, or \"\" (an error is not a FreeBSD)", JailUpdates.freebsdVersion(ok("15.1-RELEASE-p7\n")).equals("15.1-RELEASE-p7")
                && JailUpdates.freebsdVersion(ok("16.0-CURRENT")).equals("16.0-CURRENT") && JailUpdates.freebsdVersion(no("jexec: jail \"x\" not found")).isEmpty()
                && JailUpdates.freebsdVersion(ok("jexec: jail not found")).isEmpty() && JailUpdates.freebsdVersion(null).isEmpty());
        // Measured on the test VM, pkg 2.9.2, 18/12/2026: up to date, "pkg upgrade -n -U" exits 0; a jail that is not
        // there, 1 with "pkg: jail ... not found"; "pkg audit -q" exits 1 both with a vulnerable package
        // ("zstd-1.5.7_3") and with that error.
        check("pkg audit -q: 0 is nothing vulnerable, 1 with names is them",
                JailUpdates.vulnerable(ok("")).isEmpty() && JailUpdates.vulnerable(no("php85-8.5.12\ncurl-8.11.0\n")).equals(List.of("php85-8.5.12", "curl-8.11.0"))
                        && JailUpdates.vulnerable(no("zstd-1.5.7_3\n")).equals(List.of("zstd-1.5.7_3")));
        check("  1 with no name (the list not fetched), another code, out of time: not read (null)",
                JailUpdates.vulnerable(no("pkg: cannot fetch the vulnerability database\n")) == null
                        && JailUpdates.vulnerable(no("pkg: jail \"daemoxcp_php85\" not found\n")) == null
                        && JailUpdates.vulnerable(new Shell.Result(70, "php85-8.5.12\n", false, List.of())) == null
                        && JailUpdates.vulnerable(new Shell.Result(-1, "", true, List.of())) == null);

        check("a release's numbers", java.util.Arrays.equals(JailUpdates.releaseNumber("15.1-RELEASE"), new int[]{15, 1}) && JailUpdates.releaseNumber("15.1") == null);
        String conf = JailUpdates.upgradeConf("KeyPrint " + "ab".repeat(32) + "\nServerName update.FreeBSD.org\nComponents src world kernel\nMergeChanges /etc/ /boot/device.hints\nKeyPrint evil; rm\n");
        check("the panel's freebsd-update configuration for a jail: the server's key and server, the world only, nothing merged",
                conf.contains("KeyPrint " + "ab".repeat(32) + "\n") && conf.contains("ServerName update.FreeBSD.org\n") && conf.contains("Components world\n")
                        && !conf.contains("MergeChanges") && !conf.contains("kernel") && !conf.contains("evil") && conf.contains("UpdateIfUnmodified /etc/"));

        Path root = Files.createTempDirectory("jailupdates");
        PackageQueue.turnLock = root.resolve("package-turn.lock");
        String keepConf = PhpJails.confDir, keepRoot = PhpJails.jailsRoot, keepWork = PhpJails.workDir;
        Path keepServerConf = JailUpdates.serverConf;
        var keepUpgrade = JailUpdates.upgradeRunner;
        PhpJails.Runner keepJ = PhpJails.runner;
        JailUpdates.Runner keepU = JailUpdates.runner;
        PhpTarget.Runner keepT = PhpTarget.runner;
        JailCron.Runner keepC = JailCron.runner;
        var keepReady = SitePhp.socketReady;
        var keepNow = JailUpdates.now;
        List<String> log = new ArrayList<>();
        try {
            PhpJails.confDir = Files.createDirectories(root.resolve("conf")).toString();
            PhpJails.jailsRoot = Files.createDirectories(root.resolve("jails")).toString();
            PhpJails.workDir = root.resolve("work").toString();
            JailUpdates.serverConf = Files.writeString(root.resolve("freebsd-update.conf"), "KeyPrint " + "cd".repeat(32) + "\nServerName update.FreeBSD.org\nMergeChanges /etc/\n");
            JailUpdates.upgradeRunner = (t, env, input, cmd) -> { upgradeInput = input; return answer(t, env, cmd); };
            Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php85.conf"), "x {}\n");
            jail = root.resolve("jails/php85");
            for (String d : List.of("usr/local/etc/php-fpm.d", "var/cron/tabs", "etc")) Files.createDirectories(jail.resolve(d));
            Files.writeString(jail.resolve("usr/local/etc/php-fpm.d/a_example_net.conf"), "[a_example_net]\n");
            Files.writeString(jail.resolve("var/cron/tabs/a_example_net"), "0 3 * * * php old.php\n");
            PhpJails.runner = (t, env, cmd) -> answer(t, env, cmd);
            JailUpdates.runner = JailUpdatesTest::answer;
            JailUpdates.inProgress = root.resolve("jail-update.json");
            CatalogRefresh.update = (j, limit) -> answer(Duration.ofSeconds(limit), null, CatalogRefresh.command(j)).success();
            PhpTarget.runner = (t, cmd) -> answer(t, null, cmd);
            JailCron.runner = (t, input, cmd) -> answer(t, null, cmd);
            SitePhp.socketReady = p -> true;
            JailUpdates.now = () -> ZonedDateTime.of(2026, 12, 1, 3, 0, clock, 0, ZoneOffset.UTC);

            System.out.println("\n== 2. The state for the page ==");
            asked.clear();
            Map<String, Object> st = JailUpdates.status("8.5");
            check("behind the server (p6, the server p7), a package to upgrade, one vulnerable: " + st, Boolean.TRUE.equals(st.get("behind"))
                    && Boolean.FALSE.equals(st.get("newerRelease")) && ((List<?>) st.get("packages")).size() == 1 && ((List<?>) st.get("vulnerable")).size() == 1);
            String jailUpdate = "/usr/sbin/pkg -j daemoxcp_php85 update -q";
            check("  its catalog refreshed by CatalogRefresh: pkg itself, half an hour, said to the page (" + st.get("catalog") + ", "
                    + limits.get(jailUpdate) + ")", "refreshed".equals(st.get("catalog")) && asked.contains(jailUpdate)
                    && Duration.ofSeconds(CatalogRefresh.LIMIT_SECONDS).equals(limits.get(jailUpdate)));
            check("  its simulation on that catalog (-U), never one that refreshes it again", asked.stream()
                    .filter(a -> a.contains(" upgrade -n")).allMatch(a -> a.endsWith(" upgrade -n -U")));
            // The report's preview: nothing downloaded, but for the list a jail just made does not have yet.
            asked.clear();
            Map<String, Object> first = JailUpdates.status("8.5", false);
            check("without the network, a jail just made: its first list of vulnerabilities is downloaded, no catalog", first.containsKey("vulnerable")
                    && asked.contains("/usr/sbin/pkg -j daemoxcp_php85 audit -F -q") && !asked.contains(jailUpdate));
            Files.createDirectories(jail.resolve("var/db/pkg"));
            Files.writeString(jail.resolve("var/db/pkg/vuln.xml"), "<vuxml/>");
            asked.clear();
            first = JailUpdates.status("8.5", false);
            check("  with one there: nothing downloaded", first.containsKey("vulnerable") && asked.stream().noneMatch(a -> a.contains(" -F")) && !asked.contains(jailUpdate));
            Files.delete(jail.resolve("var/db/pkg/vuln.xml"));
            failOn = "/usr/sbin/pkg -j daemoxcp_php85 upgrade -n";
            Map<String, Object> unread = JailUpdates.status("8.5");
            failOn = "/usr/sbin/pkg -j daemoxcp_php85 audit";
            Map<String, Object> unreadAudit = JailUpdates.status("8.5");
            failOn = "/sbin/zfs list -H -p -t snapshot";
            Map<String, Object> unreadSnaps = JailUpdates.status("8.5");
            failOn = "/usr/sbin/jexec daemoxcp_php85 /bin/freebsd-version";
            Map<String, Object> unreadFreebsd = JailUpdates.status("8.5");
            failOn = null;
            check("pkg upgrade -n failing: no packages for the page (it says not read), never an empty list: " + unread,
                    !unread.containsKey("packages") && unread.containsKey("vulnerable"));
            check("  pkg audit failing: no vulnerable list, never an empty one", !unreadAudit.containsKey("vulnerable") && unreadAudit.containsKey("packages"));
            check("  zfs not answering: no snapshots (the way back not known), never none", !unreadSnaps.containsKey("snapshots"));
            check("  the jail's FreeBSD not read: none for the page, never \"\", and not as the server",
                    !unreadFreebsd.containsKey("freebsd") && Boolean.FALSE.equals(unreadFreebsd.get("sameRelease")) && Boolean.FALSE.equals(unreadFreebsd.get("behind")));

            System.out.println("\n== 3. An update ==");
            asked.clear();
            limits.clear();
            String r = JailUpdates.update("8.5", log::add);
            check("done (" + r + "): FreeBSD at the server's level, its packages up to date", r == null && jailPatch == 7 && outdated.isEmpty());
            check("  its catalog refreshed with the half hour pkg 2.9 needs (" + limits.get(jailUpdate) + "), every simulation with -U",
                    Duration.ofSeconds(CatalogRefresh.LIMIT_SECONDS).equals(limits.get(jailUpdate))
                    && asked.stream().filter(a -> a.contains(" upgrade -n")).allMatch(a -> a.endsWith(" upgrade -n -U")));
            int snap = index("/sbin/zfs snapshot"), fetch = index("/usr/sbin/freebsd-update -j daemoxcp_php85 --not-running-from-cron fetch"),
                    upg = index("/usr/sbin/pkg -j daemoxcp_php85 upgrade -y"), test = index("/usr/sbin/jexec daemoxcp_php85 /usr/local/sbin/php-fpm -t"),
                    reload = index("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm reload");
            check("  in its order: snapshot, freebsd-update -j, pkg -j upgrade, php-fpm -t, a reload: " + List.of(snap, fetch, upg, test, reload),
                    snap >= 0 && snap < fetch && fetch < upg && upg < test && test < reload);
            check("  the snapshot records the sites it serves, and is named by the time in UTC: " + snaps.get(0)[0] + " " + snaps.get(0)[2],
                    snaps.get(0)[0].matches("before-update-20261201T0300[0-9]{2}Z") && snaps.get(0)[2].equals("a_example_net"));
            check("  a graceful reload, never a restart; php asked as the jail's nobody", asked.stream().noneMatch(a -> a.endsWith("php_fpm restart"))
                    && asked.stream().anyMatch(a -> a.startsWith("/usr/sbin/jexec -U nobody daemoxcp_php85")));
            asked.clear();
            check("again: nothing to do, no snapshot taken", JailUpdates.update("8.5", log::add) == null && asked.stream().noneMatch(a -> a.startsWith("/sbin/zfs snapshot")));
            for (int k = 0; k < 4; k++) {
                outdated.add("php85-ctype: 8.5.13 -> 8.5.1" + (4 + k) + " [FreeBSD-ports]");
                JailUpdates.update("8.5", log::add);
            }
            check("the last three snapshots kept: " + snaps.size(), snaps.size() == 3);

            System.out.println("\n== 4. Refused, put back ==");
            jailRelease = "15.0-RELEASE";
            outdated.add("x: 1 -> 2 [FreeBSD-ports]");
            int before = snaps.size();
            r = JailUpdates.update("8.5", log::add);
            check("another release than the server's: refused before anything (" + r + ")", r != null && snaps.size() == before && !outdated.isEmpty());
            jailRelease = "15.1-RELEASE";
            jailPatch = 9;
            r = JailUpdates.update("8.5", log::add);
            check("a jail newer than the server: refused (" + r + ")", r != null && snaps.size() == before);
            jailPatch = 7;
            outdated.clear();
            failOn = "/usr/sbin/pkg -j daemoxcp_php85 upgrade -n";
            asked.clear();
            r = JailUpdates.update("8.5", log::add);
            failOn = null;
            check("pkg not saying what it would upgrade: refused (" + r + "), never \"nothing to do\" (done), no snapshot taken",
                    JailUpdates.NOT_READ.equals(r) && snaps.size() == before && asked.stream().noneMatch(a -> a.startsWith("/sbin/zfs snapshot")));
            outdated.add("x: 1 -> 2 [FreeBSD-ports]");
            hostPatch = 8;
            failOn = "/usr/sbin/pkg -j daemoxcp_php85 upgrade -y";
            asked.clear();
            r = JailUpdates.update("8.5", log::add);
            failOn = null;
            check("pkg failing after FreeBSD's patch: said (" + r + "), the jail back to its snapshot (FreeBSD p7 again, the package still to upgrade)",
                    r != null && r.contains("put back") && jailPatch == 7 && !outdated.isEmpty() && index("/usr/sbin/service jail onestop daemoxcp_php85") >= 0
                            && index("/sbin/zfs rollback -r") > index("/usr/sbin/service jail onestop daemoxcp_php85")
                            && index("/usr/sbin/service jail onestart daemoxcp_php85") > index("/sbin/zfs rollback -r"));
            hostPatch = 7;
            jailPatch = 7;
            outdated.clear();
            outdated.add("php85: 8.5.13 -> 8.5.14 [FreeBSD-ports]");
            failOn = "/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm reload";
            r = JailUpdates.update("8.5", log::add);
            failOn = null;
            check("PHP-FPM not reloaded after the packages: put back too (" + r + ")", r != null && r.contains("put back") && !outdated.isEmpty());

            System.out.println("\n== 4b. Interrupted in the middle ==");
            check("no jail is caught in the middle after an update, well or badly ended", !Files.exists(JailUpdates.inProgress) && JailUpdates.putBackInterrupted() == null);
            outdated.clear();
            outdated.add("php85: 8.5.13 -> 8.5.14 [FreeBSD-ports]");
            boolean[] marked = {false};
            onCommand = c -> { if (c.startsWith("/usr/sbin/pkg -j daemoxcp_php85 upgrade -y")) marked[0] = Files.exists(JailUpdates.inProgress); };
            JailUpdates.update("8.5", log::add);
            onCommand = c -> { };
            check("while it is updated, the jail and its snapshot are on disk", marked[0]);
            String taken = snaps.get(snaps.size() - 1)[0];
            StateFiles.write(JailUpdates.inProgress, new JSONObject().put("version", "8.5").put("snapshot", taken), "rw-------");
            asked.clear();
            JSONObject back = JailUpdates.putBackInterrupted();
            check("the panel died meanwhile: the jail back to that snapshot (" + back + ")", back != null && back.optBoolean("ok") && back.optString("version").equals("8.5")
                    && index("/sbin/zfs rollback -r") >= 0 && !outdated.isEmpty());
            check("  once only", JailUpdates.putBackInterrupted() == null && !Files.exists(JailUpdates.inProgress));
            StateFiles.write(JailUpdates.inProgress, new JSONObject().put("version", "8.5").put("snapshot", "before-update-20200101-000000"), "rw-------");
            back = JailUpdates.putBackInterrupted();
            check("its snapshot gone: said, and not tried again", back != null && !back.optBoolean("ok") && back.optString("why").contains("no snapshot")
                    && !Files.exists(JailUpdates.inProgress));
            // The server stops again while the jail is put back: the file must still be there, or the next job updates half a jail.
            boolean[] still = {false};
            StateFiles.write(JailUpdates.inProgress, new JSONObject().put("version", "8.5").put("snapshot", taken), "rw-------");
            onCommand = c -> { if (c.startsWith("/sbin/zfs rollback")) still[0] = Files.exists(JailUpdates.inProgress); };
            JailUpdates.putBackInterrupted();
            onCommand = c -> { };
            check("while it is put back its file stays: stopped there too, it is put back again", still[0] && !Files.exists(JailUpdates.inProgress));
            StateFiles.write(JailUpdates.inProgress, new JSONObject().put("version", "8.5").put("snapshot", taken).put("times", JailUpdates.PUT_BACK_TIMES), "rw-------");
            asked.clear();
            back = JailUpdates.putBackInterrupted();
            check("  not for ever: after three times it is said, and a person looks", back != null && !back.optBoolean("ok") && index("/sbin/zfs rollback") < 0
                    && !Files.exists(JailUpdates.inProgress));
            // An update that ends with an exception: put back at once, not by another job's recovery, another day.
            outdated.clear();
            outdated.add("php85: 8.5.13 -> 8.5.14 [FreeBSD-ports]");
            onCommand = c -> { if (c.startsWith("/usr/sbin/pkg -j daemoxcp_php85 upgrade -y")) throw new IllegalStateException("broken"); };
            asked.clear();
            boolean thrown = false;
            try { JailUpdates.update("8.5", log::add); } catch (IllegalStateException e) { thrown = true; }
            onCommand = c -> { };
            check("an update that breaks: the jail back to its snapshot at once, nothing left on disk", thrown && index("/sbin/zfs rollback -r") >= 0
                    && !Files.exists(JailUpdates.inProgress));

            System.out.println("\n== 5. The way back by hand ==");
            outdated.clear();
            outdated.add("php85: 8.5.13 -> 8.5.14 [FreeBSD-ports]");
            JailUpdates.update("8.5", log::add);
            String last = snaps.get(snaps.size() - 1)[0];
            Files.writeString(jail.resolve("var/cron/tabs/a_example_net"), "0 4 * * * php new.php\n");
            asked.clear();
            r = JailUpdates.rollback("8.5", last, log::add);
            check("back to the last snapshot (" + r + "): its package as it was, the site's crontab written since kept",
                    r == null && !outdated.isEmpty() && asked.contains("crontab installed"));
            check("a name not of the panel's refused", JailUpdates.rollback("8.5", "before-update-x; rm -rf /", log::add) != null
                    && JailUpdates.rollback("8.5", "pre-zap", log::add) != null);
            Files.writeString(jail.resolve("usr/local/etc/php-fpm.d/b_example_net.conf"), "[b_example_net]\n");
            asked.clear();
            r = JailUpdates.rollback("8.5", snaps.get(0)[0], log::add);
            check("a site moved into the jail since the snapshot: refused, nothing done (" + r + ")", r != null && r.contains("changed")
                    && asked.stream().noneMatch(a -> a.startsWith("/sbin/zfs rollback") || a.startsWith("/usr/sbin/service jail")));

            System.out.println("\n== 7. A release upgrade (part b) ==");
            Files.delete(jail.resolve("usr/local/etc/php-fpm.d/b_example_net.conf"));
            jailRelease = "15.0-RELEASE"; jailPatch = 4; hostRelease = "15.1-RELEASE"; hostPatch = 7; installs = 0; outdated.clear();
            st = JailUpdates.status("8.5");
            check("the server on a newer release: offered, the update not: " + st.get("newerRelease") + " " + st.get("sameRelease"),
                    Boolean.TRUE.equals(st.get("newerRelease")) && Boolean.FALSE.equals(st.get("sameRelease")));
            asked.clear();
            r = JailUpdates.releaseUpgrade("8.5", log::add);
            check("done (" + r + "): the jail at the server's 15.1-RELEASE-p7", r == null && jailRelease.equals("15.1-RELEASE") && jailPatch == 7);
            check("  its catalog refreshed after the upgrade with the half hour pkg 2.9 needs (" + limits.get(jailUpdate) + ")",
                    asked.contains(jailUpdate) && Duration.ofSeconds(CatalogRefresh.LIMIT_SECONDS).equals(limits.get(jailUpdate)));
            int s1 = index("/sbin/zfs snapshot"), up = index("/usr/sbin/freebsd-update -f "), in1 = index("/usr/sbin/freebsd-update -f " + root.resolve("work/freebsd-update-jails.conf") + " -j daemoxcp_php85 install"),
                    rl = index("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm reload");
            check("  in its order: snapshot, upgrade -r 15.1-RELEASE with the panel's configuration, install until nothing is left, the reload",
                    s1 >= 0 && s1 < up && up < in1 && in1 < rl && asked.get(up).contains(" -r 15.1-RELEASE ") && installs == 2
                            && asked.stream().noneMatch(a -> a.equals("/usr/sbin/pkg -j daemoxcp_php85 upgrade -f -y")));
            check("  its questions answered on its input, the configuration written root's alone with nothing merged",
                    upgradeInput != null && upgradeInput.startsWith("y\n") && !Files.readString(root.resolve("work/freebsd-update-jails.conf")).contains("MergeChanges")
                            && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("work/freebsd-update-jails.conf"))).equals("rw-------"));
            jailRelease = "14.3-RELEASE"; jailPatch = 2; installs = 0;
            asked.clear();
            r = JailUpdates.releaseUpgrade("8.5", log::add);
            check("across a major version (14.3 -> 15.1): the packages reinstalled for the new ABI after the first install (" + r + ")", r == null
                    && index("/usr/sbin/pkg -j daemoxcp_php85 upgrade -f -y") > index("/usr/sbin/freebsd-update -f ") && jailRelease.equals("15.1-RELEASE"));
            asked.clear();
            check("the jail on the server's release: refused, nothing done", JailUpdates.releaseUpgrade("8.5", log::add) != null
                    && asked.stream().noneMatch(a -> a.startsWith("/sbin/zfs snapshot")));
            jailRelease = "15.2-RELEASE";
            st = JailUpdates.status("8.5");
            check("a jail on a newer release than the server: neither the upgrade nor the update offered",
                    Boolean.FALSE.equals(st.get("newerRelease")) && Boolean.FALSE.equals(st.get("sameRelease")));
            for (String newer : List.of("15.2-RELEASE", "16.0-RELEASE")) {
                jailRelease = newer;
                asked.clear();
                check("a jail on " + newer + " (the server 15.1): never taken back, nothing done", JailUpdates.releaseUpgrade("8.5", log::add) != null
                        && asked.stream().noneMatch(a -> a.startsWith("/sbin/zfs snapshot") || a.startsWith("/usr/sbin/freebsd-update")));
            }
            jailRelease = "15.0-RELEASE"; jailPatch = 4; installs = 0;
            failOn = "/usr/sbin/freebsd-update -f ";
            r = JailUpdates.releaseUpgrade("8.5", log::add);
            failOn = null;
            check("freebsd-update failing: the jail back to its snapshot (" + r + ")", r != null && r.contains("put back") && jailRelease.equals("15.0-RELEASE")
                    && index("/usr/sbin/service jail onestop daemoxcp_php85") >= 0 && index("/sbin/zfs rollback -r") > index("/usr/sbin/service jail onestop daemoxcp_php85")
                    && index("/usr/sbin/service jail onestart daemoxcp_php85") > index("/sbin/zfs rollback -r"));
            jailRelease = "15.0-RELEASE"; jailPatch = 4; installs = 0;
            asked.clear();
            failOn = "/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm reload";
            r = JailUpdates.releaseUpgrade("8.5", log::add);
            failOn = null;
            check("PHP-FPM not reloaded once the jail is on 15.1: the jail back to 15.0-RELEASE-p4 (" + r + "): " + jailRelease + "-p" + jailPatch,
                    r != null && r.contains("put back") && jailRelease.equals("15.0-RELEASE") && jailPatch == 4 && index("/sbin/zfs rollback -r") > index("/usr/sbin/freebsd-update -f "));
        } finally {
            PhpJails.workDir = keepWork; JailUpdates.serverConf = keepServerConf; JailUpdates.upgradeRunner = keepUpgrade;
            PhpJails.confDir = keepConf; PhpJails.jailsRoot = keepRoot; PhpJails.runner = keepJ; JailUpdates.runner = keepU;
            PhpTarget.runner = keepT; JailCron.runner = keepC; SitePhp.socketReady = keepReady; JailUpdates.now = keepNow;
            try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }

        System.out.println("\n== 6. In the sources ==");
        String api = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/SystemJails.java"));
        // A jail's update is a step of "Update everything" since UPDATES-LIKE-MAIL.md stage 5c (21/12/2026): confirmed
        // and audited there, on the package turn (PackageJobs); the way back stays a job of its own here.
        String everything = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/UpdateEverything.java"));
        check("the way back is a job with the package turn, confirmed, in the audit log; the update a step of Update everything,"
                + " confirmed UPDATE and audited there",
                api.contains("PackageQueue.take(id, label)") && api.contains("PackageQueue.start(id, id,")
                        && api.contains("\"ROLLBACK\".equals") && api.contains("AuthStore.audit(who, audit,") && !api.contains("actionJailUpdate")
                        && everything.contains("case \"jail\" -> JailSteps.step(") && everything.contains("\"UPDATE\".equals")
                        && everything.contains("\"UPDATE_EVERYTHING_STARTED\""));
        String gate = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/RootGate.java"));
        check("the root part takes a snapshot's name only with its shape", gate.contains("Map.entry(\"snapshot\", shape(\"before-update-[0-9]{8}T[0-9]{6}Z\"))"));
        String routes = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/Routes.java"));
        check("only the state is a read; updating, going back and the release upgrade need system.manage", routes.contains("\"jails_updates_status\",")
                && !routes.contains("\"jail_update\"") && !routes.contains("\"jail_rollback\"") && !routes.contains("\"jail_release_upgrade\""));
        check("the release upgrade a job with the package turn, confirmed RELEASE, audited", api.contains("\"RELEASE\".equals")
                && api.contains("JailUpdates.releaseUpgrade(v, log)") && api.contains("\"PHP_JAIL_RELEASE_UPGRADED\""));

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    static int index(String prefix) {
        for (int i = 0; i < asked.size(); i++) if (asked.get(i).startsWith(prefix)) return i;
        return -1;
    }
}
