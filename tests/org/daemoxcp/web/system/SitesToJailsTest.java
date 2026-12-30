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
 * SitesToJails (PHP-JAILS.md stage 3, the owner's guided step): every site of before to the default version's jail,
 * and back. The jail made first when it is missing; new sites sent to the jail from before the first site moves, and a
 * site made meanwhile that still lands on the host moved too; the sites moved one at a time, a site that does not move
 * left on the host, the rest moved anyway and the setting put back; the host's PHP-FPM switched off and stopped only when
 * none is left on it, a stop that fails said and finished by the step again; with nobody on the host, the step only
 * finishes. The way back switching the host's PHP-FPM on before moving anyone (refused if it does not start), a site
 * landing in a jail meanwhile moved too, and refused once the host has no PHP. In the sources: a new site goes to the
 * jail once moved, and the site page stops offering the host.
 *
 * Runs anywhere: the jails, the moves and the commands are fakes; the real ones are SitePhpTest's and the VM's.
 */
public class SitesToJailsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> asked = new ArrayList<>();
    static final Map<String, String> settings = new HashMap<>(), placements = new HashMap<>();
    static boolean hostFpm = true, makeFails = false, stopFails = false, startFails = false;
    static String failSite = null;
    /** A site made while the others move: when the move reaches {@code raceAfter}, {@code raceSite} appears at {@code racePlace}. */
    static String raceAfter = null, raceSite = null, racePlace = null;
    /** The setting as each move saw it. */
    static final List<Boolean> movedDuring = new ArrayList<>();
    static Path root;

    /** rc.conf's php_fpm_enable, as the fake rc reads it. */
    static boolean enabled = true;
    /** The jails' PHP-FPM not running. */
    static boolean jailFpmDown = false;

    /**
     * The commands, rc's as measured on the VM (auditd, switched off): with rc.conf's NO, "status" answers, "start" and
     * "stop" say "Cannot ..." and exit 0 having done nothing; "onestart" and "onestop" do it.
     */
    static Shell.Result answer(Duration t, Map<String, String> env, String... cmd) {
        String c = String.join(" ", cmd);
        asked.add(c);
        if (!enabled && (c.equals("/usr/sbin/service php_fpm stop") || c.equals("/usr/sbin/service php_fpm start")))
            return new Shell.Result(0, "Cannot '" + cmd[2] + "' php_fpm. Set php_fpm_enable to YES in /etc/rc.conf or use 'one" + cmd[2] + "' instead of '" + cmd[2] + "'.", false, List.of());
        if (c.startsWith("/usr/sbin/jexec ")) return new Shell.Result(jailFpmDown && c.endsWith(" status") ? 1 : 0, "", false, List.of());
        if (c.startsWith("/usr/sbin/jls -j ")) return new Shell.Result(0, "7", false, List.of());
        if (c.equals("/usr/sbin/pkg query %n")) return new Shell.Result(0, hostPhp ? "php84\nphp84-mbstring\n" : "nginx\n", false, List.of());
        if (c.equals("/usr/sbin/service php_fpm status")) return new Shell.Result(hostFpm ? 0 : 1, "", false, List.of());
        if (c.equals("/usr/sbin/service php_fpm stop") || c.equals("/usr/sbin/service php_fpm onestop")) { if (!stopFails) hostFpm = false; return new Shell.Result(stopFails ? 1 : 0, "", false, List.of()); }
        if (c.equals("/usr/sbin/service php_fpm start") || c.equals("/usr/sbin/service php_fpm onestart")) { if (!startFails) hostFpm = true; return new Shell.Result(startFails ? 1 : 0, "", false, List.of()); }
        if (c.equals("/usr/sbin/sysrc php_fpm_enable=NO")) { enabled = false; return new Shell.Result(0, "", false, List.of()); }
        if (c.equals("/usr/sbin/sysrc php_fpm_enable=YES")) { enabled = true; return new Shell.Result(0, "", false, List.of()); }
        return new Shell.Result(1, "not expected: " + c, false, List.of());
    }
    static boolean hostPhp = true;

    static void reset(String... sitesOnHost) throws Exception {
        if (root != null) try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        root = Files.createTempDirectory("sitestojails");
        Files.createDirectories(root.resolve("vhosts"));
        Files.createDirectories(root.resolve("conf"));
        VirtualHost.vhosts = root.resolve("vhosts");
        PhpJails.confDir = root.resolve("conf").toString();
        asked.clear(); settings.clear(); placements.clear();
        hostFpm = true; enabled = true; jailFpmDown = false; makeFails = false; stopFails = false; startFails = false; failSite = null; hostPhp = true;
        raceAfter = null; raceSite = null; racePlace = null; movedDuring.clear();
        for (String s : sitesOnHost) {
            Files.writeString(root.resolve("vhosts/" + s + ".conf"), "server {}\n");
            placements.put(s, "");
        }
    }

    /** The setting that says every site moved, set for the server's PHP removal check; true once set. */
    static boolean settingMoved() {
        settings.put("php_sites_in_jails", "1");
        return SitesToJails.moved();
    }

    /** The server's own PHP, somebody's ({@code theirs}: no site has ever run on it) or the sites': what the panel does to its files. */
    static void theirPhp(boolean theirs) throws Exception {
        Path etc = Files.createDirectories(root.resolve("etc")), conf = etc.resolve("php-fpm.conf"), scan = Files.createDirectories(etc.resolve("php")), log = etc.resolve("php-fpm.log");
        String before = "[global]\n;process_control_timeout = 0\ninclude=/usr/local/etc/php-fpm.d/*.conf\n";
        // Each time a server that has nothing of the panel's yet: no file of the call before, no note of it.
        Files.deleteIfExists(scan.resolve(PhpIsolation.FILE));
        HandEdits.in(Files.createTempDirectory(root, "notes"));
        Files.writeString(conf, before);
        Files.writeString(log, "started\n");
        Files.setPosixFilePermissions(log, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        Files.writeString(ServiceLogs.fpmPid, "1\n");
        Path keepC = PhpFpmGraceful.hostConf, keepS = PhpIsolation.scanFolder;
        List<Path> keepL = ServiceLogs.phpLogs;
        PhpFpmGraceful.Runner keepG = PhpFpmGraceful.runner;
        PhpFpmGraceful.hostConf = conf; PhpIsolation.scanFolder = scan; ServiceLogs.phpLogs = List.of(etc.resolve("php_errors.log"), log); PhpFpmGraceful.runner = c -> true;
        try {
            PhpFpmGraceful.ensureAtBoot();
            boolean wrote = PhpIsolation.apply();
            ServiceLogs.apply();
            String rotation = ServiceLogs.rotationFile().wanted().get();
            boolean closed = !java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(log)).endsWith("r--");
            if (theirs) check("  somebody's own PHP: its php-fpm.conf, its scan folder, its log and the log's rotation are not touched, nor looked after",
                    Files.readString(conf).equals(before) && !wrote && !Files.exists(scan.resolve(PhpIsolation.FILE)) && !closed && (rotation == null || !rotation.contains(log.toString()))
                            && HandPlaces.OF.get("php").get().isEmpty());
            else check("  the sites' own PHP on the server: all four, as before", !Files.readString(conf).equals(before) && wrote && closed && rotation != null && rotation.contains(log.toString())
                    && HandPlaces.OF.get("php").get().size() == 2);
        } finally {
            PhpFpmGraceful.hostConf = keepC; PhpIsolation.scanFolder = keepS; ServiceLogs.phpLogs = keepL; PhpFpmGraceful.runner = keepG;
            Files.delete(ServiceLogs.fpmPid);
        }
    }

    public static void main(String[] args) throws Exception {
        Path keepV = VirtualHost.vhosts;
        String keepConf = PhpJails.confDir, keepRoot = PhpJails.jailsRoot;
        PhpJails.Runner keepJ = PhpJails.runner, keepR = SitesToJails.runner;
        SitePhp.Settings keepSet = SitePhp.settings;
        var keepMake = SitesToJails.makeJail;
        var keepPlace = SitesToJails.place;
        var keepPlacement = SitesToJails.placement;
        List<String> log = new ArrayList<>();
        // The logs' rotation written by the two moves: in a folder of the test's, never the server's.
        Path services = Files.createTempDirectory("sitestojails-services"), keepRotation = ServiceLogs.rotation, keepLogs = ServiceLogs.nginxLogs, keepPid = ServiceLogs.fpmPid;
        List<Path> keepFiles = ServiceLogs.newsyslogFiles;
        var keepEnabled = ServiceLogs.fpmEnabled;
        ServiceLogs.rotation = services.resolve("daemoxcp-services.conf");
        ServiceLogs.nginxLogs = Files.createDirectory(services.resolve("nginx"));
        ServiceLogs.fpmPid = services.resolve("none.pid");
        ServiceLogs.newsyslogFiles = List.of();
        ServiceLogs.fpmEnabled = () -> enabled;
        try {
            PhpJails.runner = SitesToJailsTest::answer;
            SitesToJails.runner = SitesToJailsTest::answer;
            SitePhp.settings = new SitePhp.Settings() {
                @Override public String get(String k) { return settings.getOrDefault(k, ""); }
                @Override public void set(String k, String v) { settings.put(k, v); }
            };
            SitesToJails.makeJail = (v, l) -> {
                asked.add("make " + v);
                if (makeFails) return "no network";
                try { Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php" + v.replace(".", "") + ".conf"), "x {}\n"); } catch (Exception e) { return e.toString(); }
                return null;
            };
            SitesToJails.place = (s, choice, l) -> {
                asked.add("place " + s + " " + choice);
                movedDuring.add(SitesToJails.moved());
                if (s.equals(raceAfter) && raceSite != null) {
                    try { Files.writeString(root.resolve("vhosts/" + raceSite + ".conf"), "server {}\n"); } catch (Exception e) { return e.toString(); }
                    placements.put(raceSite, racePlace);
                    raceSite = null;
                }
                if (s.equals(failSite)) return "nginx refused";
                placements.put(s, choice.equals("host") ? "" : PhpJails.defaultVersion());
                return null;
            };
            SitesToJails.placement = placements::get;

            System.out.println("== 1. Every site to the jails ==");
            reset("a.example.net", "b.example.net", "c.example.net");
            String r = SitesToJails.forward(log::add);
            check("done: " + r, r == null);
            check("  the default version's jail made first (8.4, the host's PHP), then each site to Default, one at a time",
                    asked.indexOf("make 8.4") >= 0 && asked.indexOf("make 8.4") < asked.indexOf("place a.example.net default")
                            && asked.indexOf("place a.example.net default") < asked.indexOf("place b.example.net default")
                            && asked.indexOf("place b.example.net default") < asked.indexOf("place c.example.net default"));
            check("  then the host's PHP-FPM switched off and stopped (onestop: rc's stop does nothing once switched off), after the last site",
                    asked.indexOf("/usr/sbin/sysrc php_fpm_enable=NO") > asked.indexOf("place c.example.net default")
                            && asked.indexOf("/usr/sbin/service php_fpm onestop") > asked.indexOf("/usr/sbin/sysrc php_fpm_enable=NO") && !hostFpm && !enabled);
            check("  its log no longer rotated, nginx's are", Files.readString(ServiceLogs.rotation).contains("/access.log\t") && !Files.readString(ServiceLogs.rotation).contains("php-fpm"));
            check("  moved: new sites go to the jail, and they did from the first site on (a site made meanwhile goes there too)",
                    SitesToJails.moved() && movedDuring.size() == 3 && movedDuring.stream().allMatch(b -> b));
            asked.clear();
            check("again: nothing to move, the jail not made again", SitesToJails.forward(log::add) == null && !asked.contains("make 8.4")
                    && asked.stream().noneMatch(a -> a.startsWith("place")));

            System.out.println("\n== 1b. A site made while the others move ==");
            reset("a.example.net", "b.example.net");
            raceAfter = "a.example.net"; raceSite = "late.example.net"; racePlace = "";
            r = SitesToJails.forward(log::add);
            check("it lands on the host (its making began before the setting): moved too, before the host's PHP-FPM stops (" + r + ")",
                    r == null && "8.4".equals(placements.get("late.example.net")) && asked.indexOf("place late.example.net default") >= 0
                            && asked.indexOf("place late.example.net default") < asked.indexOf("/usr/sbin/sysrc php_fpm_enable=NO") && !hostFpm);

            System.out.println("\n== 1c. The host's PHP-FPM that does not stop ==");
            reset("a.example.net");
            stopFails = true;
            r = SitesToJails.forward(log::add);
            check("said (" + r + "); switched off in rc.conf all the same, the setting kept (every site is in a jail)",
                    r != null && r.contains("did not stop") && asked.contains("/usr/sbin/sysrc php_fpm_enable=NO") && SitesToJails.moved() && hostFpm);
            stopFails = false;
            asked.clear();
            r = SitesToJails.forward(log::add);
            check("  the step again finishes it: nobody to move, only the stop (" + r + ")", r == null && !hostFpm
                    && asked.stream().noneMatch(a -> a.startsWith("place") || a.startsWith("make")));

            System.out.println("\n== 1d. Nobody on the host: the step only finishes ==");
            reset();
            Files.writeString(root.resolve("vhosts/x.example.net.conf"), "server {}\n");
            placements.put("x.example.net", "8.5");
            r = SitesToJails.forward(log::add);
            check("sites moved one by one before (or none yet): nobody moved, the host's PHP-FPM off, new sites to the jail (" + r + ")",
                    r == null && asked.stream().noneMatch(a -> a.startsWith("place")) && !hostFpm && SitesToJails.moved() && "8.5".equals(placements.get("x.example.net")));

            System.out.println("\n== 2. A site that does not move ==");
            reset("a.example.net", "b.example.net", "c.example.net");
            failSite = "b.example.net";
            r = SitesToJails.forward(log::add);
            check("said, with the site (" + r + ")", r != null && r.contains("b.example.net"));
            check("  the others moved all the same", "8.4".equals(placements.get("a.example.net")) && "8.4".equals(placements.get("c.example.net")));
            check("  the host's PHP-FPM left running for it, not switched off; the setting back: new sites on the host again", hostFpm && !asked.contains("/usr/sbin/service php_fpm onestop")
                    && !asked.contains("/usr/sbin/sysrc php_fpm_enable=NO") && !SitesToJails.moved() && movedDuring.contains(true));
            reset("a.example.net");
            makeFails = true;
            r = SitesToJails.forward(log::add);
            check("the jail not made: no site touched (" + r + ")", r != null && asked.stream().noneMatch(a -> a.startsWith("place")) && hostFpm);

            System.out.println("\n== 3. Back ==");
            reset("a.example.net", "b.example.net");
            SitesToJails.forward(log::add);
            asked.clear();
            movedDuring.clear();
            r = SitesToJails.back(log::add);
            check("done: " + r, r == null && "".equals(placements.get("a.example.net")) && "".equals(placements.get("b.example.net")));
            check("  the host's PHP-FPM switched on and started before anyone moved", asked.indexOf("/usr/sbin/sysrc php_fpm_enable=YES") < asked.indexOf("/usr/sbin/service php_fpm start")
                    && asked.indexOf("/usr/sbin/service php_fpm start") < asked.indexOf("place a.example.net host") && hostFpm);
            check("  its log rotated again", Files.readString(ServiceLogs.rotation).contains("php-fpm.log\troot:wheel\t"));
            check("  new sites on the host again, from before the first site moved", !SitesToJails.moved() && movedDuring.stream().noneMatch(b -> b));
            reset("a.example.net", "b.example.net");
            SitesToJails.forward(log::add);
            raceAfter = "a.example.net"; raceSite = "late.example.net"; racePlace = "8.4";
            r = SitesToJails.back(log::add);
            check("a site that lands in the jail while the others go back (its making began before): back too (" + r + ")",
                    r == null && "".equals(placements.get("late.example.net")));
            reset("a.example.net");
            SitesToJails.forward(log::add);
            startFails = true;
            asked.clear();
            r = SitesToJails.back(log::add);
            check("the host's PHP-FPM that does not start: refused before anyone moves, switched off again as it was, the setting kept (" + r + ")",
                    r != null && asked.stream().noneMatch(a -> a.startsWith("place")) && SitesToJails.moved() && "8.4".equals(placements.get("a.example.net"))
                            && asked.lastIndexOf("/usr/sbin/sysrc php_fpm_enable=NO") > asked.indexOf("/usr/sbin/sysrc php_fpm_enable=YES"));
            reset("a.example.net");
            hostPhp = false;
            r = SitesToJails.back(log::add);
            check("the host with no PHP: refused, nothing done (" + r + ")", r != null && asked.stream().noneMatch(a -> a.startsWith("place") || a.startsWith("/usr/sbin/sysrc")));

            System.out.println("\n== 5. The Home's PHP-FPM once every site has moved ==");
            reset();
            hostPhp = true;
            PhpJails.jailsRoot = root.resolve("jails").toString();
            for (String v : new String[]{"84", "85"}) {
                Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php" + v + ".conf"), "x {}\n");
                Files.createDirectories(root.resolve("jails/php" + v + "/usr/local/etc/php-fpm.d"));
            }
            Files.writeString(root.resolve("jails/php84/usr/local/etc/php-fpm.d/a_example_net.conf"), "[a_example_net]\n");
            Files.writeString(root.resolve("jails/php85/usr/local/etc/php-fpm.d/www.conf"), "[www]\n");
            asked.clear();
            check("its state: the PHP-FPM of the jail that holds sites, not the empty jail's nor the server's (off on purpose)",
                    SitesToJails.homeFpm(5) && asked.equals(List.of("/usr/sbin/jexec daemoxcp_php84 /usr/sbin/service php_fpm status")));
            jailFpmDown = true;
            check("  that PHP-FPM down: stopped", !SitesToJails.homeFpm(5));
            jailFpmDown = false;
            asked.clear();
            check("restart: in that jail, nowhere else", SitesToJails.homeFpm(2) && asked.equals(List.of("/usr/sbin/jexec daemoxcp_php84 /usr/sbin/service php_fpm restart")));
            asked.clear();
            check("an action that is not one: refused, nothing run", !SitesToJails.homeFpm(9) && asked.isEmpty());
            Files.delete(root.resolve("jails/php84/usr/local/etc/php-fpm.d/a_example_net.conf"));
            asked.clear();
            check("no site yet: its state is the default version's jail, where the next site goes; a restart has nothing to do",
                    SitesToJails.homeFpm(5) && asked.contains("/usr/sbin/jls -j daemoxcp_php84 jid") && SitesToJails.homeFpm(2)
                            && asked.stream().noneMatch(a -> a.startsWith("/usr/sbin/jexec") || a.startsWith("/usr/sbin/service")));

            System.out.println("\n== 6. The default version changed (stage 4) ==");
            reset("a.example.net", "b.example.net", "c.example.net");
            for (String v : new String[]{"84", "85"}) Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php" + v + ".conf"), "x {}\n");
            settings.put("site_php_a.example.net", "default");
            settings.put("site_php_b.example.net", "default");
            settings.put("site_php_c.example.net", "8.4");
            for (String x : new String[]{"a", "b", "c"}) placements.put(x + ".example.net", "8.4");
            r = SitesToJails.changeDefault("8.5", log::add);
            check("Default 8.4 -> 8.5 (" + r + "): the sites on Default in 8.5's jail, the one fixed on 8.4 left there",
                    r == null && "8.5".equals(placements.get("a.example.net")) && "8.5".equals(placements.get("b.example.net"))
                            && "8.4".equals(placements.get("c.example.net")) && asked.stream().noneMatch(a -> a.startsWith("place c.example.net"))
                            && "8.5".equals(settings.get("php_default_version")) && PhpJails.defaultVersion().equals("8.5"));
            asked.clear();
            check("the same again: nobody moved", SitesToJails.changeDefault("8.5", log::add) == null && asked.stream().noneMatch(a -> a.startsWith("place")));
            reset("a.example.net", "b.example.net");
            for (String v : new String[]{"84", "85"}) Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php" + v + ".conf"), "x {}\n");
            settings.put("site_php_a.example.net", "default");
            settings.put("site_php_b.example.net", "default");
            placements.put("a.example.net", "8.4");
            placements.put("b.example.net", "8.4");
            failSite = "b.example.net";
            r = SitesToJails.changeDefault("8.5", log::add);
            check("a site that does not move: said (" + r + "), the default of before back, the site moved before back with it",
                    r != null && r.contains("b.example.net") && settings.getOrDefault("php_default_version", "").isEmpty()
                            && PhpJails.defaultVersion().equals("8.4") && "8.4".equals(placements.get("a.example.net"))
                            && asked.stream().filter(a -> a.equals("place a.example.net default")).count() == 2);
            failSite = null;
            asked.clear();
            r = SitesToJails.changeDefault("8.6", log::add);
            check("a version with no jail: refused (" + r + "), nobody moved, the default as it was",
                    r != null && asked.stream().noneMatch(a -> a.startsWith("place")) && PhpJails.defaultVersion().equals("8.4"));

            System.out.println("\n== 7. A new server: no PHP on it, ever (stage 7) ==");
            reset("a.example.net");
            r = SitesToJails.fresh(log::add);
            check("a server whose sites run on its own PHP: left to the PHP page's step (" + r + "), nothing made, nothing set", r != null && !SitesToJails.fresh()
                    && !asked.contains("make 8.4") && !SitesToJails.moved() && settings.getOrDefault("php_default_version", "").isEmpty());
            reset();
            hostPhp = false;
            r = SitesToJails.fresh(log::add);
            check("no PHP on it: PHP " + SitesToJails.FRESH_DEFAULT + " the default, its jail made, every site to come sent there (" + r + ")", r == null
                    && asked.contains("make " + SitesToJails.FRESH_DEFAULT) && SitesToJails.moved() && SitesToJails.FRESH_DEFAULT.equals(PhpJails.defaultVersion()));
            asked.clear();
            check("  again (the console's step run twice): the jail not made again", SitesToJails.fresh(log::add) == null && !asked.contains("make 8.4"));
            reset();
            r = SitesToJails.fresh(log::add);
            check("a PHP somebody put there for something of their own, no site on it: the jail made all the same (" + r + "), and that PHP is nothing of the sites'", r == null
                    && asked.contains("make " + SitesToJails.FRESH_DEFAULT) && SitesToJails.moved() && PhpJails.hostVersion().isEmpty() && !PhpJails.installedVersion().isEmpty()
                    && PhpTarget.of("host") == null && HostPhp.notRemovable(List.of("php84")).contains("not the panel's"));
            theirPhp(true);
            settings.remove("php_jails_fresh");
            settings.remove("php_sites_in_jails");
            var keepBy = SitesToJails.phpByPanel;
            try {
                SitesToJails.phpByPanel = () -> true;
                theirPhp(false);
                SitesToJails.phpByPanel = () -> false;
                check("while the panel installs nginx, before its PHP's jail: a PHP no site runs on is somebody's own already", SitesToJails.theirPhp());
                theirPhp(true);
                Files.writeString(root.resolve("vhosts/a.example.net.conf"), "server {}\n");
                placements.put("a.example.net", "");
                check("  with a site on it: the sites', whoever put it there", !SitesToJails.theirPhp());
                theirPhp(false);
            } finally { SitesToJails.phpByPanel = keepBy; }
            for (String had : new String[] { "", "php84" }) {
                reset();
                hostPhp = false;
                settings.put("php_sites_in_jails", "1");
                settings.put(HostPhp.PACKAGES, had);
                boolean before = SitesToJails.fresh();
                SitesToJails.markFresh();
                check(had.isEmpty() ? "a server of before that never had one of its own: known at the start" : "  one whose PHP was removed from the page: not", !before && SitesToJails.moved() && SitesToJails.fresh() == had.isEmpty());
            }
            reset();
            hostPhp = false;
            makeFails = true;
            r = SitesToJails.fresh(log::add);
            check("its jail not made (no network): said (" + r + "), new sites not sent to a jail that is not there", r != null && r.contains("no network") && !SitesToJails.moved());
            makeFails = false;
            check("  the console's step again: made this time", SitesToJails.fresh(log::add) == null && SitesToJails.moved());

            System.out.println("\n== 8. The sites' folder not read: never \"no site left\" (DaemoxCP Mail's pull request 354) ==");
            reset("a.example.net", "b.example.net");
            Files.writeString(root.resolve("vhosts-file"), "not a folder\n");
            VirtualHost.vhosts = root.resolve("vhosts-file");
            check("the sites on the host's PHP and in the jails: not known (null), never none",
                    SitesToJails.onHost() == null && SitesToJails.inJails() == null);
            r = SitesToJails.forward(log::add);
            check("every site to the jails: refused, said (" + r + ")", r != null && r.startsWith(SitesToJails.NOT_READ));
            check("  the host's PHP-FPM left on and running, never switched off under the sites (until 18/12/2026 it was)",
                    hostFpm && enabled && !asked.contains("/usr/sbin/sysrc php_fpm_enable=NO") && !asked.contains("/usr/sbin/service php_fpm onestop"));
            check("  nobody moved, new sites not sent to the jail", asked.stream().noneMatch(x -> x.startsWith("place")) && !SitesToJails.moved());
            check("  the server's PHP not removable: why said (" + HostPhp.notRemovable(List.of("php84")) + ")",
                    settingMoved() && HostPhp.notRemovable(List.of("php84")) != null && HostPhp.notRemovable(List.of("php84")).startsWith(SitesToJails.NOT_READ));
            settings.put("php_sites_in_jails", "1");
            r = SitesToJails.back(log::add);
            check("every site back to the host: said not done (" + r + "), never \"done\"", r != null && r.startsWith(SitesToJails.NOT_READ));
            java.util.Map<String, Object> host = PhpTarget.all().stream().filter(m -> Boolean.TRUE.equals(m.get("host"))).findFirst().orElse(null);
            check("  the page's PHP of the server: its sites null (shown -), never 0", host != null && host.containsKey("sites") && host.get("sites") == null);
            VirtualHost.vhosts = root.resolve("vhosts");
        } finally {
            VirtualHost.vhosts = keepV; PhpJails.confDir = keepConf; PhpJails.jailsRoot = keepRoot; PhpJails.runner = keepJ; SitesToJails.runner = keepR; SitePhp.settings = keepSet;
            SitesToJails.makeJail = keepMake; SitesToJails.place = keepPlace; SitesToJails.placement = keepPlacement;
            ServiceLogs.rotation = keepRotation; ServiceLogs.nginxLogs = keepLogs; ServiceLogs.fpmPid = keepPid; ServiceLogs.newsyslogFiles = keepFiles; ServiceLogs.fpmEnabled = keepEnabled;
            try (Stream<Path> s = Files.walk(services)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
            if (root != null) try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }

        System.out.println("\n== 4. In the sources ==");
        String iso = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteUser.java"));
        // Since stage 5 a site's PHP may also be chosen (SitePhp.validChoice): with no choice, the default version's jail
        // once every site has moved; a version chosen, its jail.
        String toJail = "if (choice == null ? SitesToJails.moved() : !choice.equals(\"host\")) {";
        check("a new site goes to the default version's jail once every site has moved (or to the jail chosen), before any host pool is written",
                iso.indexOf(toJail) > 0 && iso.indexOf(toJail) < iso.indexOf("writeAtomically(filePool, poolFor(domain, name,"));
        check("the site page stops offering the host's PHP once every site has moved",
                Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SitePhp.java")).contains("!PhpJails.hostVersion().isEmpty() && !SitesToJails.moved()"));

        String api = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/SystemApi.java"));
        check("the packages of a PHP that is somebody's own are not the panel's to lock", api.contains("boolean theirPhp = org.daemoxcp.web.system.SitesToJails.theirPhp();")
                && api.contains("if (!theirPhp && n.matches(\"php[0-9].*\")") && api.contains("if (theirPhp && p[0].startsWith(\"php\")) continue;")
                && api.contains("if (p[0].equals(\"python3\") && !isLockedIn(locked, p[0])) continue;"));
        String action = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/services/ServiceAction.java"));
        String status = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/services/ServiceStatus.java"));
        // What the Home does with them is ServiceActionTest's (the handlers with these two replaced): here, that they are
        // SitesToJails's own.
        check("every service action of the Home in the audit log, with where PHP-FPM was acted on",
                action.contains("ExchangeHelpers.audit(exchange, sessionId, \"SERVICE_ACTION\"")
                        && action.contains("\" where=jails\"") && action.contains("static String describe(int service, int action)"));
        check("the Home's PHP-FPM buttons and state are the jails' once every site has moved",
                action.contains("jails = SitesToJails::moved;") && action.contains("jailFpm = SitesToJails::homeFpm;")
                        && action.contains("boolean inJails = service == 2 && jails.getAsBoolean();")
                        && status.contains("service.equals(\"2\") && ServiceAction.jails.getAsBoolean()") && status.contains("ServiceAction.jailFpm.test(5)"));

        // MySQL's socket moves with the first site (MysqlSocket.ensure restarts it): on 28/12/2026, on a real server, the sites
        // with a database answered 500 for ten seconds, and the question before had said that they keep answering.
        for (String lang : List.of("en", "it")) {
            org.json.JSONObject texts = new org.json.JSONObject(Files.readString(Path.of("src/main/resources/lang/" + lang + ".json")));
            for (String key : List.of("php.sites.toJailsHint", "php.sites.toJailsConfirm", "vhostMod.phpVersion.hint", "vhostMod.phpVersion.confirm"))
                check(lang + ".json, " + key + ": MySQL's restart and what the sites with a database do meanwhile",
                        texts.getString(key).contains("MySQL") && texts.getString(key).contains("database"));
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
