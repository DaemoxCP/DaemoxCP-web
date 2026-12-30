package org.daemoxcp.web.system;

import org.daemoxcp.web.util.DiskCopy;
import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * The server's own PHP once every site runs in a jail (PHP-JAILS.md stage 7, choice 4, 01/12/2026): its packages
 * removed by a guided step on the PHP page, and the way back that installs them again.
 *
 * <p>Removed only when nothing needs it: every site moved (the stage 3 step finished), none left on it, its PHP-FPM off,
 * the default version's jail running, and no other package of the server depending on its packages (pkg delete would
 * take that one away too: refused, naming it). Before anything, the default version is written in the panel's
 * settings (until then "Default" could mean the server's PHP), and what the way back needs is kept: the packages' names,
 * which of them were locked, and the server's PHP configuration (php.ini, PHP-FPM's, the scan folder), copied into
 * root's folder. Locked packages are unlocked with the list to lock them again written first (PackageQueue), so that an
 * interruption leaves them locked again at the next start. If pkg delete fails halfway, what it removed is installed
 * again and the locks put back: the server's PHP as it was.
 *
 * <p>The way back: the same packages installed again (their current version), the configuration put back where nothing
 * is there now, the locks put back, PHP-FPM left off; then the stage 3 step's way back moves the sites.
 */
public final class HostPhp {

    private static final Logger LOGGER = Logger.getLogger(HostPhp.class.getName());

    private HostPhp() {}

    /** The settings that keep what the way back needs. */
    static final String PACKAGES = "php_host_removed_packages", LOCKED = "php_host_removed_locked", VERSION = "php_host_removed_version";

    /** The server's PHP configuration kept for the way back: files and folders under /usr/local/etc. */
    static String etc = "/usr/local/etc";
    static final List<String> CONFIG = List.of("php.ini", "php-fpm.conf", "php-fpm.d", "php");

    /** What runs a command; tests replace it. */
    interface Runner { Shell.Result run(Duration timeout, Map<String, String> environment, String... cmd); }
    static Runner runner = (t, env, cmd) -> env == null ? Shell.run(t, cmd) : Shell.runWithEnvironment(t, env, cmd);

    static final Map<String, String> PKG_ENV = Map.of("ASSUME_ALWAYS_YES", "yes", "PATH", Shell.fullPath());

    static Shell.Result run(Duration t, String... cmd) { return runner.run(t, null, cmd); }

    static boolean step(PhpJails.Log log, Duration t, Map<String, String> env, String... cmd) {
        log.line("$ " + String.join(" ", cmd));
        Shell.Result r = runner.run(t, env, cmd);
        if (!r.outputTrim().isEmpty()) log.line(r.outputTrim());
        return r.success();
    }

    /** A package's name as pkg prints it, and nothing else. Pure. */
    static boolean packageName(String n) {
        return n != null && n.matches("[A-Za-z0-9][A-Za-z0-9_.+-]{0,99}");
    }

    /** The lines of a pkg query that are package names. Pure. */
    static List<String> names(String out) {
        TreeSet<String> s = new TreeSet<>();
        for (String l : out.split("\n")) if (packageName(l.strip())) s.add(l.strip());
        return new ArrayList<>(s);
    }

    /** The server's PHP packages (php84 and its extensions), as pkg names them. */
    static List<String> packages() {
        List<String> out = new ArrayList<>();
        for (String n : names(run(Duration.ofSeconds(30), "/usr/sbin/pkg", "query", "-g", "%n", "php[0-9][0-9]*").output()))
            if (PhpJails.version(n.split("-", 2)[0]) != null) out.add(n);
        return out;
    }

    /** The server's packages, other than these, that depend on one of them: one question to pkg for all of them. */
    static List<String> dependents(List<String> pkgs) {
        if (pkgs.isEmpty()) return List.of();
        List<String> cmd = new ArrayList<>(List.of("/usr/sbin/pkg", "query", "%rn"));
        cmd.addAll(pkgs);
        TreeSet<String> out = new TreeSet<>();
        for (String d : names(run(Duration.ofSeconds(30), cmd.toArray(new String[0])).output()))
            if (!pkgs.contains(d)) out.add(d);
        return new ArrayList<>(out);
    }

