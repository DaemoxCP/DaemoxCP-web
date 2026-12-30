package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The PHP jails' updates (PHP-JAILS.md stage 6, part a, 01/12/2026): each jail's FreeBSD patches and packages, from the
 * Updates page, with its dataset snapshotted first and that snapshot as the way back.
 *
 * <p>An update, a job with the package turn: the jail's dataset snapshotted ({@code before-update-<UTC>}, the sites it
 * serves recorded on the snapshot); its FreeBSD brought to the server's patch level ({@code freebsd-update -j}, the
 * server first: a jail is never newer than the server); its packages upgraded ({@code pkg -j upgrade}); then, if
 * anything changed, its PHP-FPM tested and reloaded (graceful: the master runs its new binary, the requests running
 * finish, measured as no request lost) and each site's socket checked, and php asked as the jail's nobody. If a step
 * fails, the jail goes back to the snapshot. The last three snapshots are kept.
 *
 * <p>The way back by hand: the jail stopped (rc unmounts the sites' folders), the dataset rolled back, the jail started
 * again (rc mounts them again): seconds without PHP for its sites. Refused when the sites it serves changed since the
 * snapshot (a site moved in or out would lose its pool, its user, its crontab); the sites' crontabs are kept across it,
 * they are the sites', not the jail's. A release newer on the server than in a jail (stage 6, part b) is said, not done.
 */
public final class JailUpdates {

    private static final Logger LOGGER = Logger.getLogger(JailUpdates.class.getName());

    private JailUpdates() {}

    static final String PREFIX = "before-update-";
    static final Pattern SNAPSHOT_NAME = Pattern.compile("before-update-[0-9]{8}T[0-9]{6}Z");
    static final String POOLS_PROPERTY = "daemoxcp:pools";
    static final int KEEP = 3;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

    /** What runs a command; tests replace it. */
    interface Runner { Shell.Result run(Duration timeout, Map<String, String> environment, String... cmd); }
    static Runner runner = (t, env, cmd) -> env == null ? Shell.run(t, cmd) : Shell.runWithEnvironment(t, env, cmd);
    /** Now, for the snapshots' names; tests replace it. */
    static java.util.function.Supplier<ZonedDateTime> now = () -> ZonedDateTime.now(ZoneOffset.UTC);

    static Shell.Result run(Duration t, String... cmd) { return runner.run(t, null, cmd); }

    static boolean step(PhpJails.Log log, Duration t, Map<String, String> env, String... cmd) {
        log.line("$ " + String.join(" ", cmd));
        Shell.Result r = runner.run(t, env, cmd);
        if (!r.outputTrim().isEmpty()) log.line(r.outputTrim());
        return r.success();
    }

    // ---------- what there is ----------

    /** The patch level of "15.1-RELEASE-p7": 7; 0 for "15.1-RELEASE"; null when not a release. Pure. */
    static Integer patch(String freebsdVersion) {
        Matcher m = Pattern.compile("[0-9]+\\.[0-9]+-RELEASE(?:-p([0-9]+))?").matcher(freebsdVersion == null ? "" : freebsdVersion.trim());
        return m.matches() ? (m.group(1) == null ? 0 : Integer.parseInt(m.group(1))) : null;
    }

    /** The packages {@code pkg upgrade -n} would upgrade, as "php85-ctype: 8.5.12 -> 8.5.13" (and reinstalls, "(...)"). Pure. */
    static List<String> toUpgrade(String pkgUpgradeN) {
        List<String> out = new ArrayList<>();
        boolean in = false;
        for (String l : pkgUpgradeN.split("\n")) {
            String t = l.strip();
            if (t.matches("Installed packages to be (UPGRADED|REINSTALLED|DOWNGRADED):|New packages to be INSTALLED:")) {
                in = true;
                continue;
            }
            // A section's lines are indented: "\tphp85-ctype: 8.5.12 -> 8.5.13 [FreeBSD-ports]"; anything else ends it.
            if (in && (l.startsWith("\t") || l.startsWith(" ")) && t.matches("[A-Za-z0-9_.+-]+: .+")) {
                out.add(t);
                continue;
            }
            in = false;
        }
        return out;
    }

    /**
     * What {@code pkg upgrade -n} would upgrade, from its answer: the packages, an empty list when nothing, null when it
     * did not say. pkg exits with 1 when there is something to upgrade (pkg-upgrade(8)), and with 1 too when it fails:
     * an empty list is believed only with 0. Until 18/12/2026 a pkg that failed, or ran out of time, was "up to date":
     * the page said so and offered no update, and an update did nothing and said it was done.
     */
    static List<String> pendingUpgrades(Shell.Result r) {
        if (r == null || r.timedOut()) return null;
        List<String> pkgs = toUpgrade(r.output());
        if (pkgs.isEmpty()) return r.exitCode() == 0 ? pkgs : null;
        return r.exitCode() == 0 || r.exitCode() == 1 ? pkgs : null;
    }

    /**
     * The vulnerable packages, from {@code pkg audit -q}'s answer: an empty list with 0, the packages with 1 (it found
     * some), null otherwise: a 1 without a package's name is pkg failing (its vulnerability list not fetched, say), and
     * until 18/12/2026 it was "nothing vulnerable".
     */
    static List<String> vulnerable(Shell.Result r) {
        if (r == null || r.timedOut()) return null;
        if (r.exitCode() == 0) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (String l : r.output().split("\n")) if (!l.isBlank() && l.strip().matches("[A-Za-z0-9_.+-]+")) out.add(l.strip());
        return r.exitCode() == 1 && !out.isEmpty() ? out : null;
    }

    /** The jail's userland ("15.1-RELEASE-p7"), or "" when it does not answer. */
    static String jailFreebsd(String version) {
        return freebsdVersion(run(Duration.ofSeconds(10), "/usr/sbin/jexec", PhpJails.jailName(version), "/bin/freebsd-version", "-u"));
    }

    static String hostFreebsd() {
        return freebsdVersion(run(Duration.ofSeconds(10), "/bin/freebsd-version", "-u"));
    }

    /**
     * freebsd-version's answer when it is one ("15.1-RELEASE-p7", "16.0-CURRENT"), "" otherwise: until 18/12/2026 a jexec
     * that failed gave its error as the jail's FreeBSD.
     */
    static String freebsdVersion(Shell.Result r) {
        String v = r != null && r.success() ? r.outputTrim() : "";
        return v.matches("[0-9]{1,3}\\.[0-9]{1,3}-[A-Z0-9]{1,16}(-p[0-9]{1,4})?") ? v : "";
    }

    /** The jail's dataset, or null when / is not on ZFS. */
    static String dataset(String version) {
        String pool = PhpJails.pool();
        return pool == null ? null : PhpJails.dataset(pool, version);
    }

    /** A snapshot of the panel's: its name, when (epoch seconds), the sites' pools it recorded. */
    public record Snapshot(String name, long created, String pools) {}

    /** The jail's update snapshots, oldest first; none when zfs does not answer (snapshotsRead says it). */
    static List<Snapshot> snapshots(String version) {
        List<Snapshot> read = snapshotsRead(version);
        return read == null ? new ArrayList<>() : read;
    }

    /**
     * The jail's update snapshots, oldest first; none without ZFS; null when zfs did not answer: the page says the way
     * back is not known, where until 18/12/2026 it said there was none.
     */
    static List<Snapshot> snapshotsRead(String version) {
        List<Snapshot> out = new ArrayList<>();
        String ds = dataset(version);
        if (ds == null) return out;
        Shell.Result r = run(Duration.ofSeconds(15), "/sbin/zfs", "list", "-H", "-p", "-t", "snapshot", "-o", "name,creation," + POOLS_PROPERTY, "-s", "creation", "-d", "1", ds);
        if (!r.success()) return null;
        for (String l : r.output().split("\n")) {
            String[] f = l.split("\t");
            if (f.length < 3 || !f[0].startsWith(ds + "@")) continue;
            String name = f[0].substring(ds.length() + 1);
            if (!SNAPSHOT_NAME.matcher(name).matches()) continue;
            try {
                out.add(new Snapshot(name, Long.parseLong(f[1]), "-".equals(f[2]) ? "" : f[2]));
            } catch (NumberFormatException e) {
                // not a line of zfs list
            }
        }
        return out;
    }

    /** The sites' pools the jail serves now, as the snapshot records them: "a_example_net,b_example_net". */
    static String poolsNow(String version) {
        return String.join(",", new java.util.TreeSet<>(PhpJails.pools(version)));
    }

    /** For the Updates page: the jail's FreeBSD and the server's, what would be upgraded, its snapshots. */
    public static Map<String, Object> status(String version) { return status(version, true); }

    /**
     * network false: what the catalog and the list already in the jail say, for the report's preview. A jail just made has
     * no list of the known vulnerabilities yet: then it is downloaded all the same, once, or the first reports of a new
     * server said "not known" and asked for a look (29/12/2026).
     */
    static Map<String, Object> status(String version, boolean network) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", version);
        boolean running = PhpJails.running(version);
        m.put("running", running);
        if (!running) return m;
        String jail = jailFreebsd(version), host = hostFreebsd();
        // Not there when not read (the page says so): never "", which the page drew as "as the server".
        if (!jail.isEmpty()) m.put("freebsd", jail);
        if (!host.isEmpty()) m.put("hostFreebsd", host);
        String jr = PhpJails.release(jail), hr = PhpJails.release(host);
        boolean sameRelease = jr != null && jr.equals(hr);
        int[] jn = releaseNumber(jr), hn = releaseNumber(hr);
        // The server on a newer release: the jail's release upgrade (part b) is offered.
        m.put("newerRelease", jn != null && hn != null && (hn[0] > jn[0] || (hn[0] == jn[0] && hn[1] > jn[1])));
        m.put("sameRelease", sameRelease);
        Integer jp = patch(jail), hp = patch(host);
        m.put("behind", sameRelease && jp != null && hp != null && jp < hp);
        String name = PhpJails.jailName(version);
        // The jail's catalog refreshed by CatalogRefresh (pkg 2.9 takes minutes; the page waits at most 45 s), then the
        // simulation on the catalog as it is (-U: without it pkg would start a catalog update of its own).
        if (network) m.put("catalog", CatalogRefresh.refresh(name, CatalogRefresh.PAGE_WAIT_SECONDS).word());
        // Each not there when not read: the page says it, never "up to date", "nothing vulnerable" or "no snapshot".
        List<String> packages = pendingUpgrades(run(Duration.ofMinutes(2), "/usr/sbin/pkg", "-j", name, "upgrade", "-n", "-U"));
        if (packages != null) m.put("packages", packages);
        boolean newest = network || !java.nio.file.Files.exists(PhpJails.path(version).resolve("var/db/pkg/vuln.xml"));
        Duration limit = Duration.ofMinutes(2);
        Shell.Result audit = newest ? run(limit, "/usr/sbin/pkg", "-j", name, "audit", "-F", "-q")
                : run(limit, "/usr/sbin/pkg", "-j", name, "audit", "-q");
        VulnerabilityList.Download list = newest ? VulnerabilityList.outcome(audit, limit) : new VulnerabilityList.Download(true, "");
        // The newest list did not come: the one of before still says something, and the page says it is that one.
        if (!list.done()) {
            m.put("vulnerableListWhy", list.why());
            audit = run(Duration.ofMinutes(2), "/usr/sbin/pkg", "-j", name, "audit", "-q");
        }
        List<String> vulnerable = vulnerable(audit);
        if (vulnerable != null) m.put("vulnerable", vulnerable);
        List<Snapshot> read = snapshotsRead(version);
        if (read != null) {
            List<Map<String, Object>> snaps = new ArrayList<>();
            for (Snapshot s : read) snaps.add(Map.of("name", s.name(), "created", s.created(), "sitesSame", s.pools().equals(poolsNow(version))));
            m.put("snapshots", snaps);
        }
        return m;
    }

    /** Why an update stops when pkg did not say what it would upgrade. */
    static final String NOT_READ = "pkg did not say what it would upgrade in the jail (its simulation failed)";

    /** The PHP versions whose jail is here (for the Updates page). */
    public static List<String> jails() {
        return PhpJails.present();
    }

    // ---------- the update ----------

    /**
     * The jail being updated and its snapshot, on disk while it lasts: if the panel dies or the power goes meanwhile, the
     * jail stays between two versions, and the next update would take its snapshot of that. A variable only for the tests.
     */
    static java.nio.file.Path inProgress = java.nio.file.Path.of(RcService.DATA_DIR, "php-jail-update.json");

    private static void begun(String version, String snapshot) {
        try {
            StateFiles.write(inProgress, new org.json.JSONObject().put("version", version).put("snapshot", snapshot), "rw-------");
        } catch (java.io.IOException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[JailUpdates] " + inProgress + " not written: an interruption could not put the jail back by itself", e);
        }
    }

    private static void over() {
        try {
            java.nio.file.Files.deleteIfExists(inProgress);
        } catch (java.io.IOException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[JailUpdates] " + inProgress + " not removed", e);
        }
    }

    /** How many times a jail caught halfway is put back when the server stops during that too. */
    static final int PUT_BACK_TIMES = 3;

    /**
     * A jail whose update was interrupted goes back to its snapshot, as when the update does not go well: {version, ok,
     * why}, or null if there is none. Tried once: a jail that cannot go back is said, not tried every half a minute; only
     * a try that was interrupted too is made again, since the file goes when the try has ended. The caller holds the
     * package turn (InterruptedJobRecovery).
     */
    public static synchronized org.json.JSONObject putBackInterrupted() {
        if (!java.nio.file.Files.exists(inProgress)) return null;
        StateFiles.Read r = StateFiles.read(inProgress);
        if (!r.found()) {
            over();
            return null;
        }
        String version = r.state().optString("version"), snapshot = r.state().optString("snapshot"), why;
        int times = r.state().optInt("times", 0);
        try {
            if (PhpJails.pkgName(version) == null || !PhpJails.present().contains(version)) why = "PHP " + version + " has no jail here";
            else if (times >= PUT_BACK_TIMES) why = "interrupted " + times + " times while it was put back";
            else {
                try {
                    StateFiles.write(inProgress, r.state().put("times", times + 1), "rw-------");
                } catch (java.io.IOException e) {      // a full disk: the way back is needed even more
                    LOGGER.log(java.util.logging.Level.WARNING, "[JailUpdates] " + inProgress + " not written", e);
                }
                why = rollBack(version, snapshot, true, l -> LOGGER.info("[JailUpdates] " + l));
            }
        } catch (RuntimeException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[JailUpdates] PHP " + version + "'s jail was not put back", e);
            why = e.getClass().getSimpleName();
        }
        over();
        if (why == null) LOGGER.info("[JailUpdates] DONE: PHP " + version + "'s jail, caught in the middle of its update, is back to " + snapshot);
        else LOGGER.warning("[JailUpdates] PHP " + version + "'s jail, caught in the middle of its update, is NOT back to " + snapshot + ": " + why);
        return new org.json.JSONObject().put("version", version).put("ok", why == null).put("why", why == null ? "" : why);
    }

    /**
     * The jail updated: null when done, otherwise why not (and the jail put back to its snapshot when it had been taken).
     * The caller holds the package turn.
     */
    public static synchronized String update(String version, PhpJails.Log log) {
        return putBackIfItBreaks(() -> updateNow(version, log));
    }

    /**
     * An update that ends with an exception puts its jail back at once: the file of the jail caught in the middle would
     * otherwise stay, and the recovery of another job, another day, would take the jail back to that old snapshot.
     */
    private static String putBackIfItBreaks(java.util.function.Supplier<String> update) {
        try {
            return update.get();
        } catch (RuntimeException e) {
            putBackInterrupted();
            throw e;
        }
    }

    private static String updateNow(String version, PhpJails.Log log) {
        if (PhpJails.pkgName(version) == null || !PhpJails.present().contains(version)) return "PHP " + version + " has no jail here";
        if (!PhpJails.running(version)) return "PHP " + version + "'s jail is not running";
        String name = PhpJails.jailName(version), ds = dataset(version);
        if (ds == null) return "the server's / is not on ZFS: no snapshot, no update";
        String jail = jailFreebsd(version), host = hostFreebsd();
        String jr = PhpJails.release(jail), hr = PhpJails.release(host);
        if (jr == null || hr == null) return "the jail's or the server's FreeBSD is not a release (" + jail + ", " + host + ")";
        if (!jr.equals(hr)) return "the server runs " + hr + " and the jail " + jr + ": a release upgrade, not this update";
        Integer jp = patch(jail), hp = patch(host);
        if (jp != null && hp != null && jp > hp) return "the jail's FreeBSD (" + jail + ") is newer than the server's (" + host + "): patch the server first";
        boolean behind = jp != null && hp != null && jp < hp;
        // What there is to do, read before anything is taken: nothing to do, no snapshot.
        // The caller holds the package turn: the catalog's update here, with the time pkg 2.9 needs (CatalogRefresh).
        run(Duration.ofSeconds(CatalogRefresh.LIMIT_SECONDS), "/usr/sbin/pkg", "-j", name, "update", "-q");
        List<String> pkgs = pendingUpgrades(run(Duration.ofMinutes(5), "/usr/sbin/pkg", "-j", name, "upgrade", "-n", "-U"));
        if (pkgs == null) return NOT_READ;
        if (!behind && pkgs.isEmpty()) {
            log.line("== PHP " + version + "'s jail: FreeBSD " + jail + " as the server, its packages up to date: nothing to do");
            return null;
        }

        String snap = PREFIX + STAMP.format(now.get());
        log.line("== PHP " + version + "'s jail: snapshot " + ds + "@" + snap);
        if (!step(log, Duration.ofMinutes(2), null, "/sbin/zfs", "snapshot", "-o", POOLS_PROPERTY + "=" + (poolsNow(version).isEmpty() ? "-" : poolsNow(version)), ds + "@" + snap))
            return "the snapshot was not taken: nothing changed";
        begun(version, snap);
        boolean changed = false;
        String why = null;

        if (behind) {
            log.line("== FreeBSD " + jail + " -> " + host);
            Map<String, String> env = Map.of("PAGER", "cat", "PATH", Shell.fullPath());
            if (!step(log, Duration.ofMinutes(30), env, "/usr/sbin/freebsd-update", "-j", name, "--not-running-from-cron", "fetch")) {
                why = "freebsd-update fetch failed";
            } else {
                Shell.Result in = runner.run(Duration.ofMinutes(30), env, "/usr/sbin/freebsd-update", "-j", name, "install");
                log.line("$ freebsd-update -j " + name + " install");
                if (!in.outputTrim().isEmpty()) log.line(in.outputTrim());
                if (!in.success() && !in.output().contains("No updates are available to install")) why = "freebsd-update install failed";
                else {
                    changed = true;
                    String after = jailFreebsd(version);
                    log.line("the jail's FreeBSD: " + after + ", the server's: " + host);
                    if (!after.equals(host)) why = "the jail's FreeBSD is " + after + ", not the server's " + host;
                }
            }
        }
        if (why == null) {
            log.line("== Its packages");
            // Read again after FreeBSD's patches: what the jail has now.
            pkgs = pendingUpgrades(run(Duration.ofMinutes(5), "/usr/sbin/pkg", "-j", name, "upgrade", "-n", "-U"));
            if (pkgs == null) {
                why = NOT_READ;
            } else if (!pkgs.isEmpty()) {
                log.line("to upgrade: " + String.join("; ", pkgs));
                if (!step(log, Duration.ofMinutes(60), null, "/usr/sbin/pkg", "-j", name, "upgrade", "-y")) why = "pkg upgrade failed";
                else changed = true;
            } else {
                log.line("its packages are up to date");
            }
        }
        if (why == null && changed) why = reloadAndCheck(version, log);
        if (why != null) {
            log.line("NOT updated: " + why + ". PHP " + version + "'s jail goes back to " + snap);
            String back = rollBack(version, snap, true, log);
            over();
            return why + (back == null ? " (put back to before the update)" : "; NOT put back: " + back);
        }
        over();
        prune(version, log);
        log.line("== DONE: PHP " + version + "'s jail updated" + (changed ? "" : " (nothing to do)") + "; the way back: " + snap);
        LOGGER.info("[JailUpdates] DONE: PHP " + version + "'s jail updated" + (changed ? "" : " (nothing to do)"));
        return null;
    }

    /** Its PHP-FPM tested and reloaded if it runs, each site's socket checked, php asked: null when all answer. */
    static String reloadAndCheck(String version, PhpJails.Log log) {
        String name = PhpJails.jailName(version);
        if (run(Duration.ofSeconds(15), "/usr/sbin/jexec", name, "/usr/sbin/service", "php_fpm", "status").success()) {
            if (!step(log, Duration.ofSeconds(30), null, "/usr/sbin/jexec", name, "/usr/local/sbin/php-fpm", "-t")) return "PHP-FPM refused its configuration after the update";
            if (!step(log, Duration.ofMinutes(1), null, "/usr/sbin/jexec", name, "/usr/sbin/service", "php_fpm", "reload")) return "PHP-FPM was not reloaded";
            for (String pool : PhpJails.pools(version)) {
                if (!SitePhp.waitSocket(SitePhp.socket(version, pool))) return "the socket of " + pool + " did not answer after the reload";
            }
        }
        PhpTarget t = PhpTarget.of(version);
        Shell.Result v = t == null ? null : t.php(Duration.ofSeconds(20), "-v");
        if (v == null || !v.success() || !v.output().contains("PHP " + version + ".")) return "php -v did not answer in the jail after the update";
        log.line("php in the jail: " + v.output().lines().filter(l -> l.startsWith("PHP ")).findFirst().orElse(""));
        return null;
    }

    /** The update snapshots beyond the last KEEP destroyed. */
    static void prune(String version, PhpJails.Log log) {
        String ds = dataset(version);
        List<Snapshot> all = snapshots(version);
        for (int i = 0; i < all.size() - KEEP; i++)
            step(log, Duration.ofMinutes(2), null, "/sbin/zfs", "destroy", ds + "@" + all.get(i).name());
    }

    // ---------- a release upgrade (part b) ----------

    /** "15.1-RELEASE" as {15, 1}, or null. Pure. */
    static int[] releaseNumber(String release) {
        Matcher m = Pattern.compile("([0-9]+)\\.([0-9]+)-RELEASE").matcher(release == null ? "" : release);
        return m.matches() ? new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))} : null;
    }

    /**
     * The panel's freebsd-update configuration for a jail's release upgrade, from the server's own (its key and its
     * server): the world only (a jail has no kernel nor sources), the files of /etc, /var and /root updated only where
     * the panel did not change them, and nothing merged. freebsd-update asks about a merge on /dev/tty (its editor, its
     * "Does this look reasonable"), which the panel does not have, and the upgrade would stop there; the files the panel
     * changed in a jail (rc.conf, crontab, passwd with the sites' users) stay as they are. Pure.
     */
    static String upgradeConf(String serverConf) {
        StringBuilder sb = new StringBuilder("# Written by DaemoxCP Web (PHP-JAILS.md stage 6b): a PHP jail's release upgrade, nothing merged.\n");
        for (String l : serverConf.split("\n")) {
            String t = l.strip();
            if (t.matches("KeyPrint [0-9a-f]{64}") || t.matches("ServerName [A-Za-z0-9.-]{1,253}")) sb.append(t).append('\n');
        }
        sb.append("Components world\n")
                .append("IgnorePaths\n")
                .append("IDSIgnorePaths /usr/share/man/cat\nIDSIgnorePaths /usr/share/man/whatis\nIDSIgnorePaths /var/db/locate.database\nIDSIgnorePaths /var/log\n")
                .append("UpdateIfUnmodified /etc/ /var/ /root/ /.cshrc /.profile\n");
        return sb.toString();
    }

    /** Where the server's freebsd-update configuration is read; tests point it elsewhere. */
    static java.nio.file.Path serverConf = java.nio.file.Path.of("/etc/freebsd-update.conf");

    /**
     * The jail upgraded to the server's release (PHP-JAILS.md stage 6, part b): null when done, otherwise why not, the
     * jail put back to its snapshot. The server first: only a jail on an older release than the server's is upgraded.
     * freebsd-update -r with the panel's configuration (nothing merged), its questions about the components answered,
     * then installed until it has nothing left; across a major version the packages reinstalled for the new ABI
     * ({@code pkg -j upgrade -f}) before the last install takes the old libraries away; then the packages, PHP-FPM
     * reloaded, the sites and php checked as an update is. The caller holds the package turn.
     */
    public static synchronized String releaseUpgrade(String version, PhpJails.Log log) {
        return putBackIfItBreaks(() -> releaseUpgradeNow(version, log));
    }

    private static String releaseUpgradeNow(String version, PhpJails.Log log) {
        if (PhpJails.pkgName(version) == null || !PhpJails.present().contains(version)) return "PHP " + version + " has no jail here";
        if (!PhpJails.running(version)) return "PHP " + version + "'s jail is not running";
        String name = PhpJails.jailName(version), ds = dataset(version);
        if (ds == null) return "the server's / is not on ZFS: no snapshot, no upgrade";
        String jail = jailFreebsd(version), host = hostFreebsd();
        String jr = PhpJails.release(jail), hr = PhpJails.release(host);
        int[] jn = releaseNumber(jr), hn = releaseNumber(hr);
        if (jn == null || hn == null) return "the jail's or the server's FreeBSD is not a release (" + jail + ", " + host + ")";
        if (jn[0] > hn[0] || (jn[0] == hn[0] && jn[1] >= hn[1])) return "the jail runs " + jr + " and the server " + hr + ": no release upgrade to make";
        boolean major = jn[0] != hn[0];
        java.nio.file.Path conf = java.nio.file.Path.of(PhpJails.workDirectory(), "freebsd-update-jails.conf");
        try {
            java.nio.file.Files.createDirectories(conf.getParent());
            AtomicReplace.text(conf, upgradeConf(FileText.read(serverConf)), "rw-------");
        } catch (java.io.IOException e) {
            return "the panel's freebsd-update configuration was not written: " + e.getMessage();
        }

        String snap = PREFIX + STAMP.format(now.get());
        log.line("== PHP " + version + "'s jail: " + jr + " -> " + hr + (major ? " (a major version: its packages reinstalled)" : "") + "; snapshot " + ds + "@" + snap);
        if (!step(log, Duration.ofMinutes(2), null, "/sbin/zfs", "snapshot", "-o", POOLS_PROPERTY + "=" + (poolsNow(version).isEmpty() ? "-" : poolsNow(version)), ds + "@" + snap))
            return "the snapshot was not taken: nothing changed";
        begun(version, snap);
        Map<String, String> env = Map.of("PAGER", "cat", "PATH", Shell.fullPath());
        String why = null;
        // Its questions on the components are read from its input: answered yes (the configuration names only the world).
        log.line("$ freebsd-update -f " + conf + " -j " + name + " -r " + hr + " --not-running-from-cron upgrade");
        Shell.Result up = upgradeRunner.run(Duration.ofMinutes(90), env, "y\ny\ny\ny\ny\n", "/usr/sbin/freebsd-update", "-f", conf.toString(), "-j", name,
                "-r", hr, "--not-running-from-cron", "upgrade");
        if (!up.outputTrim().isEmpty()) log.line(up.outputTrim());
        if (!up.success()) why = "freebsd-update upgrade failed";
        for (int round = 1; why == null && round <= 4; round++) {
            log.line("$ freebsd-update -f " + conf + " -j " + name + " install (" + round + ")");
            Shell.Result in = runner.run(Duration.ofMinutes(60), env, "/usr/sbin/freebsd-update", "-f", conf.toString(), "-j", name, "install");
            if (!in.outputTrim().isEmpty()) log.line(in.outputTrim());
            if (in.output().contains("No updates are available to install")) break;
            if (!in.success()) { why = "freebsd-update install failed"; break; }
            // Across a major version the packages are built for the new ABI: reinstalled before the old libraries go.
            if (major && round == 1 && !step(log, Duration.ofMinutes(60), null, "/usr/sbin/pkg", "-j", name, "upgrade", "-f", "-y"))
                why = "the packages were not reinstalled for the new version";
        }
        if (why == null) {
            String after = jailFreebsd(version);
            log.line("the jail's FreeBSD: " + after + ", the server's: " + host);
            if (!hr.equals(PhpJails.release(after))) why = "the jail runs " + after + ", not " + hr;
            else if (!after.equals(host)) {
                // The new release's patches, to the server's level.
                if (!step(log, Duration.ofMinutes(30), env, "/usr/sbin/freebsd-update", "-j", name, "--not-running-from-cron", "fetch")) why = "freebsd-update fetch failed";
                else {
                    runner.run(Duration.ofMinutes(30), env, "/usr/sbin/freebsd-update", "-j", name, "install");
                    if (!jailFreebsd(version).equals(host)) why = "the jail runs " + jailFreebsd(version) + ", not the server's " + host;
                }
            }
        }
        if (why == null) {
            step(log, Duration.ofSeconds(CatalogRefresh.LIMIT_SECONDS), null, "/usr/sbin/pkg", "-j", name, "update", "-q");
            List<String> pkgs = pendingUpgrades(run(Duration.ofMinutes(5), "/usr/sbin/pkg", "-j", name, "upgrade", "-n", "-U"));
            if (pkgs == null) why = NOT_READ;
            else if (!pkgs.isEmpty() && !step(log, Duration.ofMinutes(60), null, "/usr/sbin/pkg", "-j", name, "upgrade", "-y")) why = "pkg upgrade failed";
        }
        if (why == null) why = reloadAndCheck(version, log);
        if (why != null) {
            log.line("NOT upgraded: " + why + ". PHP " + version + "'s jail goes back to " + snap);
            String back = rollBack(version, snap, true, log);
            over();
            return why + (back == null ? " (put back to before the upgrade)" : "; NOT put back: " + back);
        }
        over();
        prune(version, log);
        log.line("== DONE: PHP " + version + "'s jail runs " + jailFreebsd(version) + ", as the server; the way back: " + snap);
        LOGGER.info("[JailUpdates] DONE: PHP " + version + "'s jail upgraded to " + hr);
        return null;
    }

    /** What runs freebsd-update with its answers on its input; tests replace it. */
    interface InputRunner { Shell.Result run(Duration timeout, Map<String, String> environment, String input, String... cmd); }
    static InputRunner upgradeRunner = (t, env, input, cmd) -> Shell.runWithEnvironmentAndInput(t, env, input, cmd);

    // ---------- the way back ----------

    /** The jail back to one of its update snapshots, by hand: null when done, otherwise why not. */
    public static synchronized String rollback(String version, String snapshot, PhpJails.Log log) {
        if (PhpJails.pkgName(version) == null || !PhpJails.present().contains(version)) return "PHP " + version + " has no jail here";
        if (snapshot == null || !SNAPSHOT_NAME.matcher(snapshot).matches()) return "not an update snapshot of the panel's";
        return rollBack(version, snapshot, false, log);
    }

    /**
     * Stopped, rolled back, started; the sites' crontabs kept. {@code inUpdate}: right after a failed step, when nothing
     * else can have changed (the sites' check is still made).
     */
    static String rollBack(String version, String snapshot, boolean inUpdate, PhpJails.Log log) {
        String ds = dataset(version), name = PhpJails.jailName(version);
        Snapshot s = snapshots(version).stream().filter(x -> x.name().equals(snapshot)).findFirst().orElse(null);
        if (ds == null || s == null) return "no snapshot " + snapshot + " of PHP " + version + "'s jail";
        if (!s.pools().equals(poolsNow(version)))
            return "the sites in PHP " + version + "'s jail changed since " + snapshot + " (then: " + (s.pools().isEmpty() ? "none" : s.pools())
                    + "; now: " + (poolsNow(version).isEmpty() ? "none" : poolsNow(version)) + "): going back would take a site's pool and user away";
        // The sites' crontabs are theirs, not the jail's: read now, put back after.
        Map<String, String> crontabs = new TreeMap<>();
        for (String user : PhpJails.pools(version)) {
            try {
                String t = JailCron.read(version, user);
                if (t != null) crontabs.put(user, t);
            } catch (java.io.IOException e) {
                log.line("the crontab of " + user + " not read: " + e.getMessage());
            }
        }
        log.line("== PHP " + version + "'s jail back to " + snapshot + (inUpdate ? "" : " (by hand)"));
        List<HandEdits.Place> ours = JailCron.ours(version);
        step(log, Duration.ofMinutes(2), null, "/usr/sbin/service", "jail", "onestop", name);
        boolean rolled = step(log, Duration.ofMinutes(5), null, "/sbin/zfs", "rollback", "-r", ds + "@" + snapshot);
        step(log, Duration.ofMinutes(2), null, "/usr/sbin/service", "jail", "onestart", name);
        if (!PhpJails.running(version)) return "the jail did not start again after the rollback";
        if (!rolled) return "zfs rollback failed (the jail runs as it was)";
        ours.forEach(HandEdits::again);
        for (Map.Entry<String, String> c : crontabs.entrySet()) {
            try {
                if (!c.getValue().equals(JailCron.read(version, c.getKey()))) {
                    JailCron.ensureAllow(version);
                    JailCron.install(version, c.getKey(), c.getValue());
                    log.line("the crontab of " + c.getKey() + " kept as it was before the rollback");
                }
            } catch (java.io.IOException e) {
                log.line("the crontab of " + c.getKey() + " NOT put back: " + e.getMessage());
            }
        }
        for (String pool : PhpJails.pools(version))
            if (!SitePhp.waitSocket(SitePhp.socket(version, pool))) return "the socket of " + pool + " did not answer after the rollback";
        log.line("== DONE: PHP " + version + "'s jail is as it was at " + snapshot + "; its FreeBSD: " + jailFreebsd(version));
        LOGGER.info("[JailUpdates] DONE: PHP " + version + "'s jail rolled back to " + snapshot);
        return null;
    }
}
