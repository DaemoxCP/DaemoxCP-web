package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * A site's PHP version (PHP-JAILS.md stage 2, 30/11/2026): where its PHP runs, and the move from one place to another.
 *
 * <p>A site's choice is "default" (the default version, whatever it is: "Default (PHP 8.4)"), a version ("8.5"), or,
 * until the sites of before have moved (stage 3) and while the host still has PHP (stage 7), "host": the host's PHP-FPM
 * as before. Where its PHP runs now is what nginx's configuration says, the socket it sends PHP to: the host's
 * {@code /var/run/php-fpm-<user>.sock}, or a jail's {@code <jail>/var/run/php-fpm-<user>.sock}.
 *
 * <p>In a jail the site has: its user with the host's UID and GID (the same files, the same owner); its public_html, tmp
 * and site_logs, each mounted by nullfs at the same path, nosuid (lines of the jail's fstab, so they are there after a
 * restart; only its own: the other sites are not in that jail), never the rest of its folder (SITE-JAIL-BOUNDARY.md
 * stage 2: until then its whole folder, logs/ and ssl/ included, where root works); its pool, the same as on the host;
 * MySQL's socket folder, read-only (MysqlSocket).
 *
 * <p>A move: the new place's pool first (user, folder, pool, PHP-FPM tested and reloaded, its socket waited for), then
 * nginx pointed at it and tested with nginx -t, then reloaded; only then the old place's pool, mount and user removed. A
 * failure before nginx's reload undoes what the move did: the site's PHP stays where it was.
 */
public final class SitePhp {

    private static final Logger LOGGER = Logger.getLogger(SitePhp.class.getName());

    private SitePhp() {}

    /** The site's choice in the panel's settings: "site_php_<domain>". */
    static final String KEY = "site_php_";

    /** The settings, the commands, a socket's readiness: tests replace them. */
    interface Settings { String get(String key); void set(String key, String value); }
    static Settings settings = new Settings() {
        @Override public String get(String key) { return org.daemoxcp.web.Main.dbManager == null ? "" : org.daemoxcp.web.Main.dbManager.setting(key, ""); }
        @Override public void set(String key, String value) { if (org.daemoxcp.web.Main.dbManager != null) org.daemoxcp.web.Main.dbManager.saveSetting(key, value); }
    };
    static PhpJails.Runner runner = (t, env, cmd) -> env == null ? Shell.run(t, cmd) : Shell.runWithEnvironment(t, env, cmd);
    static Predicate<String> socketReady = p -> MysqlSocket.isSocket(Path.of(p));
    /** A new pool's socket: PHP-FPM's reload lets the requests in flight end first, up to 10 s (PhpFpmGraceful). */
    static Duration socketWait = Duration.ofSeconds(30);

    static Shell.Result run(Duration t, String... cmd) { return runner.run(t, null, cmd); }

    // ---------- choices ----------

    /** A choice the panel accepts: "host", "default", or a version. Pure. */
    public static boolean validChoice(String c) {
        return c != null && (c.equals("host") || c.equals("default") || PhpJails.pkgName(c) != null);
    }

    /** The site's choice; "host" when it has none (a site of before stage 3). */
    public static String choice(String domain) {
        String c = settings.get(KEY + domain);
        return validChoice(c) ? c : "host";
    }

    /** The version a choice means now: "" for the host's PHP. */
    public static String effective(String choice) {
        if (choice.equals("host")) return "";
        if (choice.equals("default")) return PhpJails.defaultVersion();
        return choice;
    }

    /** nginx's socket for a site's user in a place ("" the host). */
    static String socket(String version, String user) {
        return version.isEmpty() ? SiteUser.socketOf(user) : PhpJails.path(version) + "/var/run/php-fpm-" + user + ".sock";
    }

    /** Where the site's PHP runs now, from its nginx configuration: "" the host, a version, or null (no PHP, or unknown). */
    public static String placement(String domain) {
        Optional<SiteUser.User> u = SiteUser.siteUserOf(domain);
        if (u.isEmpty()) return null;
        String s;
        try {
            s = SiteUser.socketInConf(FileText.read(SiteUser.vhosts.resolve(domain + ".conf")));
        } catch (IOException e) {
            return null;
        }
        if (s == null) return null;
        // The site's own socket on the host, or the shared one a new site's configuration is born with: the host's PHP.
        if (s.equals(SiteUser.socketOf(u.get().name())) || s.equals(SiteUser.SHARED_SOCKET)) return "";
        String root = PhpJails.jailsRoot + "/";
        if (s.startsWith(root) && s.endsWith("/var/run/php-fpm-" + u.get().name() + ".sock")) {
            String v = PhpJails.version(s.substring(root.length(), s.indexOf('/', root.length())));
            return v;
        }
        return null;
    }

    // ---------- the jail's side ----------

    // A jail's files are read and written from the host without ever following a link the jail could have put there
    // (JailFiles), and the jail's own users and rc.conf are changed inside the jail (jexec pw, sysrc -j): until 01/12/2026
    // the pool's fixed temporary name, "sysrc -f <jail>/etc/rc.conf" and "pw -R <jail>" would have followed one onto the
    // host's files.

    /** The jail's /etc/passwd line of a user: "name:*:uid:gid:..." or null. */
    static String jailUser(String version, String name) {
        try {
            for (String l : JailFiles.read(PhpJails.path(version), PhpJails.path(version).resolve("etc/passwd")).split("\n"))
                if (l.startsWith(name + ":")) return l;
        } catch (IOException e) {
            return null;
        }
        return null;
    }

    /**
     * The fstab lines of a site's folders in a jail: public_html, tmp and site_logs read-write, mysql_tls read-only (its
     * MySQL accounts' certificates, MYSQL-ACCOUNT-CERTS.md stage 3), each on its own, nosuid. Pure.
     */
    static List<String> fstabLines(String version, Path folder) {
        List<String> out = new ArrayList<>();
        for (String sub : SiteUser.IN_JAIL_ALL) out.add(fstabLine(version, folder, sub));
        return out;
    }

    /** The fstab line of one of a site's folders in a jail. Pure. */
    static String fstabLine(String version, Path folder, String sub) {
        Path f = folder.resolve(sub);
        return f + " " + PhpJails.path(version) + f + " nullfs " + mountOptions(sub) + " 0 0";
    }