    /** Which of these packages are locked. */
    static List<String> locked(List<String> pkgs) {
        List<String> out = new ArrayList<>();
        for (String n : names(run(Duration.ofSeconds(30), "/usr/sbin/pkg", "query", "-e", "%k == 1", "%n").output()))
            if (pkgs.contains(n)) out.add(n);
        return out;
    }

    static List<String> recorded(String key) {
        String v = SitePhp.settings.get(key);
        List<String> out = new ArrayList<>();
        if (v == null) return out;
        for (String n : v.split(",")) if (packageName(n.strip())) out.add(n.strip());
        return out;
    }

    /** Root's copy of the server's PHP configuration, for the way back. */
    static Path backup() { return Path.of(PhpJails.workDirectory(), "host-php"); }

    /** Why the server's PHP cannot be removed now, or null. */
    static String notRemovable(List<String> pkgs) {
        if (pkgs.isEmpty()) return "the server has no PHP";
        if (SitesToJails.fresh()) return "the server's PHP is not the panel's: somebody installed it for something of their own";
        if (!SitesToJails.moved()) return "the sites do not run in the jails yet: move them first";
        List<String> onHost = SitesToJails.onHost();
        // Until 18/12/2026 a sites' folder that could not be read was "no site on the server's PHP", and it could go.
        if (onHost == null) return SitesToJails.NOT_READ + " which sites use the server's PHP is not known";
        if (!onHost.isEmpty()) return "sites still on the server's PHP: " + String.join(", ", onHost);
        if (SitesToJails.hostFpmOn()) return "the server's PHP-FPM is running";
        String def = PhpJails.defaultVersion();
        if (PhpJails.pkgName(def) == null || !PhpJails.present().contains(def) || !PhpJails.running(def))
            return "the default version's jail is not ready";
        List<String> others = dependents(pkgs);
        if (!others.isEmpty()) return "other packages of the server need its PHP: " + String.join(", ", others);
        return null;
    }

