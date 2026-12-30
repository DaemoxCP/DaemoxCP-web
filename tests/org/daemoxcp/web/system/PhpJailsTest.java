package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * PhpJails (PHP-JAILS.md stage 1): one jail per PHP version, made and removed by the panel as root. The pure parts
 * (names, the versions offered, the release, the MANIFEST, the jail's configuration), then make and remove with a fake
 * system that answers each command: the order of the steps, base.txz never extracted unless its hash is the MANIFEST's,
 * a failure at any step undoing everything, the dataset never destroyed while something is mounted below it, a removal
 * refused for the default version, a site's pool or a site's folder still mounted.
 *
 * Runs anywhere: no command is run for real, the folders are its own. What the real system does is in PHP-JAILS.md
 * section 3 and in the VM's proofs.
 */
public class PhpJailsTest {

    static int failed = 0;

    static String rights(Path p) {
        try {
            return java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
        } catch (java.io.IOException e) {
            return e.toString();
        }
    }

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** Folders the panel pinned (chflags sunlnk, real on the VM, PhpJails.mountPoint) unpinned, so that the test can remove them. */
    static void unpin(Path p) {
        try {
            if (p != null && Files.exists(p)) new ProcessBuilder("/bin/chflags", "-R", "nosunlnk", p.toString()).inheritIO().start().waitFor();
        } catch (Exception e) {
            System.out.println("  (not unpinned: " + e.getMessage() + ")");
        }
    }

    /** Another program that holds the mark of the jail it is making, taken as the panel takes it. */
    static Process holding(Path file) throws Exception { return another(Holder.class, file); }

    static Process another(Class<?> program, Path file) throws Exception {
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"),
                program.getName(), file.toString()).redirectErrorStream(true).start();
        String said = p.inputReader().readLine();
        if (!"held".equals(said)) throw new IllegalStateException("the other program does not hold the file: " + said);
        return p;
    }

    public static class Holder {
        public static void main(String[] args) throws Exception {
            try (PhpJails.Mark m = PhpJails.Mark.take(Path.of(args[0]))) {
                System.out.println(m == null ? "not taken" : "held");
                Thread.sleep(120_000);
            }
        }
    }

    /** Another panel that makes jails without a pause: takes the mark, finishes, removes it. */
    public static class Finisher {
        public static void main(String[] args) throws Exception {
            Path mark = Path.of(args[0]);
            System.out.println("held");
            for (long until = System.nanoTime() + 120_000_000_000L; System.nanoTime() < until; ) {
                try (PhpJails.Mark m = PhpJails.Mark.take(mark)) {
                    if (m != null) Files.deleteIfExists(mark);
                }
            }
        }
    }

    /** The fake system: what it was asked, and how it answers. */
    static final List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** A line sysrc -x does not find in rc.conf. */
    static String outAlready;
    static String hostVersion = "15.1-RELEASE-p7", jailVersion = "15.1-RELEASE-p7";
    static byte[] base = "the base".getBytes(StandardCharsets.UTF_8);
    static String manifestHash;
    static String jailList = "";
    static String failOn = null;          // a command that fails, by its start
    static List<String> mounted = new ArrayList<>();
    static boolean running = false, unmounted = false;
    static int stalls = 0;
    /** What FreeBSD's signed package of the MANIFESTs holds, by the release's name; null: pkg downloads nothing. */
    static Map<String, String> manifests;
    static String manifest() { return "base-dbg.txz\t" + "0".repeat(64) + "\t1\tbase_dbg\n" + "base.txz\t" + manifestHash + "\t30000\tbase\t\"Base system (MANDATORY)\"\ton\n"; }
    static boolean hostPhp = true, php84Running = false;
    static final Map<String, String> settings = new java.util.HashMap<>();
    /** How many more looks a stopped jail stays dying. */
    static int dying = 0;
    static final java.util.Set<String> datasets = new java.util.HashSet<>();
    static Path root;

    static Shell.Result ok(String out) { return new Shell.Result(0, out, false, List.of()); }
    static Shell.Result no(String out) { return new Shell.Result(1, out, false, List.of()); }

    static Shell.Result answer(Duration t, Map<String, String> env, String... cmd) {
        String c = String.join(" ", cmd);
        asked.add(c);
        try {
            if (failOn != null && c.startsWith(failOn)) return no("failed on purpose");
            if (c.equals("/usr/sbin/jls -j daemoxcp_php84 jid")) return php84Running ? ok("9") : no("jail not found");
            if (c.equals("/sbin/zfs list -H -o name /")) return ok("zroot/ROOT/default");
            if (c.startsWith("/sbin/zfs list -H -o name ")) {
                String ds = cmd[cmd.length - 1];
                return datasets.contains(ds) ? ok(ds) : no("dataset does not exist");
            }
            if (c.startsWith("/sbin/zfs get -H -o value mounted ")) return ok(unmounted ? "no" : "yes");
            if (c.startsWith("/sbin/zfs create")) {
                String ds = cmd[cmd.length - 1];
                datasets.add(ds);
                if (ds.split("/").length == 3) Files.createDirectories(Path.of(PhpJails.jailsRoot, ds.substring(ds.lastIndexOf('/') + 1)));
                return ok("");
            }
            if (c.startsWith("/sbin/zfs destroy")) {
                String ds = cmd[cmd.length - 1];
                datasets.remove(ds);
                Path p = Path.of(PhpJails.jailsRoot, ds.substring(ds.lastIndexOf('/') + 1));
                unpin(p);
                if (Files.exists(p)) try (Stream<Path> s = Files.walk(p)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
                return ok("");
            }
            if (c.equals("/bin/freebsd-version -u")) return ok(hostVersion);
            if (c.equals("/usr/bin/uname -m")) return ok("arm64");
            if (c.equals("/usr/bin/uname -p")) return ok("aarch64");
            if (c.startsWith("/usr/bin/fetch")) {
                Path out = Path.of(cmd[cmd.length - 2]);
                String url = cmd[cmd.length - 1];
                boolean resume = List.of(cmd).contains("-r");
                if (url.endsWith("MANIFEST")) Files.writeString(out, manifest());
                else {
                    // As measured on the VM: a stalled download leaves part of the file; -r takes it up where it stopped.
                    int from = resume && Files.exists(out) ? (int) Files.size(out) : 0;
                    if (!resume) Files.deleteIfExists(out);
                    if (stalls > 0) {
                        stalls--;
                        int to = Math.min(base.length, from + 3);
                        Files.write(out, java.util.Arrays.copyOfRange(base, from, to), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                        return no("fetch: transfer timed out");
                    }
                    Files.write(out, java.util.Arrays.copyOfRange(base, from, base.length), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                }
                return ok("");
            }
            if (c.startsWith("/usr/sbin/pkg fetch -y -o ") && c.endsWith(" freebsd-release-manifests")) {
                if (manifests != null) Files.writeString(Files.createDirectories(Path.of(cmd[4], "All", "Hashed")).resolve("freebsd-release-manifests-20261212~2$abc.pkg"), "a package");
                return ok("");
            }
            if (c.startsWith("/usr/bin/tar -tf ") && cmd[2].contains("freebsd-release-manifests"))
                return ok("+COMPACT_MANIFEST\n" + String.join("\n", manifests.keySet().stream().map(n -> PhpJails.MANIFESTS_FOLDER + n).toList()) + "\n");
            if (c.startsWith("/usr/bin/tar -xOf ")) return ok("tar: Removing leading '/' from member names\n" + manifests.get(cmd[3].substring(PhpJails.MANIFESTS_FOLDER.length())));
            if (c.startsWith("/usr/bin/tar -xf")) {
                Path p = Path.of(cmd[4]);
                for (String d : List.of("etc", "bin", "usr/local/etc/php-fpm.d", "var/cron/tabs")) Files.createDirectories(p.resolve(d));
                Files.writeString(p.resolve("bin/freebsd-version"), "#!/bin/sh\n");
                return ok("");
            }
            if (cmd[0].endsWith("/bin/freebsd-version") && cmd[0].startsWith(PhpJails.jailsRoot)) return ok(jailVersion);
            if (c.startsWith("/usr/sbin/freebsd-update")) return c.endsWith(" install") ? new Shell.Result(2, "No updates are available to install.", false, List.of()) : ok("");
            if (c.equals("/usr/sbin/sysrc -n jail_list")) return ok(jailList);
            if (c.equals(outAlready)) return new Shell.Result(1, "sysrc: unknown variable 'jail_enable'", false, List.of());
            if (c.startsWith("/usr/sbin/sysrc -j") && c.endsWith(" cron_enable")) return ok(asked.stream().anyMatch(a -> a.endsWith(" cron_enable=YES")) ? "YES" : "NO");
            if (c.startsWith("/usr/sbin/sysrc")) return ok("");
            if (c.startsWith("/usr/sbin/service jail onestart")) { running = true; return ok("Starting jails"); }
            // As on the VM: stopping the jail unmounts the devfs it mounted.
            if (c.startsWith("/usr/sbin/service jail onestop") || c.startsWith("/usr/sbin/jail -r")) {
                running = false;
                mounted.removeIf(m -> m.endsWith("/dev"));
                return ok("");
            }
            // As on the VM: a jail stopped stays dying a while ("jls -d" lists it by name), its dataset busy meanwhile.
            if (c.equals("/usr/sbin/jls -d name")) {
                if (running) return ok("name\ndaemoxcp_php85\n");
                if (dying > 0) { dying--; return ok("name\ndaemoxcp_php85\n"); }
                return ok("name\n");
            }
            if (c.startsWith("/sbin/zfs destroy") && dying > 0) return no("cannot unmount: pool or dataset is busy");
            if (c.startsWith("/usr/sbin/jls")) return running ? ok("2") : no("jail not found");
            if (c.equals("/usr/sbin/pkg query %n")) return ok(hostPhp ? "php84\nphp84-mbstring\nphp84-opcache\nnginx\n" : "nginx\n");
            // The default version's jail, the reference once the server has no PHP (stage 7).
            if (c.equals("/usr/sbin/pkg -j daemoxcp_php84 query %n")) return ok("php84\nphp84-gd\nphp84-mbstring\npkg\n");
            if (c.startsWith("/usr/sbin/pkg -j") && c.contains(" rquery ")) return c.endsWith("-opcache") ? ok("") : ok(cmd[cmd.length - 1]);
            if (c.startsWith("/usr/sbin/pkg -j") && c.contains(" install ")) {
                Path p = Path.of(PhpJails.jailsRoot, "php85");
                Files.writeString(p.resolve("usr/local/etc/php-fpm.d/www.conf"), "listen = 127.0.0.1:9000\n");
                Files.writeString(p.resolve("usr/local/etc/php.ini-production"), "; production\n");
                Files.writeString(Files.createDirectories(p.resolve("usr/local/sbin")).resolve("php-fpm"), "");
                return ok("installed");
            }
            if (c.startsWith("/usr/sbin/pkg -j") && c.endsWith(" update")) return ok("");
            if (c.startsWith("/usr/sbin/jexec") && c.endsWith("php -v")) return ok("PHP 8.5.13 (cli) (NTS)\nCopyright");
            if (c.startsWith("/usr/sbin/jexec") && c.endsWith("php -m")) return ok("[PHP Modules]\nCore\nmbstring\n[Zend Modules]\nZend OPcache\n");
            if (c.equals("/usr/local/bin/php -m")) return ok("[PHP Modules]\nCore\nmbstring\n[Zend Modules]\nZend OPcache\n");
            if (c.equals("/sbin/mount -p")) {
                StringBuilder sb = new StringBuilder("zroot/ROOT/default\t/\tzfs\trw\t0 0\n");
                for (String m : mounted) sb.append("x\t").append(m).append("\tnullfs\trw\t0 0\n");
                return ok(sb.toString());
            }
            return no("not expected: " + c);
        } catch (Exception e) {
            return no(e.toString());
        }
    }

    static void reset() throws Exception {
        asked.clear();
        failOn = null;
        mounted.clear();
        datasets.clear();
        running = unmounted = false;
        dying = 0;
        hostPhp = true;
        php84Running = false;
        settings.clear();
        hostVersion = jailVersion = "15.1-RELEASE-p7";
        manifestHash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(base));
        manifests = new java.util.TreeMap<>(Map.of("amd64-amd64-15.1-RELEASE", "base.txz\t" + "9".repeat(64) + "\t1\tbase\n", "arm64-aarch64-15.1-RELEASE", manifest()));
        for (String d : List.of("jails", "conf", "work")) {
            unpin(root.resolve(d));
            if (Files.exists(root.resolve(d))) try (Stream<Path> s = Files.walk(root.resolve(d))) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }
        Files.createDirectories(root.resolve("jails"));
    }

    static List<String> sysrc() { return asked.stream().filter(a -> a.startsWith("/usr/sbin/sysrc ")).map(a -> a.substring(16)).toList(); }

    static boolean askedStart(String prefix) { return asked.stream().anyMatch(a -> a.startsWith(prefix)); }
    static int index(String prefix) { for (int i = 0; i < asked.size(); i++) if (asked.get(i).startsWith(prefix)) return i; return -1; }

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name"))) {
            System.out.println("needs root (on the VM): the jail's files are root's, as the panel writes them");
            System.exit(1);
        }
        if (args.length == 0) {
            // The panel's umask is 077, and a file it writes without giving it its rights comes out rw-------: the checks
            // run in a JVM started with 077, or a file left to the umask would pass here (the suite starts with 022).
            String java = System.getProperty("java.home") + "/bin/java";
            Shell.Result r = Shell.runPanelPart(Duration.ofMinutes(5), null, "/bin/sh", "-c", "umask 077 && exec \"$0\" \"$@\"", java,
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-Ddaemoxcp.by.hand.dir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"), PhpJailsTest.class.getName(), "--inside");
            System.out.print(r.output());
            boolean ran = r.output().contains("== 10. In the sources ==");
            if (!ran) System.out.println("  FAILED the checks did not run in a JVM with umask 077 (exit " + r.exitCode() + ")");
            System.exit(ran && r.exitCode() == 0 && r.output().contains("\nALL GREEN") ? 0 : 1);
        }
        System.out.println("== 1. Names ==");
        check("php84 is 8.4, php85 is 8.5; anything else none", "8.4".equals(PhpJails.version("php84")) && "8.5".equals(PhpJails.version("php85"))
                && PhpJails.version("php8") == null && PhpJails.version("php84-mbstring") == null && PhpJails.version("perl5") == null);
        check("8.5 is php85; a name with anything else none", "php85".equals(PhpJails.pkgName("8.5")) && PhpJails.pkgName("8.x") == null
                && PhpJails.pkgName("../8.5") == null && PhpJails.pkgName("8.5;id") == null && PhpJails.pkgName(null) == null);
        check("the jail's name: daemoxcp_php85 (an underscore: rc's variables cannot hold a dash)", "daemoxcp_php85".equals(PhpJails.jailName("8.5")));

        System.out.println("\n== 2. The versions offered ==");
        String rq = "php82 8.2.36\nphp83 8.3.37\nphp84 8.4.28\nphp85 8.5.13\nphp86 8.6.0.r3\n";
        check("a release candidate is not a final release; a port's revision and epoch are",
                !PhpJails.finalRelease("8.6.0.r3") && !PhpJails.finalRelease("8.6.0RC3") && PhpJails.finalRelease("8.4.28")
                        && PhpJails.finalRelease("8.4.28_1") && PhpJails.finalRelease("8.4.28_1,1"));
        check("the two newest final versions (the owner's choice): " + PhpJails.offered(rq, List.of()), PhpJails.offered(rq, List.of()).equals(List.of("8.5", "8.4")));
        check("  plus a version whose jail is there: " + PhpJails.offered(rq, List.of("8.3")), PhpJails.offered(rq, List.of("8.3")).equals(List.of("8.5", "8.4", "8.3")));
        check("  once 8.6 is final: 8.6 and 8.5", PhpJails.offered(rq.replace("8.6.0.r3", "8.6.1"), List.of()).equals(List.of("8.6", "8.5")));
        check("  8.10 is newer than 8.9", PhpJails.offered("php89 8.9.1\nphp810 8.10.0\n", List.of()).equals(List.of("8.10", "8.9")));
        check("  lines that are not phpXY ignored", PhpJails.offered("php84-mbstring 8.4.28\ngarbage\nphp85 8.5.13\n", List.of()).equals(List.of("8.5")));

        System.out.println("\n== 3. The release and its MANIFEST ==");
        check("15.1-RELEASE-p7 and 15.1-RELEASE: 15.1-RELEASE; STABLE, CURRENT, BETA: none",
                "15.1-RELEASE".equals(PhpJails.release("15.1-RELEASE-p7")) && "15.1-RELEASE".equals(PhpJails.release("15.1-RELEASE"))
                        && PhpJails.release("15.0-STABLE") == null && PhpJails.release("16.0-CURRENT") == null && PhpJails.release("15.1-BETA2") == null);
        check("the folder: arm64/aarch64/15.1-RELEASE/", "arm64/aarch64/15.1-RELEASE/".equals(PhpJails.releaseFolder("arm64", "aarch64", "15.1-RELEASE")));
        String h = "5b7a46a0abfbe23a1d4454b5600e2efcfce16b705bc7e9c851c37470c035ef98";
        check("base.txz's hash from the MANIFEST, not base-dbg.txz's", h.equals(PhpJails.manifestHash("base-dbg.txz\t" + "1".repeat(64) + "\t1\n" + "base.txz\t" + h + "\t30000\tbase\n")));
        check("  none when it is not there or not a hash", PhpJails.manifestHash("kernel.txz\t" + h + "\n") == null
                && PhpJails.manifestHash("base.txz\tnot-a-hash\n") == null && PhpJails.manifestHash("base.txz\t" + h.toUpperCase() + "\n") == null);

        System.out.println("\n== 4. The jail's configuration ==");
        root = Files.createTempDirectory("phpjails");
        PhpJails.jailsRoot = root.resolve("jails").toString();
        PhpJails.confDir = root.resolve("conf").toString();
        PhpJails.workDir = root.resolve("work").toString();
        PhpJails.hostIni = root.resolve("host-php.ini").toString();
        // Never the VM's /var/log: its real PHP 8.5 jail has its console log there.
        PhpJails.logDir = Files.createDirectories(root.resolve("log")).toString();
        Files.writeString(root.resolve("host-php.ini"), "memory_limit = 256M\n");
        String conf = PhpJails.jailConf("8.5");
        check("the host's addresses (as PHP has them today; pf's rules per user hold), devfs's jail rules, no other mount seen",
                conf.contains("ip4 = inherit;") && conf.contains("ip6 = inherit;") && conf.contains("devfs_ruleset = 4;") && conf.contains("enforce_statfs = 2;"));
        check("  no allow.* (raw sockets, mounts...), its fstab, rc inside", !conf.contains("allow.") && conf.contains("mount.fstab = \"" + root.resolve("conf/daemoxcp_php85.fstab") + "\";")
                && conf.contains("exec.start = \"/bin/sh /etc/rc\";") && conf.contains("path = \"" + root.resolve("jails/php85") + "\";"));
        check("the jail's rc.conf: no mail daemon, syslogd off the network, PHP-FPM off until a site", PhpJails.jailRcConf().contains("sendmail_enable=\"NONE\"")
                && PhpJails.jailRcConf().contains("syslogd_flags=\"-ss\"") && PhpJails.jailRcConf().contains("php_fpm_enable=\"NO\""));
        check("the host's extensions as suffixes", PhpJails.extensionSuffixes("php84\nphp84-mbstring\nphp84-pecl-rdkafka\nnginx\n").equals(List.of("mbstring", "pecl-rdkafka")));
        check("php -m's modules, without its headings", PhpJails.modules("[PHP Modules]\nCore\nmbstring\n\n[Zend Modules]\nZend OPcache\n").equals(new java.util.TreeSet<>(List.of("core", "mbstring", "zend opcache"))));

        Path keepScript = PhpJailsService.script, keepJailConf = PhpJailsService.jailConf;
        PhpJailsService.script = Files.createDirectories(root.resolve("rc.d")).resolve(PhpJailsService.NAME);
        PhpJailsService.jailConf = root.resolve("jail.conf");
        PhpJails.Runner keep = PhpJails.runner;
        PhpJails.runner = PhpJailsTest::answer;
        var keepPause = PhpJails.pause;
        PhpJails.pause = ms -> { };
        // The jail's cron (JailCron.ensureJail at the end of a making) through the same fake: never the VM's real jails.
        JailCron.Runner keepCron = JailCron.runner;
        JailCron.runner = (t, input, cmd) -> answer(t, null, cmd);
        SitePhp.Settings keepSettings = SitePhp.settings;
        SitePhp.settings = new SitePhp.Settings() {
            @Override public String get(String k) { return settings.getOrDefault(k, ""); }
            @Override public void set(String k, String v) { settings.put(k, v); }
        };
        List<String> log = new ArrayList<>();
        // What the server's last check for patches found: none here, never this machine's own.
        Path keepWork = OsPatchSteps.workDir;
        OsPatchSteps.workDir = Files.createDirectories(root.resolve("freebsd-update"));
        try {
            System.out.println("\n== 5. Made ==");
            reset();
            String r = PhpJails.make("8.5", log::add);
            check("made: " + r, r == null);
            check("  base.txz extracted only after its hash was checked", index("/usr/bin/tar -xf") > index("/usr/bin/fetch -q -o " + root.resolve("work/base.txz"))
                    && log.stream().anyMatch(l -> l.contains("= the MANIFEST's")));
            check("  the hash from FreeBSD's signed list of the releases, for this machine; the unsigned one beside the download not even asked for",
                    log.stream().anyMatch(l -> l.contains("FreeBSD's signed package")) && asked.stream().noneMatch(a -> a.endsWith("/MANIFEST")));
            try (Stream<Path> s = Files.list(root.resolve("work"))) { check("  nothing of it left in the work folder", s.noneMatch(f -> f.getFileName().toString().startsWith("manifests-"))); }
            check("  patched with freebsd-update -b ... --currently-running 15.1-RELEASE; \"no updates\" is not an error",
                    askedStart("/usr/sbin/freebsd-update -b " + root.resolve("jails/php85") + " --currently-running 15.1-RELEASE --not-running-from-cron fetch"));
            check("  the configuration and its fstab written, its service at boot, started", Files.isRegularFile(root.resolve("conf/daemoxcp_php85.conf"))
                    && Files.isRegularFile(root.resolve("conf/daemoxcp_php85.fstab")) && asked.contains("/usr/sbin/sysrc daemoxcp_php_jails_enable=YES")
                    && Files.isExecutable(PhpJailsService.script) && running);
            check("  jail_enable and jail_list not touched", !askedStart("/usr/sbin/sysrc jail_"));
            check("  the catalogue fetched before asking which extensions exist", index("/usr/sbin/pkg -j daemoxcp_php85 update") >= 0
                    && index("/usr/sbin/pkg -j daemoxcp_php85 update") < index("/usr/sbin/pkg -j daemoxcp_php85 rquery"));
            check("  PHP and the host's extensions the version has: " + asked.stream().filter(a -> a.contains(" install -y")).findFirst().orElse(""),
                    asked.contains("/usr/sbin/pkg -j daemoxcp_php85 install -y php85 php85-mbstring"));
            check("  the example pool on 127.0.0.1:9000 removed", !Files.exists(root.resolve("jails/php85/usr/local/etc/php-fpm.d/www.conf")));
            check("  its cron as the panel keeps it from the start: the panel's system crontab, cron on, started",
                    Files.readString(root.resolve("jails/php85/etc/crontab")).equals(JailCron.SYSTEM_CRONTAB)
                            && asked.contains("/usr/sbin/sysrc -j daemoxcp_php85 cron_enable=YES") && asked.contains("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service cron start"));
            check("  php.ini the host's (the panel's and the owner's settings), the panel's isolation file", Files.readString(root.resolve("jails/php85/usr/local/etc/php.ini")).equals("memory_limit = 256M\n")
                    && Files.readString(root.resolve("jails/php85/usr/local/etc/php/" + PhpIsolation.FILE)).equals(PhpIsolation.text()));
            check("  modules compared with the host's", log.stream().anyMatch(l -> l.startsWith("every module of the server's PHP")));
            String modes = "";
            for (String f : List.of("etc/resolv.conf", "etc/rc.conf", "usr/local/etc/php.ini", "usr/local/etc/php/" + PhpIsolation.FILE))
                modes += f + " " + java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("jails/php85").resolve(f))) + "; ";
            check("  what the sites' PHP reads, rw-r--r-- though the panel's umask is 077 (resolv.conf: names; php.ini and the panel's file: PHP's"
                    + " command line): " + modes, !modes.contains("rw-------") && modes.split("rw-r--r--").length == 5);
            check("  made again: refused, nothing done", PhpJails.make("8.5", log::add) != null && PhpJails.present().equals(List.of("8.5")));

            reset();
            Files.deleteIfExists(root.resolve("host-php.ini"));
            PhpJails.make("8.5", log::add);
            String ini = Files.readString(root.resolve("jails/php85/usr/local/etc/php.ini"));
            check("  the server's PHP without a php.ini: the panel's own (256M, 64 MB uploads, the server's time zone), not PHP's production template",
                    ini.contains("memory_limit = 256M\n") && ini.contains("upload_max_filesize = 64M\n") && ini.contains("date.timezone = " + PhpJails.serverZone() + "\n")
                            && !ini.contains("session.save_path") && !ini.equals("; production\n"));
            check("  nothing PHP 8.4 deprecates: errors E_ALL & ~E_DEPRECATED without E_STRICT, no session.sid_length",
                    ini.contains("\nerror_reporting = E_ALL & ~E_DEPRECATED\n") && !ini.contains("E_STRICT") && !ini.contains("sid_length"));
            Files.writeString(root.resolve("host-php.ini"), "memory_limit = 256M\n");

            System.out.println("\n== 5b. No PHP on the server (stage 7) ==");
            reset();
            hostPhp = false;
            settings.put("php_default_version", "8.4");
            Files.writeString(Files.createDirectories(root.resolve("conf")).resolve("daemoxcp_php84.conf"), "daemoxcp_php84 {}\n");
            Files.createDirectories(root.resolve("jails/php84/usr/local/etc"));
            Files.writeString(root.resolve("jails/php84/usr/local/etc/php.ini"), "memory_limit = 1G\n");
            php84Running = true;
            r = PhpJails.make("8.5", log::add);
            check("the default version's jail as the reference (" + r + "): its extensions as far as 8.5 has them, its php.ini (the owner's settings)",
                    r == null && asked.contains("/usr/sbin/pkg -j daemoxcp_php85 install -y php85 php85-gd php85-mbstring")
                            && Files.readString(root.resolve("jails/php85/usr/local/etc/php.ini")).equals("memory_limit = 1G\n")
                            && log.stream().anyMatch(l -> l.equals("extensions and php.ini from PHP 8.4's jail")));
            reset();
            hostPhp = false;
            settings.put("php_default_version", "8.4");
            Files.writeString(Files.createDirectories(root.resolve("conf")).resolve("daemoxcp_php84.conf"), "daemoxcp_php84 {}\n");
            php84Running = false;
            r = PhpJails.make("8.5", log::add);
            String install = asked.stream().filter(a -> a.startsWith("/usr/sbin/pkg -j daemoxcp_php85 install -y")).findFirst().orElse("");
            check("the default jail not running, no other: the panel's own extensions and php.ini (" + r + "): " + install, r == null
                    && install.contains(" php85-mysqli") && install.contains(" php85-pdo_mysql") && install.contains(" php85-pecl-rdkafka")
                    && !install.contains("php85-opcache") && Files.readString(root.resolve("jails/php85/usr/local/etc/php.ini")).contains("memory_limit = 256M\n")
                    && log.stream().anyMatch(l -> l.equals("extensions and php.ini from the panel's own")));
            hostPhp = true;

            System.out.println("\n== 6. Undone at any step ==");
            for (String[] f : new String[][]{{"FreeBSD's signed list not downloaded", "/usr/sbin/pkg fetch"},
                    {"freebsd-update fetch failing", "/usr/sbin/freebsd-update"}, {"the jail not starting", "/usr/sbin/service jail onestart"},
                    {"PHP's packages failing", "/usr/sbin/pkg -j daemoxcp_php85 install"}}) {
                reset();
                failOn = f[1];
                r = PhpJails.make("8.5", log::add);
                check(f[0] + ": refused (" + r + "), nothing left: no dataset, no configuration, no folder",
                        r != null && asked.contains("/sbin/zfs destroy -r zroot/daemoxcp_php/php85") && !Files.exists(root.resolve("conf/daemoxcp_php85.conf"))
                                && !Files.exists(root.resolve("jails/php85")) && !running);
            }
            reset();
            stalls = 2;
            r = PhpJails.make("8.5", log::add);
            check("base.txz's download stalling twice: taken up where it stopped (fetch -r), whole, made (" + r + ")", r == null && stalls == 0
                    && asked.stream().filter(a -> a.startsWith("/usr/bin/fetch -r -q -o " + root.resolve("work/base.txz"))).count() == 2
                    && asked.stream().filter(a -> a.startsWith("/usr/bin/fetch -q -o " + root.resolve("work/base.txz"))).count() == 1);
            reset();
            stalls = 5;
            r = PhpJails.make("8.5", log::add);
            stalls = 0;
            check("stalling every time: three tries, then undone (" + r + ")", r != null && r.contains("base.txz was not downloaded")
                    && asked.stream().filter(a -> a.startsWith("/usr/bin/fetch") && a.endsWith("base.txz")).count() == 3
                    && asked.contains("/sbin/zfs destroy -r zroot/daemoxcp_php/php85") && !askedStart("/usr/bin/tar -xf"));
            reset();
            base = "a base someone changed".getBytes(StandardCharsets.UTF_8);
            r = PhpJails.make("8.5", log::add);
            base = "the base".getBytes(StandardCharsets.UTF_8);
            check("base.txz not the MANIFEST's: never extracted, undone (" + r + ")", r != null && !askedStart("/usr/bin/tar -xf") && asked.contains("/sbin/zfs destroy -r zroot/daemoxcp_php/php85"));
            reset();
            manifests.put("arm64-aarch64-15.1-RELEASE", "base.txz\t" + "8".repeat(64) + "\t1\tbase\n");
            r = PhpJails.make("8.5", log::add);
            check("base.txz and the MANIFEST beside it changed together, on the download server: the signed list tells (" + r + ")", r != null && !askedStart("/usr/bin/tar -xf")
                    && !Files.exists(root.resolve("jails/php85")));
            reset();
            manifests.remove("arm64-aarch64-15.1-RELEASE");
            r = PhpJails.make("8.5", log::add);
            check("a release the list does not have yet: the server's MANIFEST, and the log says so (" + r + ")", r == null
                    && log.stream().anyMatch(l -> l.contains("does not have this release yet")) && asked.stream().anyMatch(a -> a.endsWith("15.1-RELEASE/MANIFEST")));
            reset();
            manifests.clear();
            r = PhpJails.make("8.5", log::add);
            check("  a list with nothing in it is not that: refused (" + r + ")", r != null && !askedStart("/usr/bin/fetch"));
            reset();
            manifests = null;
            r = PhpJails.make("8.5", log::add);
            check("  nor one that pkg did not download (" + r + ")", r != null && !askedStart("/usr/bin/fetch"));
            reset();
            jailVersion = "15.1-RELEASE-p3";
            r = PhpJails.make("8.5", log::add);
            check("the jail's FreeBSD not the host's after the patch: undone (" + r + ")", r != null && r.contains("15.1-RELEASE-p3") && !Files.exists(root.resolve("jails/php85")));
            reset();
            jailVersion = "15.1-RELEASE-p8";
            r = PhpJails.make("8.5", log::add);
            check("the server behind FreeBSD's newest patches: the jail undone, and the reason says what to do", PhpJails.PATCHES_FIRST.equals(r)
                    && !Files.exists(root.resolve("jails/php85")) && !PhpJails.said(r).equals(r) && PhpJails.said("another").equals("another") && PhpJails.said(null) == null);
            reset();
            Files.writeString(OsPatchSteps.workDir.resolve("tag"), "freebsd-update|arm64|15.1-RELEASE|8|abc|1790000000\n");
            r = PhpJails.make("8.5", log::add);
            check("  known from the last check for patches: said before anything is made or downloaded", PhpJails.PATCHES_FIRST.equals(r)
                    && !askedStart("/sbin/zfs create") && !askedStart("/usr/bin/fetch"));
            check("  and the menu and the check of the installation know it", PhpJails.serverBehind());
            check("  not with the same patches, older ones or a new release only downloaded", !PhpJails.newerThanHost("15.1-RELEASE-p8", "15.1-RELEASE-p8")
                    && !PhpJails.newerThanHost("15.1-RELEASE-p8", "15.1-RELEASE") && !PhpJails.newerThanHost("15.1-RELEASE-p8", "15.2-RELEASE-p9")
                    && !PhpJails.newerThanHost("15.1-RELEASE-p8", "") && PhpJails.newerThanHost("15.1-RELEASE", "15.1-RELEASE-p1"));
            Files.delete(OsPatchSteps.workDir.resolve("tag"));
            check("  no look for patches yet: nothing to say", !PhpJails.serverBehind());
            reset();
            hostVersion = "15.1-STABLE";
            r = PhpJails.make("8.5", log::add);
            check("the host not on a release: refused before anything (" + r + ")", r != null && !askedStart("/sbin/zfs create"));
            reset();
            failOn = "/sbin/zfs list -H -o name /";
            r = PhpJails.make("8.5", log::add);
            check("/ not on ZFS: refused before anything (" + r + ")", r != null && r.contains("ZFS") && !askedStart("/sbin/zfs create"));

            System.out.println("\n== 7. Never destroyed under a mount ==");
            reset();
            failOn = "/usr/sbin/pkg -j daemoxcp_php85 install";
            mounted.add(root.resolve("jails/php85/home/panel/site1.example.net").toString());
            r = PhpJails.make("8.5", log::add);
            check("a failure with a site's folder mounted in the jail: the dataset NOT destroyed, and said (" + r + ")",
                    r != null && r.contains("not destroyed") && !askedStart("/sbin/zfs destroy"));

            System.out.println("\n== 7b. The making interrupted halfway (23/12/2026) ==");
            List<String> removed;
            Path mark = root.resolve("conf/daemoxcp_php85.making");
            reset();
            check("a making that ends well leaves no mark", PhpJails.make("8.5", log::add) == null && !Files.exists(mark) && PhpJails.present().equals(List.of("8.5")));
            // Stopped while the base was downloaded: the dataset and its folder, nothing else.
            reset();
            datasets.add("zroot/daemoxcp_php");
            datasets.add("zroot/daemoxcp_php/php85");
            Files.createDirectories(root.resolve("jails/php85"));
            Files.writeString(Files.createDirectories(mark.getParent()).resolve(mark.getFileName()), "");
            r = PhpJails.make("8.5", log::add);
            check("stopped while the base was downloaded: what it left removed, then made (" + r + ")", r == null && index("/sbin/zfs destroy -r zroot/daemoxcp_php/php85") >= 0
                    && index("/sbin/zfs destroy -r zroot/daemoxcp_php/php85") < index("/sbin/zfs create -o setuid=off zroot/daemoxcp_php/php85") && !Files.exists(mark));
            // The same left by a panel of before the mark.
            reset();
            datasets.add("zroot/daemoxcp_php");
            datasets.add("zroot/daemoxcp_php/php85");
            Files.createDirectories(root.resolve("jails/php85"));
            r = PhpJails.make("8.5", log::add);
            check("the same without a mark (a panel before 1.0.4): made (" + r + ")", r == null && askedStart("/sbin/zfs destroy -r zroot/daemoxcp_php/php85"));
            reset();
            datasets.add("zroot/daemoxcp_php");
            datasets.add("zroot/daemoxcp_php/php85");
            Files.createDirectories(root.resolve("jails/php85/usr/local/etc/php-fpm.d"));
            Files.writeString(root.resolve("jails/php85/usr/local/etc/php-fpm.d/site1_example_net.conf"), "[site1]\n");
            r = PhpJails.make("8.5", log::add);
            check("without a mark and with a site's PHP in it: left alone, said (" + r + ")", r != null && r.contains("left alone")
                    && !askedStart("/sbin/zfs destroy") && !askedStart("/sbin/zfs create") && !Files.exists(mark));
            // A mark beside a jail that serves a site (a program killed right after it wrote the mark): never removed.
            Files.createDirectories(root.resolve("conf"));
            Files.writeString(root.resolve("conf/daemoxcp_php85.conf"), PhpJails.jailConf("8.5"));
            Files.writeString(Files.createDirectories(mark.getParent()).resolve(mark.getFileName()), "");
            check("a mark on a jail with a site's PHP in it: the jail not touched, at the start (" + PhpJails.removeInterrupted(log::add) + ")",
                    !askedStart("/sbin/zfs destroy") && !Files.exists(mark) && PhpJails.present().equals(List.of("8.5")));
            Files.writeString(Files.createDirectories(mark.getParent()).resolve(mark.getFileName()), "");
            Files.delete(root.resolve("conf/daemoxcp_php85.conf"));
            r = PhpJails.make("8.5", log::add);
            check("  nor by a new making (" + r + ")", r != null && r.contains("left alone") && !askedStart("/sbin/zfs destroy") && !Files.exists(mark));
            // Stopped after its configuration was written, PHP not installed yet: until 23/12/2026 it counted as ready.
            reset();
            datasets.add("zroot/daemoxcp_php");
            datasets.add("zroot/daemoxcp_php/php85");
            Files.createDirectories(root.resolve("jails/php85"));
            Files.createDirectories(root.resolve("conf"));
            Files.writeString(root.resolve("conf/daemoxcp_php85.conf"), PhpJails.jailConf("8.5"));
            running = true;
            Files.writeString(Files.createDirectories(mark.getParent()).resolve(mark.getFileName()), "");
            check("stopped before PHP was in it: not one a site may use", PhpJails.present().isEmpty());
            r = PhpJails.make("8.5", log::add);
            check("  made again from the start (" + r + "), the jail of before stopped first", r == null && PhpJails.present().equals(List.of("8.5"))
                    && index("/usr/sbin/service jail onestop daemoxcp_php85") >= 0 && index("/usr/sbin/service jail onestop daemoxcp_php85") < index("/sbin/zfs destroy"));
            // The same left by a panel of before the mark: its configuration and FreeBSD's base, no PHP.
            reset();
            datasets.add("zroot/daemoxcp_php");
            datasets.add("zroot/daemoxcp_php/php85");
            Files.createDirectories(root.resolve("jails/php85/etc"));
            Files.createDirectories(root.resolve("conf"));
            Files.writeString(root.resolve("conf/daemoxcp_php85.conf"), PhpJails.jailConf("8.5"));
            running = true;
            check("stopped there by a panel before 1.0.4 (no mark): known as one without PHP", PhpJails.withoutPhp("8.5"));
            r = PhpJails.make("8.5", log::add);
            check("  made again (" + r + "), and then it has PHP", r == null && askedStart("/sbin/zfs destroy -r zroot/daemoxcp_php/php85")
                    && !PhpJails.withoutPhp("8.5") && !Files.exists(mark));
            // A dataset that is not mounted: its folder is empty, and nobody knows what it holds.
            for (boolean marked : new boolean[]{false, true}) {
                reset();
                datasets.add("zroot/daemoxcp_php");
                datasets.add("zroot/daemoxcp_php/php85");
                Files.createDirectories(root.resolve("jails/php85"));
                unmounted = true;
                if (marked) Files.writeString(Files.createDirectories(mark.getParent()).resolve(mark.getFileName()), "");
                r = PhpJails.make("8.5", log::add);
                removed = PhpJails.removeInterrupted(log::add);
                check("not mounted" + (marked ? ", with the mark" : "") + ": left alone, said what to do (" + r + "; at the start " + removed + ")", r != null
                        && r.contains("zfs mount") && !askedStart("/sbin/zfs destroy") && Files.exists(mark) == marked);
            }
            // At the panel's start, instead of at the next try.
            reset();
            datasets.add("zroot/daemoxcp_php/php85");
            Files.createDirectories(root.resolve("jails/php85"));
            Files.createDirectories(root.resolve("conf"));
            Files.writeString(root.resolve("conf/daemoxcp_php85.conf"), PhpJails.jailConf("8.5"));
            Files.writeString(Files.createDirectories(mark.getParent()).resolve(mark.getFileName()), "");
            removed = PhpJails.removeInterrupted(log::add);
            check("at the panel's start: removed (" + removed + "), nothing left", removed.equals(List.of("PHP 8.5: removed")) && !Files.exists(mark)
                    && !datasets.contains("zroot/daemoxcp_php/php85") && !Files.exists(root.resolve("conf/daemoxcp_php85.conf")));
            check("  no mark: nothing looked at", PhpJails.removeInterrupted(log::add).isEmpty());
            // One that cannot be removed now stays marked: never taken for a ready one.
            reset();
            datasets.add("zroot/daemoxcp_php/php85");
            Files.createDirectories(root.resolve("conf"));
            Files.writeString(root.resolve("conf/daemoxcp_php85.conf"), PhpJails.jailConf("8.5"));
            Files.writeString(Files.createDirectories(mark.getParent()).resolve(mark.getFileName()), "");
            failOn = "/sbin/zfs destroy";
            removed = PhpJails.removeInterrupted(log::add);
            check("not removable now: said (" + removed + "), still marked, still not one a site may use", removed.size() == 1 && removed.get(0).contains("NOT removed")
                    && Files.exists(mark) && PhpJails.present().isEmpty());
            failOn = null;
            // Being made by another program right now (the panel, while the terminal menu starts): left to it.
            Process other = holding(mark);
            try {
                asked.clear();
                removed = PhpJails.removeInterrupted(log::add);
                r = PhpJails.make("8.5", log::add);
                check("being made by another program: left to it (" + removed + "), and said to who asks for it (" + r + ")", removed.isEmpty()
                        && r != null && r.contains("being made right now") && !askedStart("/sbin/zfs") && Files.exists(mark));
            } finally {
                other.destroyForcibly().waitFor();
            }
            removed = PhpJails.removeInterrupted(log::add);
            check("  that program killed: its mark is nobody's, removed (" + removed + ")", removed.equals(List.of("PHP 8.5: removed")) && !Files.exists(mark));

            check("no mark to take: none is made", PhpJails.Mark.takeExisting(mark) == null && !Files.exists(mark));
            // Another program finishes jails one after the other: the mark of one just finished is never taken for an interrupted one.
            Process finishes = another(Finisher.class, mark);
            int taken = 0, gone = 0;
            try {
                for (long until = System.nanoTime() + 4_000_000_000L; System.nanoTime() < until; ) {
                    try (PhpJails.Mark m = PhpJails.Mark.takeExisting(mark)) {
                        if (m == null) continue;
                        taken++;
                        if (!Files.exists(mark)) gone++;
                    }
                }
            } finally {
                finishes.destroyForcibly().waitFor();
                Files.deleteIfExists(mark);
            }
            check("another program that finishes a jail meanwhile: of " + taken + " marks taken none was one it had removed (" + gone + ")", gone == 0);

            System.out.println("\n== 8. Removed ==");
            reset();
            PhpJails.make("8.5", log::add);
            asked.clear();
            check("the default version: refused", PhpJails.remove("8.5", "8.5", log::add) != null && !askedStart("/sbin/zfs destroy"));
            Files.writeString(root.resolve("jails/php85/usr/local/etc/php-fpm.d/site1_example_net.conf"), "[site1]\n");
            r = PhpJails.remove("8.5", "8.4", log::add);
            check("a site's pool in it: refused (" + r + ")", r != null && r.contains("site1_example_net") && !askedStart("/sbin/zfs destroy"));
            Files.deleteIfExists(root.resolve("jails/php85/usr/local/etc/php-fpm.d/site1_example_net.conf"));
            mounted.add(root.resolve("jails/php85/home/panel/site1.example.net").toString());
            r = PhpJails.remove("8.5", "8.4", log::add);
            check("a site's folder mounted in it: refused (" + r + ")", r != null && !askedStart("/sbin/zfs destroy"));
            mounted.clear();
            mounted.add(root.resolve("jails/php85/dev").toString());
            running = true;
            check("its console's log in its configuration, under the panel's folder for logs", Files.readString(root.resolve("conf/daemoxcp_php85.conf"))
                    .contains("exec.consolelog = \"" + root.resolve("log/jail_console_daemoxcp_php85.log") + "\";"));
            Files.writeString(root.resolve("log/jail_console_daemoxcp_php85.log"), "Starting jails\n");
            Files.writeString(root.resolve("log/jail_console_daemoxcp_php84.log"), "another jail's\n");
            r = PhpJails.remove("8.5", "8.4", log::add);
            check("with only its devfs: stopped, its service removed with the last jail, destroyed (" + r + ")", r == null && !running
                    && asked.contains("/usr/sbin/sysrc -x daemoxcp_php_jails_enable") && !Files.exists(PhpJailsService.script) && !askedStart("/usr/sbin/sysrc jail_") && asked.contains("/sbin/zfs destroy -r zroot/daemoxcp_php/php85")
                    && !Files.exists(root.resolve("conf/daemoxcp_php85.conf")) && PhpJails.present().isEmpty());
            check("  its console's log gone with it, another jail's left", !Files.exists(root.resolve("log/jail_console_daemoxcp_php85.log"))
                    && Files.exists(root.resolve("log/jail_console_daemoxcp_php84.log")));
            // A jail stopped right after network work (a release upgrade) stays dying a while, its dataset busy: measured.
            reset();
            PhpJails.make("8.5", log::add);
            dying = 3;
            asked.clear();
            r = PhpJails.remove("8.5", "8.4", log::add);
            int destroyAt = asked.indexOf("/sbin/zfs destroy -r zroot/daemoxcp_php/php85"), listAt = asked.indexOf("/usr/sbin/sysrc -x daemoxcp_php_jails_enable");
            check("dying a few seconds after its stop: waited out, then destroyed, and only then forgotten (" + r + ")", r == null && dying == 0
                    && asked.stream().filter(a -> a.equals("/usr/sbin/jls -d name")).count() >= 4 && destroyAt > asked.lastIndexOf("/usr/sbin/jls -d name")
                    && listAt > destroyAt && !Files.exists(root.resolve("conf/daemoxcp_php85.conf")));
            reset();
            PhpJails.make("8.5", log::add);
            dying = 1000;
            asked.clear();
            r = PhpJails.remove("8.5", "8.4", log::add);
            dying = 0;
            check("still dying after two minutes: said (" + r + "), nothing destroyed nor forgotten", r != null && r.contains("dying")
                    && !askedStart("/sbin/zfs destroy") && !askedStart("/usr/sbin/sysrc -x") && PhpJails.present().contains("8.5"));
            failOn = "/sbin/zfs destroy";
            r = PhpJails.remove("8.5", "8.4", log::add);
            failOn = null;
            check("its dataset not destroyed: the jail still the panel's, to be removed again (" + r + ")", r != null
                    && PhpJails.present().contains("8.5") && !askedStart("/usr/sbin/sysrc -x") && datasets.contains("zroot/daemoxcp_php/php85"));
            r = PhpJails.remove("8.5", "8.4", log::add);
            check("  removed again: gone (" + r + ")", r == null && PhpJails.present().isEmpty() && !datasets.contains("zroot/daemoxcp_php/php85"));
            check("a version with no jail: refused", PhpJails.remove("8.4", "8.5", log::add) != null);
            check("not a version: refused before anything", PhpJails.remove("../x", "8.5", log::add) != null && PhpJails.make("8.x", log::add) != null);

            System.out.println("\n== 8b. A jail made before the fix ==");
            Path old = Files.createDirectories(root.resolve("old-jail/etc"));
            Files.writeString(old.resolve("resolv.conf"), "nameserver 192.0.2.53\n");
            Files.writeString(old.resolve("rc.conf"), "x\n");
            Files.setPosixFilePermissions(old.resolve("resolv.conf"), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            Files.setPosixFilePermissions(old.resolve("rc.conf"), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            Files.createSymbolicLink(old.resolve("localtime"), Path.of("/usr/share/zoneinfo/UTC"));
            List<String> fixed = PhpJails.readable(root.resolve("old-jail"));
            check("its files the sites read made rw-r--r--, a link left alone: " + fixed, fixed.size() == 2
                    && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(old.resolve("resolv.conf"))).equals("rw-r--r--"));
            check("  the second time: nothing", PhpJails.readable(root.resolve("old-jail")).isEmpty());
            // 28/12/2026: on a server with repositories of its own the panel makes these before any package, under its 077.
            Path etc = root.resolve("old-jail/usr/local/etc");
            for (String f : List.of("pkg/repos", "php", "ssl")) Files.createDirectories(etc.resolve(f));
            for (String f : List.of("", "pkg", "pkg/repos", "php", "ssl"))
                Files.setPosixFilePermissions(etc.resolve(f), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            Files.writeString(etc.resolve("php.ini"), "x\n");
            Files.setPosixFilePermissions(etc.resolve("php.ini"), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            fixed = PhpJails.readable(root.resolve("old-jail"));
            check("the folders on the way to php.ini opened too (rwxr-xr-x), the others as they are: " + fixed, fixed.size() == 5
                    && List.of("", "pkg", "pkg/repos", "php").stream().allMatch(f -> rights(etc.resolve(f)).equals("rwxr-xr-x"))
                    && rights(etc.resolve("ssl")).equals("rwx------") && rights(etc.resolve("php.ini")).equals("rw-r--r--"));
            check("  the second time: nothing", PhpJails.readable(root.resolve("old-jail")).isEmpty());
            Files.move(etc.resolve("php"), root.resolve("elsewhere"));
            Files.setPosixFilePermissions(root.resolve("elsewhere"), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            Files.createSymbolicLink(etc.resolve("php"), root.resolve("elsewhere"));
            check("  a link in a folder's place: left alone, what it names too", PhpJails.readable(root.resolve("old-jail")).isEmpty()
                    && rights(root.resolve("elsewhere")).equals("rwx------"));
            // Every folder the panel makes in a jail by a name written in the source is one it opens.
            var made = new java.util.TreeSet<String>();
            for (String c : List.of("PhpJails", "SitePhp", "JailCron", "JailUpdates")) {
                var m = java.util.regex.Pattern.compile("createDirectories\\((?:p|jail|root|PhpJails\\.path\\([^)]*\\))\\.resolve\\(\"([^\"]+)\"")
                        .matcher(Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/" + c + ".java")));
                while (m.find()) made.add(m.group(1));
            }
            check("each folder the panel makes in a jail is one it opens to the sites' users: " + made,
                    made.contains("usr/local/etc/pkg/repos") && PhpJails.PASSABLE.containsAll(made));

            System.out.println("\n== 8c. The service that starts them with the server ==");
            reset();
            Files.deleteIfExists(PhpJailsService.script);
            PhpJailsService.migrate();
            check("no PHP jail: no service, nothing asked", asked.isEmpty() && !Files.exists(PhpJailsService.script));
            PhpJails.make("8.5", log::add);
            Files.delete(PhpJailsService.script);
            // A server of before 28/12/2026: the panel's jails in jail_list, alone.
            jailList = "daemoxcp_php84 daemoxcp_php85";
            asked.clear();
            PhpJailsService.migrate();
            check("a server of before, only the PHP jails in the list: the service, then jail_enable and jail_list out of rc.conf, the switch first: " + sysrc(),
                    Files.isExecutable(PhpJailsService.script) && sysrc().equals(List.of("daemoxcp_php_jails_enable=YES", "-n jail_list", "-x jail_enable", "-x jail_list")));
            Files.delete(PhpJailsService.script);
            asked.clear();
            outAlready = "/usr/sbin/sysrc -x jail_enable";
            PhpJailsService.migrate();
            outAlready = null;
            check("cut between the two at an earlier start, or no such line: the list goes all the same: " + sysrc(), sysrc().contains("-x jail_list"));
            jailList = "web daemoxcp_php84 daemoxcp_php85 db";
            Files.delete(PhpJailsService.script);
            asked.clear();
            PhpJailsService.migrate();
            check("with other jails in the list: only those stay, in their order, jail_enable as it is: " + sysrc(),
                    sysrc().equals(List.of("daemoxcp_php_jails_enable=YES", "-n jail_list", "jail_list=web db")));
            for (String theirs : List.of("", "web db", "daemoxcp_phpfoo")) {
                jailList = theirs;
                asked.clear();
                PhpJailsService.migrate();
                check("done already, jail_list \"" + theirs + "\": nothing changed, and a service turned off by hand stays off", sysrc().equals(List.of("-n jail_list")));
            }
            failOn = "/usr/sbin/sysrc daemoxcp_php_jails_enable";
            jailList = "daemoxcp_php85";
            Files.delete(PhpJailsService.script);
            asked.clear();
            PhpJailsService.migrate();
            failOn = null;
            check("rc.conf refusing the service: the list stays, so that the jails start as before", sysrc().equals(List.of("daemoxcp_php_jails_enable=YES")));
            check("  and no service is there turned off, which would look like somebody's choice", !Files.exists(PhpJailsService.script));
            // The program of 1.0.6 that runs the update takes a new service for a fault: it waits for the update's end.
            var asIs = PhpJailsService.underWay;
            var pace = PhpJailsService.every;
            var update = new java.util.concurrent.atomic.AtomicBoolean(true);
            PhpJailsService.underWay = update::get;
            PhpJailsService.every = Duration.ofMillis(50);
            asked.clear();
            PhpJailsService.atStart();
            Thread.sleep(400);
            check("while an update runs: no service made, rc.conf not touched", asked.isEmpty() && !Files.exists(PhpJailsService.script));
            update.set(false);
            for (int i = 0; i < 100 && !sysrc().contains("-x jail_list"); i++) Thread.sleep(50);
            check("  the update over: the service, then jail_enable and jail_list out of rc.conf: " + sysrc(), Files.isExecutable(PhpJailsService.script)
                    && sysrc().equals(List.of("daemoxcp_php_jails_enable=YES", "-n jail_list", "-x jail_enable", "-x jail_list")));
            update.set(true);
            asked.clear();
            PhpJailsService.atStart();
            check("  a service that is there already is looked at at once, update or not", sysrc().contains("-n jail_list"));
            Files.delete(PhpJailsService.script);
            update.set(false);
            asked.clear();
            PhpJailsService.atStart();
            check("  and with no update under way it is made at once", Files.isExecutable(PhpJailsService.script) && sysrc().contains("daemoxcp_php_jails_enable=YES"));
            PhpJailsService.underWay = asIs;
            PhpJailsService.every = pace;
            jailList = "";
            PhpJailsService.migrate();
            Shell.Result sh = Shell.run(Duration.ofSeconds(10), "/bin/sh", "-n", PhpJailsService.script.toString());
            check("the script: sh reads it (" + sh.outputTrim() + "), every jail by name through FreeBSD's own service", sh.success()
                    && Files.readString(PhpJailsService.script).contains("/usr/sbin/service jail onestart \"$j\"") && !Files.readString(PhpJailsService.script).contains("@"));

            System.out.println("\n== 9. At start ==");
            reset();
            asked.clear();
            var keepUp = PhpJails.sinceBoot;
            PhpJails.sinceBoot = () -> Duration.ofHours(1);
            PhpJails.ensureAtBoot();
            check("no jail of the panel's: nothing asked, no thread", asked.isEmpty());
            // A jail made before 30/11's fix: a site's folder in its fstab, the folders on the way root's alone (made under
            // the panel's umask 077, which this JVM has).
            Path hostSide = root.resolve("hostside");
            Path folder = Files.createDirectories(hostSide.resolve("home/panel/a.example.net"));
            for (Path d : List.of(hostSide, hostSide.resolve("home"), hostSide.resolve("home/panel")))
                Files.setPosixFilePermissions(d, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            Path jailSide = PhpJails.path("8.5").resolve(folder.toString().substring(1));
            Files.createDirectories(jailSide);
            Files.createDirectories(Path.of(PhpJails.confDir));
            Files.writeString(PhpJails.conf("8.5"), "daemoxcp_php85 {}\n");
            Files.writeString(PhpJails.fstab("8.5"), folder + " " + PhpJails.path("8.5") + folder + " nullfs rw 0 0\n");
            String before = java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(jailSide.getParent()));
            PhpJails.ensureAtBoot();
            check("a jail made before the fix: at start the folders on the way to a site's folder as the host's (" + before + " -> "
                    + java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(jailSide.getParent())) + ")",
                    before.equals("rwx------") && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(jailSide.getParent())).equals("rwxr-xr-x")
                            && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(jailSide.getParent().getParent())).equals("rwxr-xr-x"));
            // Its thread ends with these paths: until 28/12/2026 it went on after the real ones were back, and left the
            // service of this test's folder in the server's rc.d.
            for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("php-jails-at-start")) t.join(30_000);
            PhpJails.sinceBoot = keepUp;
            check("  its thread is over, and the service is in the test's folder", Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.getName().equals("php-jails-at-start"))
                    && Files.isExecutable(PhpJailsService.script));
            Files.walk(hostSide).sorted(Comparator.reverseOrder()).forEach(q -> q.toFile().delete());
        } finally {
            PhpJailsService.script = keepScript;
            PhpJailsService.jailConf = keepJailConf;
            PhpJails.runner = keep;
            OsPatchSteps.workDir = keepWork;
            PhpJails.pause = keepPause;
            JailCron.runner = keepCron;
            SitePhp.settings = keepSettings;
            unpin(root);
            try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }

        System.out.println("\n== 10. In the sources ==");
        String gate = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/RootGate.java"));
        check("the root part takes a PHP version only with its shape", gate.contains("Map.entry(\"phpVersion\", shape(\"[0-9]\\\\.[0-9]{1,2}\"))"));
        String versions = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/php/PhpVersions.java"));
        check("the making waits for the package turn and makes the restart wait", versions.contains("PackageQueue.take(") && versions.contains("PackageQueue.start(")
                && versions.contains("RunningWork.watch(() -> KafkaJob.firstRunning(jobs.values()))"));
        String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        check("every start checks the jails", start.contains("PhpJails.ensureAtBoot();"));

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