    /** How one of a site's folders is mounted in its jail: never set-user programs, read-only where the site only reads. Pure. */
    static String mountOptions(String sub) {
        return SiteUser.IN_JAIL_READ_ONLY.contains(sub) ? "ro,nosuid" : "rw,nosuid";
    }

    /** The options mount(8) is given for it: those of its fstab line, rw being mount's default. Pure. */
    static String mountFlags(String sub) {
        return SiteUser.IN_JAIL_READ_ONLY.contains(sub) ? "ro,nosuid" : "nosuid";
    }

    /**
     * The fstab line of before (until stage 2 of SITE-JAIL-BOUNDARY.md, security review of 01/12/2026, F16, F21, F46,
     * F55): the site's whole folder, logs/ and ssl/ with it, read-write in the jail, whose root may write anything there.
     * Pure.
     */
    static String legacyLine(String version, Path folder) {
        return folder + " " + PhpJails.path(version) + folder + " nullfs rw 0 0";
    }

    /** Where a host folder is in a jail. Pure. */
    static Path inJail(String version, Path hostFolder) {
        return PhpJails.path(version).resolve(hostFolder.toString().substring(1));
    }

    /** Whether the site's whole folder is in the jail, mounted or in its fstab (as before SITE-JAIL-BOUNDARY.md stage 2). */
    static boolean legacyThere(String version, Path folder) throws IOException {
        Path f = PhpJails.fstab(version);
        return mounted(inJail(version, folder).toString())
                || Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) && FileText.lines(f).contains(legacyLine(version, folder));
    }

    /**
     * The site's whole folder out of the jail, if it is there (mounted, or in the fstab): unmounted and its line removed.
     * True when there was something to do. Busy, with the jail's PHP-FPM held (a request it holds half way keeps the
     * folder open), it is tried again after letting PHP-FPM go a moment, five times in all; then, or with nothing held,
     * the jail's PHP-FPM is stopped (let go first: never stopped while held), and at last the unmount forced.
     */
    static boolean legacyOut(String version, Path folder, PhpJails.Log log, Held held) throws IOException {
        String line = legacyLine(version, folder);
        Path f = PhpJails.fstab(version);
        boolean inFstab = Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) && FileText.lines(f).contains(line);
        String at = inJail(version, folder).toString();
        boolean isMounted = mounted(at);
        if (!inFstab && !isMounted) return false;
        log.line("the site's whole folder taken out of PHP " + version + "'s jail: only public_html, tmp and site_logs go in (SITE-JAIL-BOUNDARY.md)");
        if (isMounted && !unmountHeld(at, held, log)) {
            held.close();
            step(log, Duration.ofMinutes(1), "/usr/sbin/jexec", PhpJails.jailName(version), "/usr/sbin/service", "php_fpm", "stop");
            if (!step(log, Duration.ofSeconds(30), "/sbin/umount", at) && !step(log, Duration.ofSeconds(30), "/sbin/umount", "-f", at))
                throw new IOException("the site's whole folder could not be unmounted from PHP " + version + "'s jail");
        }
        if (inFstab) fstab(version, line, false);
        return true;
    }

    /** How long PHP-FPM is let go between two tries of a busy unmount. */
    static Duration busyPause = Duration.ofMillis(300);

    /** The unmount, tried again (five times in all) while what keeps it busy is a request the hold holds. */
    static boolean unmountHeld(String at, Held held, PhpJails.Log log) {
        for (int i = 1; ; i++) {
            if (step(log, Duration.ofSeconds(30), "/sbin/umount", at)) return true;
            if (!held.holding() || i == 5) return false;
            held.close();
            try {
                Thread.sleep(busyPause.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            held.hold();
        }
    }

    /**
     * A jail's PHP-FPM held still while a site's mounts change under it: its master stopped first (SIGSTOP), so that it
     * forks no worker in between (the pools are ondemand), then the workers it has. The requests that arrive meanwhile
     * wait in their pool's socket and are answered once it is let go (SIGCONT, close), instead of finding no file.
     * Measured on the VM on 12/12/2026: half a second without a site's public_html gave 15 requests of 80 a 404 ("File
     * not found."); held, all 80 were answered, the slowest in 0.51 s. Only the jail's processes (ps -J), each by its PID.
     * A panel that stops while holding it: the next start lets it go (letGoHeld, PhpJails.ensureAtBoot).
     */
    static final class Held implements AutoCloseable {
        private final String jailName;
        private final PhpJails.Log log;
        private List<String> pids = List.of();

        Held(String jailName, PhpJails.Log log) {
            this.jailName = jailName;
            this.log = log;
        }

        /** Nothing to hold: a site that was not mounted whole. */
        static Held none() {
            return new Held(null, l -> { });
        }

        /** Holds it, if it runs and is not held yet. */
        Held hold() {
            if (jailName == null || !pids.isEmpty()) return this;
            List<String> masters = fpmPids(jailPs(jailName, "ppid"), null);
            if (masters.isEmpty()) return this;
            signal("-STOP", masters);
            // Once the masters are still, their workers: one forked meanwhile is among them.
            List<String> workers = fpmPids(jailPs(jailName, "ppid"), masters);
            if (!workers.isEmpty()) signal("-STOP", workers);
            List<String> all = new ArrayList<>(masters);
            all.addAll(workers);
            pids = all;
            log.line("PHP-FPM held still in the jail (" + String.join(" ", pids) + "): the requests wait for the mounts");
            return this;
        }

        boolean holding() {
            return !pids.isEmpty();
        }

        /** Lets it go; nothing when it is not held. */
        @Override
        public void close() {
            if (pids.isEmpty()) return;
            signal("-CONT", pids);
            log.line("PHP-FPM let go in the jail (" + String.join(" ", pids) + ")");
            pids = List.of();
        }
    }

    /** The jail's processes, ps -J, one -o per column (FreeBSD): PID, the column asked, command. Empty if it does not run. */
    static String jailPs(String jailName, String column) {
        Shell.Result r = run(Duration.ofSeconds(10), "/bin/ps", "-J", jailName, "-o", "pid=", "-o", column + "=", "-o", "comm=");
        return r.success() ? r.output() : "";
    }

    /**
     * From the jail's "PID PPID command" lines: with parents null, PHP-FPM's masters (a php-fpm whose parent is no
     * php-fpm); else the php-fpm children of those parents. Pure.
     */
    static List<String> fpmPids(String ps, List<String> parents) {
        List<String[]> fpm = new ArrayList<>();
        for (String l : ps.split("\n")) {
            String[] x = l.trim().split("\\s+");
            if (x.length == 3 && x[0].matches("[0-9]{1,10}") && x[1].matches("[0-9]{1,10}") && x[2].equals("php-fpm")) fpm.add(x);
        }
        List<String> all = fpm.stream().map(x -> x[0]).toList(), out = new ArrayList<>();
        for (String[] x : fpm)
            if (parents == null ? !all.contains(x[1]) : parents.contains(x[1])) out.add(x[0]);
        return out;
    }

    /** From the jail's "PID state command" lines: the php-fpm processes stopped (state T). Pure. */
    static List<String> stoppedFpm(String ps) {
        List<String> out = new ArrayList<>();
        for (String l : ps.split("\n")) {
            String[] x = l.trim().split("\\s+");
            if (x.length == 3 && x[0].matches("[0-9]{1,10}") && x[1].startsWith("T") && x[2].equals("php-fpm")) out.add(x[0]);
        }
        return out;
    }

    static void signal(String signal, List<String> pids) {
        List<String> cmd = new ArrayList<>(List.of("/bin/kill", signal));
        cmd.addAll(pids);
        run(Duration.ofSeconds(10), cmd.toArray(String[]::new));
    }

    /**
     * At start: a jail's PHP-FPM left still by a panel that stopped while it held it, let go. The PIDs let go (none
     * almost always).
     */
    static List<String> letGoHeld(String version) {
        List<String> stopped = stoppedFpm(jailPs(PhpJails.jailName(version), "state"));
        if (!stopped.isEmpty()) signal("-CONT", stopped);
        return stopped;
    }

    /**
     * In the jail, the site's logs/ (its own, in the jail's file system, root and the site's group, rwxr-x---) with the two
     * links into site_logs/, so that a job or a pool written with the old path keeps writing in the jail too. Made inside
     * the site's folder in the jail through descriptors (its folders on the way are pinned, PhpJails.mountPoint); what
     * the jail's root put there instead is left as it is and said: nobody but the jail's own processes uses it.
     */
    static void jailLogLinks(String version, Path folder, int gid, PhpJails.Log log) {
        Path jail = PhpJails.path(version);
        try (NativeFiles.Fd site = NativeFiles.openTrusted(jail.toRealPath().resolve(folder.toString().substring(1)))) {
            byte[] logs = "logs".getBytes(StandardCharsets.UTF_8);
            boolean made = site.makeFolder(logs, 0750);
            try (NativeFiles.Fd e = site.entry(logs)) {
                NativeFiles.Stat st = e == null ? null : e.stat();
                if (st == null || !st.folder()) {
                    log.line("in PHP " + version + "'s jail, " + folder + "/logs is not a folder: its links not made");
                    return;
                }
                if (made || st.uid() != 0 || st.gid() != gid || st.permissions() != 0750) {
                    e.chown(0, gid);
                    e.chmod(0750);
                }
                try (NativeFiles.Fd in = e.openFolder()) {
                    for (String name : SiteUser.SITE_LOG_NAMES) {
                        byte[] n = name.getBytes(StandardCharsets.UTF_8), want = SiteUser.LOG_LINKS.get(name).getBytes(StandardCharsets.UTF_8);
                        if (in.makeLink(n, want)) continue;
                        if (!java.util.Arrays.equals(in.linkText(n), want))
                            log.line("in PHP " + version + "'s jail, " + folder + "/logs/" + name + " is something else: left as it is");
                    }
                }
            }
        } catch (NativeFiles.Failure | IOException e) {
            log.line("in PHP " + version + "'s jail, the links of " + folder + "/logs not made: " + e.getMessage());
        }
    }

    /** True when the path is a mount point now. */
    static boolean mounted(String path) {
        for (String l : run(Duration.ofSeconds(10), "/sbin/mount", "-p").output().split("\n")) {
            String[] f = l.trim().split("\\s+");
            if (f.length >= 2 && f[1].equals(path)) return true;
        }
        return false;
    }

    /** A line added to, or removed from, the jail's fstab; true if the file changed. */
    static boolean fstab(String version, String line, boolean add) throws IOException {
        Path f = PhpJails.fstab(version);
        List<String> lines = new ArrayList<>(Files.isRegularFile(f) ? FileText.lines(f) : List.of());
        boolean has = lines.contains(line);
        if (add == has) return false;
        if (add) lines.add(line); else lines.remove(line);
        AtomicReplace.textKeepingRights(f, String.join("\n", lines) + "\n", "rw-r--r--");
        return true;
    }

    /** MySQL's socket folder in the jail, read-only, and PHP's default socket there. */
    static void mysqlInJail(String version, PhpJails.Log log) throws IOException {
        String dir = MysqlSocket.folder();
        Path at = PhpJails.path(version).resolve(dir.substring(1));
        PhpJails.mountPoint(PhpJails.path(version), Path.of(dir));
        if (fstab(version, dir + " " + at + " nullfs ro 0 0", true)) log.line("MySQL's socket folder in PHP " + version + "'s fstab");
        if (!mounted(at.toString()) && !step(log, Duration.ofSeconds(30), "/sbin/mount", "-t", "nullfs", "-o", "ro", dir, at.toString()))
            throw new IOException("MySQL's socket folder not mounted in PHP " + version + "'s jail");
        Path ini = PhpJails.path(version).resolve("usr/local/etc/php/zz-daemoxcp-mysql.ini");
        String text = "; Written by DaemoxCP Web: MySQL's socket, mounted read-only from the host (PHP-JAILS.md).\n"
                + "mysqli.default_socket = " + MysqlSocket.socket() + "\npdo_mysql.default_socket = " + MysqlSocket.socket() + "\n";
        // Read by the sites' PHP, as its user: rw-r--r--, whatever the panel's umask (077) made it.
        Path jail = PhpJails.path(version);
        if (!JailFiles.isFile(jail, ini) || !JailFiles.read(jail, ini).equals(text)) JailFiles.replace(jail, ini, text, "rw-r--r--");
        PhpJails.readable(jail);
    }

    /**
     * MySQL just installed (the console's step, PHP-JAILS.md stage 7): its socket moved to its own folder now, so that
     * MySQL restarts at its installation and not when the first site goes into a jail, and the folder mounted in every
     * jail that already holds sites. null when done (or no MySQL here), otherwise why not.
     */
    public static synchronized String mysqlToJails(PhpJails.Log log) {
        if (!MysqlSocket.installed()) return null;
        List<String> versions = SitesToJails.versionsWithSites();
        String m = MysqlSocket.ensure(log);
        if (m != null) return "MySQL's socket: " + m;
        List<String> not = new ArrayList<>();
        for (String v : versions) {
            try {
                mysqlInJail(v, log);
            } catch (IOException e) {
                not.add("PHP " + v + " (" + e.getMessage() + ")");
            }
        }
        return not.isEmpty() ? null : "MySQL's socket not in the jails of " + String.join(", ", not);
    }

    static boolean step(PhpJails.Log log, Duration t, String... cmd) {
        log.line("$ " + String.join(" ", cmd));
        Shell.Result r = run(t, cmd);
        if (!r.outputTrim().isEmpty()) log.line(r.outputTrim());
        return r.success();
    }

    /** nginx's graceful reload (VirtualHost's nginx, the one place that runs it), said in the console. */
    static boolean nginxReload(PhpJails.Log log) {
        log.line("$ /usr/sbin/service nginx reload");
        VirtualHost.Outcome r = VirtualHost.nginx.reload();
        if (r.output() != null && !r.output().isBlank()) log.line(r.output().strip());
        return r.ok();
    }

    static boolean waitSocket(String path) {
        long until = System.nanoTime() + socketWait.toNanos();
        while (System.nanoTime() < until) {
            if (socketReady.test(path)) return true;
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return socketReady.test(path);
    }

    /** What a placement in a jail added, to be undone if the move does not finish. */
    record Added(boolean user, boolean fstab, boolean mount, boolean pool, String poolBefore) {}

    /**
     * The site's pool in the version's jail, with everything it needs; null when the socket answers, otherwise why not,
     * and what was added is undone.
     */
    static String poolInJail(String version, String domain, SiteUser.User u, PhpJails.Log log) {
        String why = poolInJailSteps(version, domain, u, log);
        if (why != null) fpmBackUp(version, log);
        return why;
    }

    /**
     * After a move into a jail that failed: the jail's PHP-FPM started again if it still has pools and is not running
     * (taking a site's whole folder out may have stopped it, and the undo may leave it so), never left down for the
     * jail's other sites.
     */
    static void fpmBackUp(String version, PhpJails.Log log) {
        String jailName = PhpJails.jailName(version);
        if (PhpJails.pools(version).isEmpty()) return;
        if (run(Duration.ofSeconds(15), "/usr/sbin/jexec", jailName, "/usr/sbin/service", "php_fpm", "status").success()) return;
        step(log, Duration.ofMinutes(1), "/usr/sbin/jexec", jailName, "/usr/sbin/service", "php_fpm", "start");
    }

    private static String poolInJailSteps(String version, String domain, SiteUser.User u, PhpJails.Log log) {
        Path jail = PhpJails.path(version);
        Path folder = SiteUser.sites.resolve(domain);
        boolean userAdded = false, fstabAdded = false, mountAdded = false;
        String poolBefore = null;
        // Whether the pool was written here (not read from the disk afterwards: there a link could answer for it).
        boolean poolWritten = false;
        Path pool = jail.resolve("usr/local/etc/php-fpm.d/" + u.name() + ".conf");
        String jailName = PhpJails.jailName(version);
        try {
            if (MysqlSocket.installed()) mysqlInJail(version, log);
            String line = jailUser(version, u.name());
            if (line != null && !line.matches(java.util.regex.Pattern.quote(u.name()) + ":[^:]*:" + u.uid() + ":" + u.gid() + ":.*"))
                return "the user " + u.name() + " is in PHP " + version + "'s jail with another UID or GID: left alone";
            if (line == null) {
                Path group = jail.resolve("etc/group");
                boolean groupThere = JailFiles.read(jail, group).lines().anyMatch(g -> g.startsWith(u.name() + ":"));
                if (!groupThere && !step(log, Duration.ofSeconds(30), "/usr/sbin/jexec", jailName, "/usr/sbin/pw", "groupadd", u.name(), "-g", String.valueOf(u.gid())))
                    return "the site's group not made in the jail";
                if (!step(log, Duration.ofSeconds(30), "/usr/sbin/jexec", jailName, "/usr/sbin/pw", "useradd", u.name(), "-u", String.valueOf(u.uid()),
                        "-g", String.valueOf(u.gid()), "-d", folder.toString(), "-s", "/usr/sbin/nologin", "-c", SiteUser.COMMENT + domain, "-w", "no"))
                    return "the site's user not made in the jail";
                userAdded = true;
            }
            // The whole folder of before out (SITE-JAIL-BOUNDARY.md stage 2), then the site's folder root:www 751 (the
            // jail's copy of it takes its owner and rights: a new site's is root's alone until now), what only root writes
            // cleaned of what the jail's root could have left there meanwhile, and the site's tmp/ and own logs' folder
            // made before they are mounted (a new site has neither yet).
            // A site mounted whole: the jail's PHP-FPM held still from its unmount to its three mounts (Held), and let
            // go before anything is undone (undoing tells PHP-FPM to reload or stop, which a held PHP-FPM never does).
            String notMounted = null;
            try (Held held = legacyThere(version, folder) ? new Held(jailName, log).hold() : Held.none()) {
                legacyOut(version, folder, log, held);
                List<String> ready = new ArrayList<>(SiteUser.siteEntry(folder));
                ready.addAll(SiteUser.guard(domain));
                ready.addAll(SiteUser.siteTmp(u.name(), folder));
                ready.addAll(SiteUser.siteLogs(u.name(), folder));
                ready.addAll(mysqlTlsFolder(domain, u));
                if (!ready.isEmpty()) log.line("the site's folders: " + String.join("; ", ready));
                for (String sub : SiteUser.IN_JAIL_ALL)
                    if (notMounted == null && !Files.isDirectory(folder.resolve(sub), LinkOption.NOFOLLOW_LINKS)) notMounted = "the site's " + sub + " is not a folder";
                if (notMounted == null) {
                    for (String sub : SiteUser.IN_JAIL_ALL) PhpJails.mountPoint(jail, folder.resolve(sub));
                    for (String l : fstabLines(version, folder)) fstabAdded |= fstab(version, l, true);
                    for (String sub : SiteUser.IN_JAIL_ALL) {
                        Path from = folder.resolve(sub);
                        String at = inJail(version, from).toString();
                        if (mounted(at)) continue;
                        boolean done = step(log, Duration.ofSeconds(30), "/sbin/mount", "-t", "nullfs", "-o", mountFlags(sub), from.toString(), at);
                        if (done) mountAdded = true;
                        // Landed where it was asked (the pinned path), or taken back down.
                        if (done && !PhpJails.mounted.test(from.toString(), at)) {
                            log.line(from + " is mounted, but not at " + at + ": taken back down");
                            step(log, Duration.ofSeconds(30), "/sbin/umount", at);
                            done = false;
                        }
                        if (!done) {
                            notMounted = "the site's " + sub + " not mounted in the jail";
                            break;
                        }
                    }
                }
            }
            if (notMounted != null) return undoJail(version, domain, u, log, notMounted, new Added(userAdded, fstabAdded, mountAdded, false, null));
            jailLogLinks(version, folder, u.gid(), log);
            if (JailFiles.isFile(jail, pool)) poolBefore = JailFiles.read(jail, pool);
            JailFiles.replace(jail, pool, SiteUser.poolFor(domain, u.name(), version, log), "rw-------");
            poolWritten = true;
            Added added = new Added(userAdded, fstabAdded, mountAdded, true, poolBefore);
            if (!step(log, Duration.ofSeconds(30), "/usr/sbin/jexec", jailName, "/usr/local/sbin/php-fpm", "-t"))
                return undoJail(version, domain, u, log, "PHP-FPM refused the pool in the jail", added);
            step(log, Duration.ofSeconds(30), "/usr/sbin/sysrc", "-j", jailName, "php_fpm_enable=YES");
            boolean up = run(Duration.ofSeconds(15), "/usr/sbin/jexec", jailName, "/usr/sbin/service", "php_fpm", "status").success();
            if (!step(log, Duration.ofMinutes(1), "/usr/sbin/jexec", jailName, "/usr/sbin/service", "php_fpm", up ? "reload" : "start")
                    || !waitSocket(socket(version, u.name())))
                return undoJail(version, domain, u, log, "the pool's socket did not appear in the jail", added);
            log.line("the site's PHP answers in PHP " + version + "'s jail: " + socket(version, u.name()));
            return null;
        } catch (IOException e) {
            return undoJail(version, domain, u, log, "error: " + e.getMessage(), new Added(userAdded, fstabAdded, mountAdded, poolWritten, poolBefore));
        }
    }

    /** What poolInJail added, removed; the reason given back. */
    static String undoJail(String version, String domain, SiteUser.User u, PhpJails.Log log, String why, Added a) {
        log.line("NOT moved: " + why + ". Undoing it in PHP " + version + "'s jail.");
        leaveJail(version, domain, u, log, a);
        return why;
    }

    /**
     * The site out of a jail: its pool (as it was before, if it had one), its mount, its fstab line, its user. Each step
     * on its own: one that fails (a link where the pool is) does not leave the others undone.
     */
    static void leaveJail(String version, String domain, SiteUser.User u, PhpJails.Log log, Added a) {
        Path jail = PhpJails.path(version);
        Path folder = SiteUser.sites.resolve(domain);
        String jailName = PhpJails.jailName(version);
        if (a.pool()) {
            Path pool = jail.resolve("usr/local/etc/php-fpm.d/" + u.name() + ".conf");
            try {
                if (a.poolBefore() != null) JailFiles.replace(jail, pool, a.poolBefore(), "rw-------");
                else JailFiles.delete(jail, pool);
            } catch (IOException e) {
                log.line("NOT undone in PHP " + version + "'s jail: its pool: " + e.getMessage());
            }
            if (PhpJails.pools(version).isEmpty()) {
                step(log, Duration.ofMinutes(1), "/usr/sbin/jexec", jailName, "/usr/sbin/service", "php_fpm", "stop");
                step(log, Duration.ofSeconds(30), "/usr/sbin/sysrc", "-j", jailName, "php_fpm_enable=NO");
            } else {
                step(log, Duration.ofMinutes(1), "/usr/sbin/jexec", jailName, "/usr/sbin/service", "php_fpm", "reload");
            }
            try {
                JailFiles.delete(jail, Path.of(socket(version, u.name())));
            } catch (IOException e) {
                log.line("NOT undone in PHP " + version + "'s jail: its socket: " + e.getMessage());
            }
        }
        if (a.mount()) {
            for (String sub : SiteUser.IN_JAIL_ALL.reversed()) {
                String at = inJail(version, folder.resolve(sub)).toString();
                if (mounted(at)) step(log, Duration.ofSeconds(30), "/sbin/umount", at);
            }
            String whole = inJail(version, folder).toString();
            if (mounted(whole)) step(log, Duration.ofSeconds(30), "/sbin/umount", whole);
        }
        try {
            if (a.fstab()) {
                for (String l : fstabLines(version, folder)) fstab(version, l, false);
                fstab(version, legacyLine(version, folder), false);
            }
        } catch (IOException e) {
            log.line("NOT undone in PHP " + version + "'s jail: its fstab lines: " + e.getMessage());
        }
        if (a.user()) step(log, Duration.ofSeconds(30), "/usr/sbin/jexec", jailName, "/usr/sbin/pw", "userdel", u.name());
    }

    // ---------- the host's side ----------

    /** The site's pool on the host (as SiteUser makes it); null when its socket answers. */
    static String poolOnHost(String domain, SiteUser.User u, PhpJails.Log log) {
        if (!run(Duration.ofSeconds(15), "/usr/sbin/service", "php_fpm", "status").success()) return "the host's PHP-FPM is not running";
        Path pool = SiteUser.pool.resolve(u.name() + ".conf");
        try {
            String before = Files.isRegularFile(pool) ? FileText.read(pool) : null;
            SiteUser.writeAtomically(pool, SiteUser.poolFor(domain, u.name(), "", log));
            if (!step(log, Duration.ofSeconds(30), "/usr/local/sbin/php-fpm", "-t")
                    || !step(log, Duration.ofMinutes(1), "/usr/sbin/service", "php_fpm", "reload") || !waitSocket(socket("", u.name()))) {
                if (before != null) SiteUser.writeAtomically(pool, before); else Files.deleteIfExists(pool);
                step(log, Duration.ofMinutes(1), "/usr/sbin/service", "php_fpm", "reload");
                return "the site's pool on the host did not answer";
            }
            return null;
        } catch (IOException e) {
            // Its kind in the reason the page shows, its text (a path) in the log (rule r19).
            LOGGER.log(java.util.logging.Level.WARNING, "[SitePhp] " + domain + "'s pool on the host not written", e);
            return "error: " + e.getClass().getSimpleName();
        }
    }

    /** The site's pool off the host. */
    static void leaveHost(SiteUser.User u, PhpJails.Log log) {
        try {
            if (Files.deleteIfExists(SiteUser.pool.resolve(u.name() + ".conf"))) {
                step(log, Duration.ofMinutes(1), "/usr/sbin/service", "php_fpm", "reload");
                Files.deleteIfExists(Path.of(socket("", u.name())));
            }
        } catch (IOException e) {
            log.line("the host's pool not removed: " + e.getMessage());
        }
    }

    // ---------- the move ----------

    /**
     * The site's PHP moved to its choice: null when it runs there (and the choice is saved), otherwise why not, and the
     * site's PHP stays where it was.
     */
    public static synchronized String place(String domain, String choice, PhpJails.Log log) {
        if (!VirtualHost.acceptableName(domain) || !VirtualHost.exists(domain)) return "no site " + domain;
        if (!validChoice(choice)) return "not a PHP choice: " + choice;
        Optional<SiteUser.User> ou = SiteUser.siteUserOf(domain);
        if (ou.isEmpty()) return "the site has no user of its own yet: isolate it first";
        SiteUser.User u = ou.get();
        String from = placement(domain);
        if (from == null) return "the site's nginx configuration sends PHP to no socket the panel knows";
        String to = effective(choice);
        if (to.isEmpty() && PhpJails.hostVersion().isEmpty()) return "the host has no PHP any more";
        // Once every site has moved the host's PHP-FPM is off: a site sent there would answer 502. The page no longer
        // offers it (state), and a request that asks for it all the same is refused here; the way back is the PHP page's.
        if (to.isEmpty() && !to.equals(from) && SitesToJails.moved()) return "every site runs in a jail and the host's PHP-FPM is off: the way back is on the PHP page";
        if (!to.isEmpty() && (!PhpJails.present().contains(to) || !PhpJails.running(to))) return "PHP " + to + "'s jail is not ready: install it from the PHP page";
        log.line("== " + domain + ": PHP " + (from.isEmpty() ? "on the host" : from) + " -> " + (to.isEmpty() ? "the host's" : to) + " (" + choice + ")");
        if (to.equals(from)) {
            settings.set(KEY + domain, choice);
            log.line("== DONE: already there; the choice saved");
            return null;
        }
        if (!to.isEmpty() && MysqlSocket.installed()) {
            String m = MysqlSocket.ensure(log);
            if (m != null) return "MySQL's socket: " + m;
        } else if (!to.isEmpty()) {
            log.line("MySQL is not installed here: the site goes without its socket (installing MySQL adds it to the jails)");
        }
        String why = to.isEmpty() ? poolOnHost(domain, u, log) : poolInJail(to, domain, u, log);
        if (why != null) return why;

        // nginx: the site's file drawn with the new socket (SiteConfig: checked, a copy kept, nginx -t, put back if
        // refused), reloaded; on failure the file of before and the new pool go back.
        SiteConfig.Settings drawnFrom;
        SiteConfig.Outcome drawn;
        try {
            drawnFrom = SiteConfig.settings(domain);
            drawn = SiteConfig.write(domain, drawnFrom.withPhpSocket(socket(to, u.name())), false);
        } catch (IOException e) {
            back(to, domain, u, log);
            LOGGER.log(java.util.logging.Level.WARNING, "[SitePhp] " + domain + "'s nginx file not drawn", e);
            return "the site's nginx configuration was not written: " + e.getClass().getSimpleName();
        }
        if (!drawn.ok()) {
            log.line(drawn.why());
            back(to, domain, u, log);
            return "nginx refused the site pointed at its new PHP: put back";
        }
        java.util.Set<String> before = nginxWorkers();
        if (!nginxReload(log)) {
            try {
                SiteConfig.Outcome o = SiteConfig.write(domain, drawnFrom, false);
                if (!o.ok()) log.line("NOT put back: " + o.why());
            } catch (IOException e) {
                log.line("NOT put back: " + e.getMessage());
            }
            nginxReload(log);
            back(to, domain, u, log);
            return "nginx did not reload the site pointed at its new PHP: put back";
        }
        log.line("nginx sends " + domain + "'s PHP to " + socket(to, u.name()));
        // nginx's reload returns at once, while its workers of before finish their connections with the configuration
        // of before: measured on the VM, a request right after the move reached the old pool's socket, already gone. The
        // old place is removed once those workers have ended (both pools answer meanwhile).
        waitWorkers(before, log);

        // The site's crontab follows it (PHP-JAILS.md stage 5): installed where its PHP now runs before the old place goes,
        // since in a jail its user's leaving takes its crontab with it (pw userdel, measured in pw(8)). crontab(1) refuses
        // a user its place's allow file does not list, so during the move the user is allowed on both sides (measured on
        // the VM: the way back to the server's PHP was refused, and pw userdel could not take the crontab away in the
        // jail); the old place's list drops it once the site has left. If the crontab could not follow, a copy is kept
        // among its versions first (the Cron page puts it back), and the next start tries again.
        java.util.Set<String> moving = java.util.Set.of(u.name());
        CronAllow.ensure(moving);
        allowCron(from, moving, log);
        allowCron(to, moving, log);
        String cron = JailCron.follow(u.name(), from.isEmpty() ? null : from, to.isEmpty() ? null : to, log);
        if (cron != null) {
            log.line("NOT moved: " + cron + " (the next start tries again)");
            keepCrontab(u.name(), from, log);
        }

        // The old place: its pool, and in a jail its mount and user. A failure here is said, the site already runs.
        if (from.isEmpty()) leaveHost(u, log);
        else leaveJail(from, domain, u, log, new Added(true, true, true, true, null));
        // Who may use crontab, as it is now: the server's file and the two jails'.
        CronAllow.ensure();
        allowCron(from, java.util.Set.of(), log);
        allowCron(to, java.util.Set.of(), log);
        settings.set(KEY + domain, choice);
        log.line("== DONE: " + domain + "'s PHP runs " + (to.isEmpty() ? "on the host" : "in PHP " + to + "'s jail"));
        LOGGER.info("[SitePhp] DONE: " + domain + " moved to " + (to.isEmpty() ? "the host's PHP" : "PHP " + to) + " (" + choice + ")");
        return null;
    }

    /** A jail's cron allow file written (with {@code also} allowed besides); nothing for the server (""). */
    static void allowCron(String version, java.util.Set<String> also, PhpJails.Log log) {
        if (version.isEmpty()) return;
        try {
            JailCron.ensureAllow(version, also);
        } catch (IOException e) {
            log.line("PHP " + version + "'s cron allow file NOT written: " + e.getMessage());
        }
    }

    /** A copy of the crontab the user has in that jail, among its versions on the Cron page, before its user leaves. */
    static void keepCrontab(String user, String from, PhpJails.Log log) {
        if (from == null || from.isEmpty()) return;
        try {
            String text = JailCron.place.read(from, user);
            if (text != null) log.line("its crontab in PHP " + from + "'s jail kept as a version on the Cron page: " + CronVersions.saveVersion(user, text).getFileName());
        } catch (IOException e) {
            log.line("its crontab in PHP " + from + "'s jail NOT kept: " + e.getMessage());
        }
    }

    /** The PID of the panel's nginx master, as its pid file says (NginxScript), or null; the tests give their own. */
    static volatile java.util.function.Supplier<String> nginxMaster = () -> {
        try {
            return Files.readString(Path.of(SiteLogs.NGINX_PID), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            return null;
        }
    };

    /**
     * The PIDs of the panel's nginx's workers now: the children of its master ("ps -ax": one -o per column, FreeBSD's
     * ps); none when its master is not known. Only those: another nginx on the machine (in a jail, a test bench's) never
     * ends at the panel's reload, and until 06/12/2026 every move of a site's PHP waited the whole workersWait for one
     * (measured on the VM: 90 seconds for each new site while the e2e bench's own nginx ran).
     */
    static java.util.Set<String> nginxWorkers() {
        java.util.Set<String> out = new java.util.TreeSet<>();
        String master = nginxMaster.get();
        for (String l : run(Duration.ofSeconds(10), "/bin/ps", "-ax", "-o", "pid=", "-o", "ppid=", "-o", "command=").output().split("\n")) {
            String[] f = l.strip().split("\\s+", 3);
            if (f.length == 3 && f[1].equals(master) && f[2].startsWith("nginx: worker process")) out.add(f[0]);
        }
        return out;
    }

    /** How long nginx's workers of before are waited for. */
    static Duration workersWait = Duration.ofSeconds(90);

    /** Until none of these workers runs any more, at most workersWait. */
    static void waitWorkers(java.util.Set<String> before, PhpJails.Log log) {
        long start = System.nanoTime(), until = start + workersWait.toNanos();
        while (System.nanoTime() < until) {
            java.util.Set<String> left = nginxWorkers();
            left.retainAll(before);
            if (left.isEmpty()) {
                log.line("nginx's workers of before have ended (" + (System.nanoTime() - start) / 1_000_000 + " ms)");
                return;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.line("nginx's workers of before still run after " + workersWait.toSeconds() + " s: the old place removed anyway");
    }

    /** The new place undone after nginx refused it. */
    static void back(String to, String domain, SiteUser.User u, PhpJails.Log log) {
        if (to.isEmpty()) leaveHost(u, log);
        else leaveJail(to, domain, u, log, new Added(true, true, true, true, null));
    }

    /**
     * A site deleted (VirtualHost.delete, after its nginx configuration has gone): out of every jail that holds its
     * pool, its choice forgotten. What was done, or "".
     */
    public static synchronized String forget(String domain) {
        StringBuilder sb = new StringBuilder();
        Optional<SiteUser.User> u = SiteUser.siteUserOf(domain);
        if (u.isPresent()) {
            for (String v : PhpJails.present()) {
                if (!Files.exists(PhpJails.path(v).resolve("usr/local/etc/php-fpm.d/" + u.get().name() + ".conf"), LinkOption.NOFOLLOW_LINKS)) continue;
                leaveJail(v, domain, u.get(), l -> sb.append(l).append('\n'), new Added(true, true, true, true, null));
                // Who may use crontab in the jail, without it: its nginx file has gone, so it is placed nowhere now.
                allowCron(v, java.util.Set.of(), l -> sb.append(l).append('\n'));
                LOGGER.info("[SitePhp] " + domain + " out of PHP " + v + "'s jail");
            }
        }
        settings.set(KEY + domain, "");
        return sb.toString();
    }

    /**
     * An isolated site's pool written again where it runs (SiteUser.isolate, "fix" on the site): in its jail when it is
     * in one. Null when the socket answers, otherwise why not.
     */
    public static String refresh(String domain, SiteUser.User u, PhpJails.Log log) {
        String at = placement(domain);
        if (at == null || at.isEmpty()) return "not in a jail";
        return poolInJail(at, domain, u, log);
    }

    /**
     * At every start, once the jails run (PhpJails' thread): each site still mounted whole in a jail (a line of before
     * in its fstab) gets its three mounts instead, its pool written again (its errors in site_logs/) and its jail's
     * PHP-FPM started again (SITE-JAIL-BOUNDARY.md stage 2). The site's PHP stops for a few seconds. One whose whole
     * folder will not unmount even forced stays as it was, said, and the next start tries again; one that fails after it
     * stays without PHP in that jail and is said: the whole folder is never mounted again. Either way the jail's PHP-FPM
     * runs again for its other sites. The second time, nothing.
     */
    public static synchronized void threeMountsAtBoot() {
        for (String v : PhpJails.present()) {
            Path f = PhpJails.fstab(v);
            List<String> lines;
            try {
                if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) continue;
                lines = FileText.lines(f);
            } catch (IOException e) {
                LOGGER.warning("[SitePhp] PHP " + v + "'s fstab not read: " + e.getMessage());
                continue;
            }
            for (String domain : legacySites(v, lines)) {
                Optional<SiteUser.User> u = SiteUser.siteUserOf(domain);
                if (u.isEmpty()) {
                    LOGGER.info("[SitePhp] left as it is: " + domain + " is mounted whole in PHP " + v + "'s jail and has no user of its own");
                    continue;
                }
                if (!PhpJails.running(v)) {
                    LOGGER.info("[SitePhp] left as it is: " + domain + " is mounted whole in PHP " + v + "'s jail, which is not running: the next start");
                    continue;
                }
                StringBuilder said = new StringBuilder();
                String why = poolInJail(v, domain, u.get(), l -> said.append(l).append('\n'));
                if (why == null) LOGGER.info("[SitePhp] DONE: " + domain + " in PHP " + v + "'s jail with public_html, tmp and site_logs only (SITE-JAIL-BOUNDARY.md)");
                else LOGGER.warning("[SitePhp] NOT DONE: " + domain + " in PHP " + v + "'s jail: " + why + "\n" + said.toString().strip());
            }
        }
    }

    /** The site's mysql_tls/ made before it is mounted (SiteMysqlTls.folder): the errors, if any. */
    static List<String> mysqlTlsFolder(String domain, SiteUser.User u) {
        try {
            SiteMysqlTls.folder(domain, u.gid());
            return List.of();
        } catch (IOException e) {
            return List.of(SiteUser.MYSQL_TLS + ": " + e.getMessage());
        }
    }

    /**
     * At every start, once the jails run: each site in a jail without its mysql_tls/ mounted (moved in before
     * MYSQL-ACCOUNT-CERTS.md stage 3) gets it: the folder made, its line in the jail's fstab, mounted read-only and
     * nosuid. Its PHP keeps running: a mount below the jail's root is seen at once. One that fails is said and the next
     * start tries again. The second time, nothing.
     */
    public static synchronized void mysqlTlsAtBoot() {
        List<String> all = VirtualHost.inventoryRead();
        if (all == null) return;
        for (String domain : all) {
            String v = placement(domain);
            if (v == null || v.isEmpty() || !PhpJails.present().contains(v) || !PhpJails.running(v)) continue;
            Optional<SiteUser.User> u = SiteUser.siteUserOf(domain);
            if (u.isEmpty()) continue;
            StringBuilder said = new StringBuilder();
            String why = mysqlTlsMount(v, domain, u.get(), l -> said.append(l).append('\n'));
            if (why == null && !said.isEmpty())
                LOGGER.info("[SitePhp] DONE: " + domain + "'s " + SiteUser.MYSQL_TLS + "/ in PHP " + v + "'s jail, read-only (MYSQL-ACCOUNT-CERTS.md)");
            else if (why != null)
                LOGGER.warning("[SitePhp] NOT DONE: " + domain + "'s " + SiteUser.MYSQL_TLS + "/ in PHP " + v + "'s jail: " + why + "\n" + said.toString().strip());
        }
    }

    /** One site's mysql_tls/ mounted in its jail if it is not: null when it is (log empty when it already was), else why not. */
    static String mysqlTlsMount(String version, String domain, SiteUser.User u, PhpJails.Log log) {
        Path folder = SiteUser.sites.resolve(domain);
        Path from = folder.resolve(SiteUser.MYSQL_TLS);
        String at = inJail(version, from).toString();
        String line = fstabLine(version, folder, SiteUser.MYSQL_TLS);
        try {
            Path f = PhpJails.fstab(version);
            boolean inFstab = Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) && FileText.lines(f).contains(line);
            if (inFstab && mounted(at)) return null;
            SiteMysqlTls.folder(domain, u.gid());
            PhpJails.mountPoint(PhpJails.path(version), from);
            if (fstab(version, line, true)) log.line("its line in PHP " + version + "'s fstab: " + line);
            if (mounted(at)) return null;
            if (!step(log, Duration.ofSeconds(30), "/sbin/mount", "-t", "nullfs", "-o", mountFlags(SiteUser.MYSQL_TLS), from.toString(), at)) return "not mounted";
            if (!PhpJails.mounted.test(from.toString(), at)) {
                log.line(from + " is mounted, but not at " + at + ": taken back down");
                step(log, Duration.ofSeconds(30), "/sbin/umount", at);
                return "not mounted where it was asked";
            }
            log.line(from + " mounted read-only at " + at);
            return null;
        } catch (IOException e) {
            return "error: " + e.getMessage();
        }
    }

    /** The sites a jail's fstab mounts whole (its lines of before). Pure. */
    static List<String> legacySites(String version, List<String> fstab) {
        List<String> out = new ArrayList<>();
        for (String l : fstab) {
            String[] x = l.trim().split("\\s+");
            if (x.length < 3 || x[0].startsWith("#") || !x[2].equals("nullfs") || !x[0].startsWith("/")) continue;
            Path folder = Path.of(x[0]);
            if (folder.getParent() == null || !folder.getParent().equals(SiteUser.sites)) continue;
            String d = folder.getFileName().toString();
            if (VirtualHost.acceptableName(d) && x[1].equals(inJail(version, folder).toString()) && !out.contains(d)) out.add(d);
        }
        return out;
    }

    /** The site's PHP as the page shows it: its choice, where it runs, the options. */
    public static Map<String, Object> state(String domain) {
        String c = choice(domain);
        String at = placement(domain);
        return Map.of("choice", c, "placement", at == null ? "unknown" : at.isEmpty() ? "host" : at, "default", PhpJails.defaultVersion(),
                "options", options());
    }

    /**
     * The PHP a site may be given: the server's while it serves sites (once every site has moved, stage 3, its PHP-FPM
     * is off), the default version, each version with a jail; "ready" when its PHP is there.
     */
    public static List<Map<String, Object>> options() {
        List<Map<String, Object>> options = new ArrayList<>();
        String def = PhpJails.defaultVersion();
        List<String> present = PhpJails.present();
        if (!PhpJails.hostVersion().isEmpty() && !SitesToJails.moved())
            options.add(Map.of("value", "host", "version", PhpJails.hostVersion(), "ready", true));
        options.add(Map.of("value", "default", "version", def, "ready", present.contains(def)));
        for (String v : present) options.add(Map.of("value", v, "version", v, "ready", true));
        return options;
    }
}