    /** For the PHP page: the server's PHP, whether it can go and why not, and the way back once it went. */
    public static Map<String, Object> state() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<String> pkgs = packages();
        m.put("packages", pkgs.size());
        String why = pkgs.isEmpty() ? null : notRemovable(pkgs);
        m.put("removable", !pkgs.isEmpty() && why == null);
        if (why != null) m.put("notRemovable", why);
        // The way back while any recorded package is missing (all of them, or those a failed removal left out).
        String removed = SitePhp.settings.get(VERSION);
        List<String> rec = recorded(PACKAGES);
        if (PhpJails.pkgName(removed) != null && !rec.isEmpty() && !pkgs.containsAll(rec)) {
            m.put("removed", removed);
            m.put("removedPackages", rec.size());
        }
        return m;
    }

    /** The server's PHP removed: null when done, otherwise why not, the server's PHP as it was. */
    public static synchronized String remove(PhpJails.Log log) {
        String version = PhpJails.hostVersion();
        List<String> pkgs = packages();
        String why = notRemovable(pkgs);
        if (why != null) return why;
        String def = PhpJails.defaultVersion();
        log.line("== The server's PHP " + version + " removed (" + pkgs.size() + " packages); every site runs in a jail, Default is PHP " + def);
        // "Default" written down: with the server's PHP gone it would otherwise mean nothing.
        SitePhp.settings.set(SitesToJails.DEFAULT, def);
        List<String> locks = locked(pkgs);
        try {
            keep(log);
        } catch (IOException e) {
            return "the server's PHP configuration was not kept for the way back: " + e.getMessage() + " (nothing removed)";
        }
        SitePhp.settings.set(PACKAGES, String.join(",", pkgs));
        SitePhp.settings.set(LOCKED, String.join(",", locks));
        SitePhp.settings.set(VERSION, version);
        if (!locks.isEmpty()) {
            String w = PackageQueue.writeState(locks);
            if (w != null) return "the list to lock them again was not written (" + w + "): nothing removed";
            for (String n : locks) step(log, Duration.ofSeconds(60), null, "/usr/sbin/pkg", "unlock", "-y", n);
        }
        List<String> del = new ArrayList<>(List.of("/usr/sbin/pkg", "delete", "-y"));
        del.addAll(pkgs);
        boolean deleted = step(log, Duration.ofMinutes(10), PKG_ENV, del.toArray(new String[0]));
        List<String> left = packages();
        if (!deleted || !left.isEmpty()) {
            // Halfway: what went is installed again, the locks put back.
            List<String> gone = new ArrayList<>(pkgs);
            gone.removeAll(left);
            if (!gone.isEmpty()) {
                // With the protected packages PHP uses (sqlite3, PackageOrder) unlocked too, on the list to lock again.
                List<String> used = PackageOrder.usedBy(gone);
                used.removeAll(locks);
                used.removeAll(pkgs);
                if (!used.isEmpty()) {
                    locks.addAll(used);
                    PackageQueue.clearState();
                    if (PackageQueue.writeState(locks) == null)
                        for (String n : used) step(log, Duration.ofSeconds(60), null, "/usr/sbin/pkg", "unlock", "-y", n);
                }
                List<String> inst = new ArrayList<>(List.of("/usr/sbin/pkg", "install", "-y"));
                inst.addAll(gone);
                step(log, Duration.ofMinutes(20), PKG_ENV, inst.toArray(new String[0]));
            }
            relock(locks, log);
            List<String> missing = new ArrayList<>(pkgs);
            missing.removeAll(packages());
            if (missing.isEmpty()) {
                forget();
                try {
                    wipe(backup());
                } catch (IOException e) {
                    LOGGER.warning("[HostPhp] " + backup() + " not removed: " + e.getMessage());
                }
            }
            return "pkg delete failed: " + (missing.isEmpty() ? "the server's PHP is as it was" : "NOT installed again: " + String.join(", ", missing));
        }
        PackageQueue.clearState();
        try {
            clean(log);
        } catch (IOException e) {
            log.line("the server's PHP configuration not all removed: " + e.getMessage() + " (kept for the way back all the same)");
        }
        log.line("== DONE: the server has no PHP; every PHP runs in its jail. The way back installs PHP " + version + " again");
        LOGGER.info("[HostPhp] DONE: the server's PHP " + version + " removed (" + pkgs.size() + " packages)");
        return null;
    }

    /** The server's PHP installed again: null when done, otherwise why not. */
    public static synchronized String reinstall(PhpJails.Log log) {
        List<String> pkgs = recorded(PACKAGES);
        String version = SitePhp.settings.get(VERSION);
        if (pkgs.isEmpty() || PhpJails.pkgName(version) == null) return "nothing recorded of the server's PHP: install it from the console";
        // Those missing: all of them, or those a removal that failed halfway could not put back.
        List<String> want = new ArrayList<>(pkgs);
        want.removeAll(packages());
        if (want.isEmpty()) return "the server has its PHP";
        log.line("== The server's PHP " + version + " installed again (" + want.size() + " of its " + pkgs.size() + " packages)");
        List<String> inst = new ArrayList<>(List.of("/usr/sbin/pkg", "install", "-y"));
        inst.addAll(want);
        // With the protected packages PHP uses (sqlite3) unlocked meanwhile (PackageOrder); the caller holds the turn.
        boolean[] ok = new boolean[1];
        String why = PackageOrder.installing(want, pkgs::contains, null, log::line,
                () -> ok[0] = step(log, Duration.ofMinutes(20), PKG_ENV, inst.toArray(new String[0])));
        if (why != null) return why;
        if (!ok[0] || !packages().containsAll(pkgs)) {
            List<String> missing = new ArrayList<>(pkgs);
            missing.removeAll(packages());
            return "pkg install failed" + (missing.isEmpty() ? "" : ": not installed: " + String.join(", ", missing));
        }
        // PHP-FPM stays off: the sites are in their jails, and the PHP page's way back starts it when it moves them.
        step(log, Duration.ofSeconds(30), null, "/usr/sbin/sysrc", "php_fpm_enable=NO");
        try {
            restore(log);
        } catch (IOException e) {
            log.line("the server's PHP configuration not all put back: " + e.getMessage());
        }
        relock(recorded(LOCKED), log);
        forget();
        log.line("== DONE: the server's PHP " + version + " is installed again, its PHP-FPM off; the sites stay in their jails");
        LOGGER.info("[HostPhp] DONE: the server's PHP " + version + " installed again");
        return null;
    }

    static void relock(List<String> locks, PhpJails.Log log) {
        for (String n : locks) step(log, Duration.ofSeconds(60), null, "/usr/sbin/pkg", "lock", "-y", n);
        PackageQueue.clearState();
    }

    static void forget() {
        SitePhp.settings.set(PACKAGES, "");
        SitePhp.settings.set(LOCKED, "");
        SitePhp.settings.set(VERSION, "");
    }

    /** The server's PHP configuration copied into root's folder (regular files only, never through a link). */
    static void keep(PhpJails.Log log) throws IOException {
        Path b = backup();
        if (Files.exists(b, LinkOption.NOFOLLOW_LINKS)) wipe(b);
        Files.createDirectories(b);
        Files.setPosixFilePermissions(b, PosixFilePermissions.fromString("rwx------"));
        int n = 0;
        for (String c : CONFIG) {
            Path from = Path.of(etc, c);
            if (Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS)) {
                DiskCopy.copy(from, b.resolve(c), StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
                n++;
            } else if (Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(b.resolve(c));
                try (Stream<Path> s = Files.list(from)) {
                    for (Path f : s.filter(x -> Files.isRegularFile(x, LinkOption.NOFOLLOW_LINKS)).toList()) {
                        DiskCopy.copy(f, b.resolve(c).resolve(f.getFileName().toString()), StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
                        n++;
                    }
                }
            }
        }
        log.line("the server's PHP configuration kept for the way back: " + n + " files in " + b);
    }

    /** What pkg delete left of the server's PHP configuration (it is in root's copy): removed, empty folders too. */
    static void clean(PhpJails.Log log) throws IOException {
        Path b = backup();
        int n = 0;
        for (String c : CONFIG) {
            Path at = Path.of(etc, c), kept = b.resolve(c);
            if (Files.isRegularFile(at, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(kept, LinkOption.NOFOLLOW_LINKS)) {
                Files.delete(at);
                n++;
            } else if (Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(kept, LinkOption.NOFOLLOW_LINKS)) {
                try (Stream<Path> s = Files.list(at)) {
                    for (Path f : s.filter(x -> Files.isRegularFile(x, LinkOption.NOFOLLOW_LINKS)).toList())
                        if (Files.isRegularFile(kept.resolve(f.getFileName().toString()), LinkOption.NOFOLLOW_LINKS)) {
                            Files.delete(f);
                            n++;
                        }
                }
                try (Stream<Path> s = Files.list(at)) {
                    if (s.findAny().isEmpty()) Files.delete(at);
                }
            }
        }
        log.line("the server's PHP configuration left by pkg removed: " + n + " files (kept in " + b + ")");
    }

    /** Root's copy put back where nothing is there now (what pkg installed again stays as it is). */
    static void restore(PhpJails.Log log) throws IOException {
        Path b = backup();
        if (!Files.isDirectory(b, LinkOption.NOFOLLOW_LINKS)) return;
        int n = 0;
        for (String c : CONFIG) {
            Path at = Path.of(etc, c), kept = b.resolve(c);
            if (Files.isRegularFile(kept, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.exists(at, LinkOption.NOFOLLOW_LINKS) || c.equals("php.ini")) {
                    AtomicReplace.text(at, FileText.read(kept), "rw-r--r--");
                    n++;
                }
            } else if (Files.isDirectory(kept, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(at)) throw new IOException(at + " is a link");
                Files.createDirectories(at);
                try (Stream<Path> s = Files.list(kept)) {
                    for (Path f : s.toList()) {
                        Path to = at.resolve(f.getFileName().toString());
                        if (!Files.exists(to, LinkOption.NOFOLLOW_LINKS)) {
                            AtomicReplace.text(to, FileText.read(f), "rw-r--r--");
                            n++;
                        }
                    }
                }
            }
        }
        wipe(b);
        log.line("the server's PHP configuration put back: " + n + " files");
    }

    static void wipe(Path p) throws IOException {
        try (Stream<Path> s = Files.walk(p)) {
            for (Path q : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(q);
        }
    }
}
