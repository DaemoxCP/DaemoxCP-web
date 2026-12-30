package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One jail per PHP version (PHP-JAILS.md stage 1, 30/11/2026): made, checked and removed by the panel, as root.
 *
 * <p>On FreeBSD the PHP packages of two versions conflict (lang/phpXY: CONFLICTS_INSTALL php[0-9][0-9]): one system,
 * one PHP. So each version the sites may choose gets a thick jail of its own: a whole FreeBSD userland in a ZFS dataset
 * of its own ({@code <pool>/daemoxcp_php/phpXY}, at {@code /usr/local/daemoxcp_php/phpXY}), the version's official
 * packages inside, started at every boot by rc ({@code /etc/jail.conf.d/daemoxcp_phpXY.conf}, {@link PhpJailsService}).
 *
 * <p>Measured on the VM (PHP-JAILS.md section 3): the release's base.txz, checked against its signed MANIFEST, extracted, then
 * patched to the host's level with {@code freebsd-update -b ... --currently-running}; a jail's FreeBSD may not be newer
 * than the host's. PHP with {@code pkg -j}. PHP-FPM's package installs an example pool listening on 127.0.0.1:9000,
 * which in a jail sharing the host's addresses would listen on the host's loopback: removed, and PHP-FPM stays off until
 * a site's pool is there (stage 2).
 *
 * <p>The versions offered (the owner's choice 3 of 30/11): the two newest final versions in FreeBSD's repository (a
 * release candidate is not one), and any version whose jail is there. A making that fails leaves nothing: what it did
 * is undone, the dataset destroyed only when nothing is mounted under it. A removal is refused while a site's pool or a
 * mount (a site's folder) is in the jail.
 */
public final class PhpJails {

    private static final Logger LOGGER = Logger.getLogger(PhpJails.class.getName());

    private PhpJails() {}

    /** Where things are; tests point them elsewhere. */
    static String jailsRoot = "/usr/local/daemoxcp_php";
    static String confDir = "/etc/jail.conf.d";
    static String workDir = "/var/db/" + Product.SLUG + "/php-jails";
    static String hostIni = "/usr/local/etc/php.ini";
    /** Where rc writes each jail's console (its start and stop); tests point it elsewhere. */
    static String logDir = "/var/log";
    static final String PARENT = "daemoxcp_php";
    static final String DOWNLOAD = "https://download.freebsd.org/releases/";

    /** Commands, through one door the tests replace: (timeout, environment or null, command). */
    interface Runner { Shell.Result run(Duration timeout, Map<String, String> environment, String... cmd); }
    static Runner runner = (t, env, cmd) -> env == null ? Shell.run(t, cmd) : Shell.runWithEnvironment(t, env, cmd);

    static Shell.Result run(Duration t, String... cmd) { return runner.run(t, null, cmd); }

    /** The steps' log: the page's job and the log on disk. */
    public interface Log { void line(String s); }

    // ---------- names ----------

    /** "8.4" for "php84", null if it is not one. Pure. */
    static String version(String pkg) {
        Matcher m = Pattern.compile("php([0-9])([0-9]{1,2})").matcher(pkg == null ? "" : pkg);
        return m.matches() ? m.group(1) + "." + m.group(2) : null;
    }

    /** "php84" for "8.4", null if it is not a version. Pure. */
    static String pkgName(String version) {
        return version != null && version.matches("[0-9]\\.[0-9]{1,2}") ? "php" + version.replace(".", "") : null;
    }

    static String jailName(String version) { return "daemoxcp_" + pkgName(version); }

    /** What to write after sysrc for the jails with PHP to start with the server; empty when they do. */
    static String missingAtBoot() {
        String missing = AtBoot.missing(PhpJailsService.NAME);
        return missing == null ? "" : missing;
    }

    /** The jail's console log, as its configuration names it. */
    static String consoleLog(String version) { return logDir + "/jail_console_" + jailName(version) + ".log"; }

    /** Root's folder for the downloads and the jobs' logs. */
    public static String workDirectory() { return workDir; }
    static Path path(String version) { return Path.of(jailsRoot, pkgName(version)); }
    static Path conf(String version) { return Path.of(confDir, jailName(version) + ".conf"); }
    static Path fstab(String version) { return Path.of(confDir, jailName(version) + ".fstab"); }

    /** A package's version is a final release: digits and dots, with the port's revision and epoch (8.4.28_1,1). Pure. */
    static boolean finalRelease(String v) {
        return v != null && v.matches("[0-9]+\\.[0-9]+\\.[0-9]+(_[0-9]+)?(,[0-9]+)?");
    }

    /**
     * The versions offered, from {@code pkg rquery '%n %v'} on the phpXY packages: the two newest final ones, plus
     * the given ones (whose jails are there), newest first. Pure.
     */
    static List<String> offered(String rqueryOutput, java.util.Collection<String> present) {
        TreeSet<String> finals = new TreeSet<>(PhpJails::compare);
        for (String l : rqueryOutput.split("\n")) {
            String[] f = l.trim().split("\\s+");
            if (f.length != 2) continue;
            String v = version(f[0]);
            if (v != null && finalRelease(f[1])) finals.add(v);
        }
        TreeSet<String> out = new TreeSet<>(PhpJails::compare);
        int n = 0;
        for (String v : finals.descendingSet()) if (n++ < 2) out.add(v);
        for (String v : present) if (pkgName(v) != null) out.add(v);
        return new ArrayList<>(out.descendingSet());
    }

    static int compare(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        int c = Integer.compare(Integer.parseInt(x[0]), Integer.parseInt(y[0]));
        return c != 0 ? c : Integer.compare(Integer.parseInt(x[1]), Integer.parseInt(y[1]));
    }

    // ---------- the host ----------

    /** "15.1-RELEASE" from "15.1-RELEASE-p7"; null for anything but a release. Pure. */
    static String release(String freebsdVersion) {
        Matcher m = Pattern.compile("([0-9]+\\.[0-9]+-RELEASE)(-p[0-9]+)?").matcher(freebsdVersion == null ? "" : freebsdVersion.trim());
        return m.matches() ? m.group(1) : null;
    }

    /** The release's folder on download.freebsd.org: "arm64/aarch64/15.1-RELEASE/". Pure. */
    static String releaseFolder(String machine, String processor, String release) {
        return machine + "/" + processor + "/" + release + "/";
    }

    /** base.txz's SHA-256 in the release's MANIFEST (name, hash, ...: tab separated); null if it is not there. Pure. */
    static String manifestHash(String manifest) {
        for (String l : manifest.split("\n")) {
            String[] f = l.split("\t");
            if (f.length >= 2 && f[0].equals("base.txz") && f[1].matches("[0-9a-f]{64}")) return f[1];
        }
        return null;
    }

    /** The ZFS pool of the dataset mounted at /, or null when / is not on ZFS. */
    static String pool() {
        Shell.Result r = run(Duration.ofSeconds(15), "/sbin/zfs", "list", "-H", "-o", "name", "/");
        if (!r.success() || r.outputTrim().isEmpty() || r.outputTrim().contains("\n")) return null;
        String ds = r.outputTrim();
        return ds.matches("[A-Za-z0-9_.:-]+(/[A-Za-z0-9_.:-]+)*") ? ds.split("/")[0] : null;
    }

    static String dataset(String pool, String version) { return pool + "/" + PARENT + "/" + pkgName(version); }

    // ---------- the jail's files ----------

    /** The jail's configuration: written when it is made, and only then. */
    static HandEdits.Place place(String version) {
        return HandEdits.Place.whole("jail:" + version, conf(version), () -> jailConf(version), () -> {
            try {
                if (!jailConf(version).equals(HandEdits.text(conf(version)))) AtomicReplace.text(conf(version), jailConf(version), "rw-r--r--");
            } catch (IOException e) {
                LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(e), "[PhpJails] " + conf(version) + " not written: " + e.getMessage());
            }
        }).shownOnly();
    }

    /** The jail's configuration for /etc/jail.conf.d. Pure. */
    static String jailConf(String version) {
        String n = jailName(version);
        return "# Made by DaemoxCP Web (PHP-JAILS.md): PHP " + version + " for the sites that choose it.\n"
                + n + " {\n"
                + "    path = \"" + path(version) + "\";\n"
                + "    host.hostname = \"" + n.replace('_', '-') + "\";\n"
                + "    ip4 = inherit;\n"
                + "    ip6 = inherit;\n"
                + "    mount.devfs;\n"
                + "    devfs_ruleset = 4;\n"
                + "    enforce_statfs = 2;\n"
                + "    exec.clean;\n"
                + "    exec.start = \"/bin/sh /etc/rc\";\n"
                + "    exec.stop = \"/bin/sh /etc/rc.shutdown jail\";\n"
                + "    exec.consolelog = \"" + consoleLog(version) + "\";\n"
                + "    mount.fstab = \"" + fstab(version) + "\";\n"
                + "    persist;\n"
                + "}\n";
    }

    /** The jail's own rc.conf: no mail daemon, syslogd without the network, PHP-FPM off until a site is there. Pure. */
    static String jailRcConf() {
        return "# Made by DaemoxCP Web (PHP-JAILS.md).\n"
                + "sendmail_enable=\"NONE\"\n"
                + "syslogd_flags=\"-ss\"\n"
                + "cron_enable=\"YES\"\n"
                + "php_fpm_enable=\"NO\"\n";
    }

    /** The host's PHP extension packages ("php84-mbstring") as the suffixes a version adds to its name. Pure. */
    static List<String> extensionSuffixes(String pkgQueryOutput) {
        TreeSet<String> s = new TreeSet<>();
        for (String l : pkgQueryOutput.split("\n")) {
            Matcher m = Pattern.compile("php[0-9]{2,3}-([a-z0-9_]+(-[a-z0-9_]+)*)").matcher(l.trim());
            if (m.matches()) s.add(m.group(1));
        }
        return new ArrayList<>(s);
    }

    // ---------- what there is ----------

    /**
     * The versions whose jail is ready, from the panel's configurations in /etc/jail.conf.d: one still being made, or whose
     * making was interrupted ({@link #making}), is not one a site may use yet.
     */
    static List<String> present() {
        List<String> out = new ArrayList<>();
        Path d = Path.of(confDir);
        if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) return out;
        try (var s = Files.list(d)) {
            for (Path p : s.toList()) {
                Matcher m = Pattern.compile("daemoxcp_(php[0-9]{2,3})\\.conf").matcher(p.getFileName().toString());
                if (m.matches() && version(m.group(1)) != null && !Files.exists(making(version(m.group(1))), LinkOption.NOFOLLOW_LINKS))
                    out.add(version(m.group(1)));
            }
        } catch (IOException e) {
            LOGGER.warning("[PhpJails] " + d + " not listed: " + e.getMessage());
        }
        out.sort(PhpJails::compare);
        return out;
    }

    /**
     * The mark of a jail being made: there from before its dataset until it is ready, or until all of it is undone. The
     * program that makes it holds the file's lock, which the system drops when that program ends, however it ends: a mark
     * nobody holds is a making a cut connection, a power cut or a kill stopped halfway. Beside the jail's configuration,
     * where every part of the panel can see it, not in the work folder, which only root enters.
     *
     * <p>23/12/2026, an installation on the VM with the terminal's connection cut while the base was downloaded: the
     * dataset it had made was "there already, not the panel's: left alone" for every later try, and PHP could not be
     * installed any more. Cut later, with the configuration written and PHP not installed yet, the jail counted as ready.
     */
    static Path making(String version) { return Path.of(confDir, jailName(version) + ".making"); }

    /**
     * True for a jail with its configuration and FreeBSD's base but no PHP in it, and no site's: what a making of the
     * panel's before 1.0.4 left when it was interrupted that late. A jail whose dataset is not mounted is not one: its
     * folder is empty, FreeBSD's included.
     */
    static boolean withoutPhp(String version) {
        Path p = path(version);
        return Files.isDirectory(p.resolve("etc"), LinkOption.NOFOLLOW_LINKS) && Files.notExists(p.resolve("usr/local/sbin/php-fpm"), LinkOption.NOFOLLOW_LINKS)
                && pools(version).isEmpty();
    }

    /** Why the version's dataset is not to be taken down as an unfinished one; null when it is not there, or nothing of a site's is in it. */
    private static String mustStay(String version, String ds) {
        if (!datasetThere(ds)) return null;
        if (!"yes".equals(run(Duration.ofSeconds(15), "/sbin/zfs", "get", "-H", "-o", "value", "mounted", ds).outputTrim()))
            return ds + " is there and is not mounted, so what it holds is not known: left alone (mount it with \"zfs mount " + ds + "\", then try again)";
        List<String> sites = pools(version);
        return sites.isEmpty() ? null : ds + " is there already with the PHP of " + sites + ", and its configuration is not: left alone";
    }

    /** The lock on a mark, held until closed; {@code found}: it was there, left by a making that was interrupted. */
    record Mark(Path file, java.nio.channels.FileChannel channel, boolean found) implements AutoCloseable {
        /** Taken, made if it is not there; null when another program holds it, or has just finished with it. */
        static Mark take(Path file) throws IOException { return take(file, true); }

        /** Taken if it is there; null when it is not, or another program holds it. */
        static Mark takeExisting(Path file) throws IOException { return take(file, false); }

        private static Mark take(Path file, boolean make) throws IOException {
            java.nio.channels.FileChannel c;
            boolean found;
            while (true) {
                try {
                    c = java.nio.channels.FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    found = true;
                    break;
                } catch (java.nio.file.NoSuchFileException e) {
                    if (!make) return null;
                }
                try {
                    c = java.nio.channels.FileChannel.open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                    found = false;
                    break;
                } catch (java.nio.file.FileAlreadyExistsException e) {
                    // made by another program between the two: it is looked at like one that was there
                }
            }
            boolean taken = false;
            try {
                taken = c.tryLock() != null && still(file, c);
            } catch (java.nio.channels.OverlappingFileLockException e) {
                // held by this same program
            } finally {
                if (!taken) c.close();
            }
            return taken ? new Mark(file, c, found) : null;
        }

        /**
         * Whether the file locked is the one that has the name now: the program that held it removes it when the jail is
         * ready, and the lock of a removed file would say "interrupted" of a jail just finished. Asked by giving the
         * locked one a length of its own (a hole, no space on the disk) and looking at the length by name. Never by
         * opening the file: the system drops a program's locks on a file as soon as it closes any opening of it, and a
         * jail being made would be anybody's to take down.
         */
        private static boolean still(Path file, java.nio.channels.FileChannel c) throws IOException {
            long mine = 1 + new java.security.SecureRandom().nextLong(1L << 40);
            c.truncate(0);
            c.write(java.nio.ByteBuffer.wrap(new byte[] { '\n' }), mine - 1);
            try {
                return Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).size() == mine;
            } catch (java.nio.file.NoSuchFileException e) {
                return false;
            }
        }

        @Override
        public void close() throws IOException { channel.close(); }
    }

    /**
     * The jails whose making was interrupted, taken down, so that the version can be asked for again: what was done, one
     * line each. One being made right now, by this program or by another, is left to it.
     */
    static synchronized List<String> removeInterrupted(Log log) {
        List<String> out = new ArrayList<>();
        Path d = Path.of(confDir);
        if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) return out;
        List<String> versions = new ArrayList<>();
        try (var s = Files.list(d)) {
            for (Path p : s.toList()) {
                Matcher m = Pattern.compile("daemoxcp_(php[0-9]{2,3})\\.making").matcher(p.getFileName().toString());
                if (m.matches() && version(m.group(1)) != null) versions.add(version(m.group(1)));
            }
        } catch (IOException e) {
            return List.of(d + " not listed: " + e.getMessage());
        }
        for (String v : versions) {
            try (Mark mark = Mark.takeExisting(making(v))) {
                if (mark == null) continue;
                // A site's PHP is never in a jail being made: this one is ready, whatever the mark says.
                if (!pools(v).isEmpty()) {
                    Files.deleteIfExists(making(v));
                    continue;
                }
                String pool = pool();
                String r = pool == null ? "the system is not on ZFS" : mustStay(v, dataset(pool, v));
                if (r == null) r = takeDown(v, dataset(pool, v), log);
                if (r == null) Files.deleteIfExists(making(v));
                out.add("PHP " + v + ": " + (r == null ? "removed" : "NOT removed: " + r));
            } catch (IOException e) {
                out.add("PHP " + v + ": NOT removed: " + e.getMessage());
            }
        }
        return out;
    }

    /** True when the jail runs (jls). */
    static boolean running(String version) {
        return run(Duration.ofSeconds(10), "/usr/sbin/jls", "-j", jailName(version), "jid").success();
    }

    /** The mounts below the jail's folder ("mount -p": device, mount point...). */
    static List<String> mountsBelow(String version) {
        List<String> out = new ArrayList<>();
        Shell.Result r = run(Duration.ofSeconds(10), "/sbin/mount", "-p");
        String base = path(version) + "/";
        for (String l : r.output().split("\n")) {
            String[] f = l.trim().split("\\s+");
            if (f.length >= 2 && f[1].startsWith(base)) out.add(f[1]);
        }
        return out;
    }

    /** The sites' pools in the jail (stage 2): any pool file but PHP-FPM's example (read without following a link). */
    static List<String> pools(String version) {
        List<String> out = new ArrayList<>();
        Path d = path(version).resolve("usr/local/etc/php-fpm.d");
        if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) return out;
        try {
            for (JailFiles.Entry e : JailFiles.list(path(version), d, n -> n.endsWith(".conf") && !n.equals("www.conf")))
                if (e.file()) out.add(e.name().substring(0, e.name().length() - 5));
        } catch (IOException e) {
            out.add("?");
        }
        return out;
    }

    // ---------- making ----------

    /** One step: the command, its output, and whether it worked. */
    static boolean step(Log log, Duration t, Map<String, String> env, String... cmd) {
        log.line("$ " + String.join(" ", cmd));
        Shell.Result r = runner.run(t, env, cmd);
        if (!r.outputTrim().isEmpty()) log.line(r.outputTrim());
        if (r.timedOut()) log.line("(timed out after " + t.toSeconds() + " s)");
        return r.success();
    }

    /** How many times base.txz's download is tried: the first, then taken up where it stopped. */
    static final int DOWNLOAD_ATTEMPTS = 3;

    /** Why no jail is made on a server without FreeBSD's newest patches; the page says it in its own words (said). */
    static final String PATCHES_FIRST = "the server is behind FreeBSD's newest patches, and a new jail starts from them: a jail may not be newer than the server";

    /**
     * Is that FreeBSD (the jail's, or the one the server's last check for patches found) the server's release with newer
     * patches? Then the jail would come out newer than the server. Pure.
     */
    static boolean newerThanHost(String host, String other) {
        Integer h = JailUpdates.patch(host), o = JailUpdates.patch(other);
        return h != null && o != null && release(host).equals(release(other)) && o > h;
    }

    /**
     * No new jail until the server has FreeBSD's newest patches, as the last look for them found, a jail's making included
     * (it leaves its list there). The menu and the check of the installation say it: to repeat the step is not enough.
     */
    public static boolean serverBehind() {
        return newerThanHost(run(Duration.ofSeconds(10), "/bin/freebsd-version", "-u").outputTrim(),
                OsPatch.target(OsPatchSteps.read(OsPatchSteps.workDir.resolve("tag"))));
    }

    /** A reason of make() for the page: the one a person can do something about, in the page's language. */
    public static String said(String why) {
        return PATCHES_FIRST.equals(why) ? org.daemoxcp.web.i18n.I18n.tr("server.php.jails.patchesFirst") : why;
    }

    /**
     * Makes the version's jail: null when it is ready, otherwise why not (and nothing of it is left). The caller holds
     * the package turn (PackageQueue): it installs packages.
     */
    public static synchronized String make(String version, Log log) {
        if (pkgName(version) == null) return "not a PHP version: " + version;
        if (present().contains(version) && !withoutPhp(version)) return "PHP " + version + "'s jail is there already";
        try {
            Path work = Path.of(workDir);
            Files.createDirectories(work);
            Files.setPosixFilePermissions(work, PosixFilePermissions.fromString("rwx------"));
            Files.createDirectories(Path.of(confDir));
            try (Mark mark = Mark.take(making(version))) {
                if (mark == null) return "PHP " + version + "'s jail is being made right now by another program (the panel, or a terminal menu)";
                // Looked at again with the mark held: another program may have finished it between the two looks. By its
                // configuration: present() leaves out one with a mark, and this one has ours now.
                boolean configured = Files.isRegularFile(conf(version), LinkOption.NOFOLLOW_LINKS), unfinished = configured && withoutPhp(version);
                if (configured && !mark.found() && !unfinished) {
                    Files.deleteIfExists(making(version));
                    return "PHP " + version + "'s jail is there already";
                }
                boolean interrupted = unfinished || mark.found();
                boolean[] ours = {interrupted && pools(version).isEmpty()};
                String why = make(version, ours, log);
                // Whole only once it is on the disk: with the power gone in the next seconds its last files would be empty.
                if (why == null) Shell.run(Duration.ofMinutes(2), "/bin/sync");
                // Kept while something of an unfinished jail is there (undo said so): the next try, or start, removes it.
                // Never on what this making did not make: a mark means "to be removed".
                String pool = pool();
                if (why == null || !ours[0] || pool == null || !Files.exists(conf(version), LinkOption.NOFOLLOW_LINKS) && !datasetThere(dataset(pool, version)))
                    Files.deleteIfExists(making(version));
                return why;
            }
        } catch (IOException e) {
            log.line("error: " + e);
            return "error: " + e.getMessage();
        }
    }

    private static boolean datasetThere(String ds) {
        return run(Duration.ofSeconds(15), "/sbin/zfs", "list", "-H", "-o", "name", ds).success();
    }

    /** FreeBSD's package with the MANIFEST of every release, and where they are in it. */
    static final String MANIFESTS = "freebsd-release-manifests", MANIFESTS_FOLDER = "/usr/local/share/freebsd/MANIFESTS/";

    /**
     * What base.txz's SHA-256 must be, into {@code want[0]}; null when it is known, else why not. It is read in FreeBSD's
     * package of the releases' MANIFESTs, whose signature pkg checks (the package is downloaded, not installed): the
     * MANIFEST beside base.txz comes from the same server and nobody signs it, so it proves only a whole download. That
     * one is used, and the log says so, only for a release the package does not have yet.
     */
    private static String releaseHash(Path work, String url, String name, String[] want, Log log) throws Exception {
        AtomicReplace.removeLeftoverFolders(work, Pattern.compile("manifests-[0-9]{1,20}"), java.time.Instant.now());
        Path folder = Files.createTempDirectory(work, "manifests-"), manifest = work.resolve("MANIFEST");
        Files.deleteIfExists(manifest);
        try {
            // pkg fetch updates the server's catalog first, when it is old: that alone can take minutes.
            if (!step(log, Duration.ofSeconds(CatalogRefresh.LIMIT_SECONDS), Map.of("ASSUME_ALWAYS_YES", "yes", "PATH", Shell.fullPath()), "/usr/sbin/pkg", "fetch", "-y", "-o", folder.toString(), MANIFESTS))
                return "FreeBSD's signed list of the releases (the package " + MANIFESTS + ") was not downloaded";
            Path pkg;
            try (var files = Files.walk(folder)) {
                pkg = files.filter(f -> f.getFileName().toString().startsWith(MANIFESTS + "-") && Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)).findFirst().orElse(null);
            }
            if (pkg == null) return "pkg downloaded no " + MANIFESTS;
            List<String> held = runner.run(Duration.ofSeconds(60), null, "/usr/bin/tar", "-tf", pkg.toString()).output().lines().map(String::strip).toList();
            boolean signed = held.contains(MANIFESTS_FOLDER + name);
            if (signed) {
                want[0] = manifestHash(runner.run(Duration.ofSeconds(60), null, "/usr/bin/tar", "-xOf", pkg.toString(), MANIFESTS_FOLDER + name).output());
                log.line("base.txz's SHA-256 from FreeBSD's signed package " + MANIFESTS);
            } else {
                // An empty or damaged list is not "a release it does not have": then nothing is trusted.
                if (held.stream().noneMatch(l -> l.startsWith(MANIFESTS_FOLDER))) return MANIFESTS + " was not read";
                log.line(MANIFESTS + " does not have this release yet: its MANIFEST from the download server instead");
                if (!step(log, Duration.ofSeconds(120), null, "/usr/bin/fetch", "-q", "-o", manifest.toString(), url + "MANIFEST"))
                    return "the release's MANIFEST was not downloaded";
                want[0] = manifestHash(Files.readString(manifest, StandardCharsets.UTF_8));
            }
            return want[0] == null ? "base.txz is not in the release's MANIFEST" : null;
        } finally {
            Files.deleteIfExists(manifest);
            // Root's own folder, made above: nobody else can write in it.
            try (var files = Files.walk(folder)) {
                for (Path f : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(f);
            }
        }
    }

    /**
     * {@link #make(String, Log)}, with the version's mark held; {@code ours[0]}: what is there is an unfinished making's
     * (true when an earlier one left its mark), set as soon as this one makes something.
     */
    private static String make(String version, boolean[] ours, Log log) {
        String pkg = pkgName(version);
        String pool = pool();
        if (pool == null) return "the system is not on ZFS: a PHP jail needs a dataset of its own";
        String host = run(Duration.ofSeconds(10), "/bin/freebsd-version", "-u").outputTrim();
        String release = release(host);
        if (release == null) return "FreeBSD " + host + " is not a release: base.txz exists for releases only";
        // Known already from the last check for patches: said now, not after ten minutes of downloads (23/12/2026).
        if (newerThanHost(host, OsPatch.target(OsPatchSteps.read(OsPatchSteps.workDir.resolve("tag"))))) return PATCHES_FIRST;
        String machine = run(Duration.ofSeconds(10), "/usr/bin/uname", "-m").outputTrim();
        String processor = run(Duration.ofSeconds(10), "/usr/bin/uname", "-p").outputTrim();
        if (!machine.matches("[a-z0-9_]+") || !processor.matches("[a-z0-9_]+")) return "the machine's architecture was not read";
        String ds = dataset(pool, version);
        Path p = path(version);
        boolean created = false;
        try {
            log.line("== PHP " + version + ": a jail of its own (FreeBSD " + host + ", " + ds + ")");
            if (!run(Duration.ofSeconds(15), "/sbin/zfs", "list", "-H", "-o", "name", pool + "/" + PARENT).success()
                    && !step(log, Duration.ofSeconds(60), null, "/sbin/zfs", "create", "-o", "mountpoint=" + jailsRoot, "-o", "setuid=off",
                    pool + "/" + PARENT))
                return "the parent dataset was not made";
            if (ours[0] || datasetThere(ds)) {
                // Without a mark: a making of the panel's before 1.0.4 that was interrupted, unless it runs or a site's
                // PHP is in it (a jail that served sites and lost its configuration).
                String stay = mustStay(version, ds);
                if (stay == null && !ours[0] && running(version)) stay = ds + " is there already and its jail runs, without its configuration: left alone";
                if (stay != null) return stay;
                ours[0] = true;
                log.line("an earlier making of this jail was interrupted: what it left is removed first");
                String r = takeDown(version, ds, log);
                if (r != null) return r;
            }
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return p + " is there already: left alone";
            // setuid=off (NO_SETUID): see noSetuid.
            if (!step(log, Duration.ofSeconds(60), null, "/sbin/zfs", "create", "-o", "setuid=off", ds)) return "the dataset was not made";
            created = ours[0] = true;

            // FreeBSD's base, checked before root extracts anything of it.
            Path work = Path.of(workDir), base = work.resolve("base.txz");
            Files.deleteIfExists(base);
            String url = DOWNLOAD + releaseFolder(machine, processor, release);
            String[] want = { null };
            String noHash = releaseHash(work, url, machine + "-" + processor + "-" + release, want, log);
            if (noHash != null) return undo(version, ds, log, noHash);
            // A download that stalls (fetch gives up after 120 s without data: measured on the VM, 96 of its 156 MB) is
            // taken up where it stopped (fetch -r, on this make's own file, deleted above), twice at most; the hash below
            // is still what decides.
            boolean downloaded = false;
            for (int attempt = 1; !downloaded && attempt <= DOWNLOAD_ATTEMPTS; attempt++)
                downloaded = attempt == 1 ? step(log, Duration.ofMinutes(30), null, "/usr/bin/fetch", "-q", "-o", base.toString(), url + "base.txz")
                        : step(log, Duration.ofMinutes(30), null, "/usr/bin/fetch", "-r", "-q", "-o", base.toString(), url + "base.txz");
            if (!downloaded) return undo(version, ds, log, "base.txz was not downloaded");
            String got = sha256(base);
            log.line("base.txz SHA-256 " + got + (got.equals(want[0]) ? " = the MANIFEST's" : " != the MANIFEST's " + want[0]));
            if (!got.equals(want[0])) { Files.deleteIfExists(base); return undo(version, ds, log, "base.txz is not the release's: not extracted"); }
            if (!step(log, Duration.ofMinutes(15), null, "/usr/bin/tar", "-xf", base.toString(), "-C", p.toString(), "--unlink"))
                return undo(version, ds, log, "base.txz was not extracted");
            Files.deleteIfExists(base);
            Files.copy(Path.of("/etc/resolv.conf"), p.resolve("etc/resolv.conf"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            // A server that nobody gave a time zone has no such file, and is in UTC: the jail too.
            if (Files.isRegularFile(Path.of("/etc/localtime")))
                Files.copy(Path.of("/etc/localtime"), p.resolve("etc/localtime"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(p.resolve("etc/rc.conf"), jailRcConf(), StandardCharsets.UTF_8);
            readable(p);

            // Patched to the host's level: a jail's FreeBSD may not be newer than the host's, nor stay behind it.
            Map<String, String> env = Map.of("PAGER", "cat", "PATH", Shell.fullPath());
            if (!step(log, Duration.ofMinutes(30), env, "/usr/sbin/freebsd-update", "-b", p.toString(), "--currently-running", release,
                    "--not-running-from-cron", "fetch"))
                return undo(version, ds, log, "freebsd-update fetch failed");
            // Said before it runs: it takes minutes, and the log is what tells whoever waits what is being done.
            log.line("$ freebsd-update -b " + p + " --currently-running " + release + " install");
            Shell.Result install = runner.run(Duration.ofMinutes(30), env, "/usr/sbin/freebsd-update", "-b", p.toString(),
                    "--currently-running", release, "install");
            if (!install.outputTrim().isEmpty()) log.line(install.outputTrim());
            if (!install.success() && !install.output().contains("No updates are available to install"))
                return undo(version, ds, log, "freebsd-update install failed");
            String inJail = Files.isRegularFile(p.resolve("bin/freebsd-version")) ? run(Duration.ofSeconds(10), p.resolve("bin/freebsd-version").toString(), "-u").outputTrim() : "";
            log.line("the jail's FreeBSD: " + inJail + ", the host's: " + host);
            if (newerThanHost(host, inJail)) return undo(version, ds, log, PATCHES_FIRST);
            if (!inJail.equals(host)) return undo(version, ds, log, "the jail's FreeBSD is not the host's (" + inJail + ")");

            // Its configuration, then rc starts it at every boot.
            Files.writeString(fstab(version), "# Made by DaemoxCP Web: the folders of the sites on PHP " + version + " (PHP-JAILS.md stage 2).\n", StandardCharsets.UTF_8);
            Files.writeString(conf(version), jailConf(version), StandardCharsets.UTF_8);
            String service = PhpJailsService.install(true);
            if (service != null) return undo(version, ds, log, service);
            log.line("started with the server by " + PhpJailsService.script);
            if (!step(log, Duration.ofMinutes(2), null, "/usr/sbin/service", "jail", "onestart", jailName(version)) || !running(version))
                return undo(version, ds, log, "the jail did not start");

            // The host's repositories (its branch, quarterly or latest), then the catalogue: until it is fetched every
            // package looks missing (measured: PHP was installed without one extension).
            Path repos = Path.of("/usr/local/etc/pkg/repos");
            if (Files.isDirectory(repos, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(p.resolve("usr/local/etc/pkg/repos"));
                try (var s = Files.list(repos)) {
                    for (Path r : s.filter(x -> x.getFileName().toString().endsWith(".conf") && Files.isRegularFile(x)).toList())
                        Files.copy(r, p.resolve("usr/local/etc/pkg/repos").resolve(r.getFileName().toString()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            if (!step(log, Duration.ofSeconds(CatalogRefresh.LIMIT_SECONDS), Map.of("ASSUME_ALWAYS_YES", "yes", "PATH", Shell.fullPath()), "/usr/sbin/pkg", "-j", jailName(version), "update"))
                return undo(version, ds, log, "the packages' catalogue was not fetched in the jail");
            // PHP and the extensions of the reference (the server's PHP, else the default version's jail, else the
            // panel's own), as far as the version has them.
            Reference ref = reference(version);
            log.line("extensions and php.ini from " + ref.what());
            List<String> want2 = new ArrayList<>(List.of(pkg));
            List<String> missing = new ArrayList<>();
            for (String ext : extensionSuffixes(ref.packages())) {
                String n = pkg + "-" + ext;
                if (run(Duration.ofMinutes(2), "/usr/sbin/pkg", "-j", jailName(version), "rquery", "%n", n).outputTrim().equals(n)) want2.add(n);
                else missing.add(n);
            }
            if (!missing.isEmpty()) log.line("not in the repository for PHP " + version + ": " + String.join(", ", missing));
            List<String> cmd = new ArrayList<>(List.of("/usr/sbin/pkg", "-j", jailName(version), "install", "-y"));
            cmd.addAll(want2);
            if (!step(log, Duration.ofMinutes(30), Map.of("ASSUME_ALWAYS_YES", "yes", "PATH", Shell.fullPath()), cmd.toArray(new String[0])))
                return undo(version, ds, log, "PHP " + version + "'s packages were not installed");
            // A reload lets each request in flight end, up to 10 s (PhpFpmGraceful): before its first pool, tested with
            // php-fpm -t while the example pool is still there.
            try {
                if (PhpFpmGraceful.inJail(version, true))
                    log.line("php-fpm.conf: " + PhpFpmGraceful.DIRECTIVE + " = 10s");
            } catch (IOException e) {
                log.line("php-fpm.conf: " + PhpFpmGraceful.DIRECTIVE + " not set (" + e.getMessage() + ")");
            }
            // PHP-FPM's example pool would listen on 127.0.0.1:9000, the host's loopback here: removed before anything
            // starts PHP-FPM, which stays off until a site's pool is there.
            Files.deleteIfExists(p.resolve("usr/local/etc/php-fpm.d/www.conf"));
            // php.ini: the reference's, with the panel's settings and the owner's from the PHP page (memory, uploads,
            // time limits, the time zone, OPcache): the production template would give a site moved here 128M and 2 MB
            // uploads (measured on the VM).
            JailFiles.replace(p, p.resolve("usr/local/etc/php.ini"), ref.ini(), "rw-r--r--");
            log.line("php.ini from " + ref.what());
            Files.createDirectories(p.resolve("usr/local/etc/php"));
            Files.writeString(p.resolve("usr/local/etc/php/" + PhpIsolation.FILE), PhpIsolation.text(), StandardCharsets.UTF_8);
            readable(p);
            Shell.Result v = run(Duration.ofSeconds(30), "/usr/sbin/jexec", jailName(version), "/usr/local/bin/php", "-v");
            String first = v.outputTrim().split("\n")[0];
            log.line(first);
            if (!v.success() || !first.startsWith("PHP " + version + ".")) return undo(version, ds, log, "PHP " + version + " does not answer in its jail");
            // What matters is the modules, not the packages' names: PHP 8.5 has OPcache in its core, and no package for it.
            if (ref.modules() != null) {
                TreeSet<String> lack = modules(ref.modules());
                lack.removeAll(modules(run(Duration.ofSeconds(30), "/usr/sbin/jexec", jailName(version), "/usr/local/bin/php", "-m").output()));
                log.line(lack.isEmpty() ? "every module of " + ref.what() + " is in PHP " + version
                        : "modules of " + ref.what() + " that PHP " + version + " has not: " + String.join(", ", lack));
            }
            // Its cron as the panel keeps it (stage 5): the panel's system crontab and allow file now, not at the panel's
            // next start (measured: a jail made from the PHP page ran FreeBSD's periodic jobs until then).
            JailCron.madeAnew(version);
            List<String> cron = JailCron.ensureJail(version);
            if (!cron.isEmpty()) log.line("its cron: " + String.join(", ", cron));
            log.line("== DONE: PHP " + version + "'s jail is ready (" + jailName(version) + ", " + p + ")");
            LOGGER.info("[PhpJails] DONE: PHP " + version + "'s jail made (" + ds + ")");
            return null;
        } catch (Exception e) {
            log.line("error: " + e);
            return created ? undo(version, ds, log, "error: " + e.getMessage()) : "error: " + e.getMessage();
        }
    }

    /**
     * Where a new jail takes its extensions and php.ini from (PHP-JAILS.md stage 7): what it is, the packages' names
     * ("php84-mbstring", one a line), php.ini's text, and "php -m" (null when there is no PHP to ask).
     */
    record Reference(String what, String packages, String ini, String modules) {}

    /** The extensions the panel's installer gave the server's PHP, as the suffixes of a version's packages. */
    static final List<String> PANEL_EXTENSIONS = List.of("bcmath", "curl", "dom", "filter", "gd", "gmp", "iconv", "intl", "mbstring", "mysqli",
            "opcache", "pdo", "pdo_mysql", "pecl-rdkafka", "session", "xml", "zip", "zlib");

    /**
     * The php.ini the panel's installer gave the server's PHP, its time zone the server's (an IANA name, else UTC):
     * 256M of memory, 64 MB uploads, five minutes, errors logged and never shown, PHP's version not sent, OPcache on.
     * Nothing PHP 8.4 deprecates (VHOST-OVERHAUL.md stage 3): no E_STRICT, no session.sid_length (each said in the error log
     * at every start of the pool). Pure but for the server's time zone.
     */
    static String panelIni(String zone) {
        return "[PHP]\nengine = On\nshort_open_tag = Off\nprecision = 14\noutput_buffering = 4096\nzlib.output_compression = Off\n"
                + "implicit_flush = Off\nserialize_precision = -1\nzend.enable_gc = On\nzend.exception_ignore_args = On\nexpose_php = Off\n"
                + "max_execution_time = 300\nmax_input_time = 300\nmemory_limit = 256M\nerror_reporting = E_ALL & ~E_DEPRECATED\n"
                + "display_errors = Off\ndisplay_startup_errors = Off\nlog_errors = On\nerror_log = /var/log/php_errors.log\n"
                + "ignore_repeated_errors = Off\nreport_memleaks = On\nvariables_order = \"GPCS\"\nrequest_order = \"GP\"\n"
                + "register_argc_argv = Off\nauto_globals_jit = On\npost_max_size = 64M\ndefault_mimetype = \"text/html\"\n"
                + "default_charset = \"UTF-8\"\nenable_dl = Off\nfile_uploads = On\nupload_max_filesize = 64M\nmax_file_uploads = 20\n"
                + "allow_url_fopen = On\nallow_url_include = Off\ndefault_socket_timeout = 60\n\n"
                + "[Date]\ndate.timezone = " + zone + "\n\n"
                + "[Session]\nsession.save_handler = files\nsession.use_strict_mode = 1\nsession.use_cookies = 1\nsession.use_only_cookies = 1\n"
                + "session.name = PHPSESSID\nsession.auto_start = 0\nsession.cookie_lifetime = 0\nsession.cookie_path = /\n"
                + "session.cookie_httponly = 1\nsession.cookie_samesite = \"Lax\"\nsession.gc_probability = 1\nsession.gc_divisor = 1000\n"
                + "session.gc_maxlifetime = 3600\nsession.cache_limiter = nocache\nsession.cache_expire = 180\n\n"
                + "[MySQLi]\nmysqli.max_persistent = -1\nmysqli.allow_persistent = Off\nmysqli.max_links = -1\nmysqli.default_port = 3306\n\n"
                + "[opcache]\nopcache.enable = 1\nopcache.enable_cli = 0\nopcache.memory_consumption = 128\nopcache.interned_strings_buffer = 8\n"
                + "opcache.max_accelerated_files = 10000\nopcache.revalidate_freq = 2\nopcache.validate_timestamps = 1\n";
    }

    /** The server's time zone as an IANA name, else UTC. */
    static String serverZone() {
        String z = java.time.ZoneId.systemDefault().getId();
        return z.matches("[A-Za-z]+(/[A-Za-z0-9_+-]+){0,2}") && java.time.ZoneId.getAvailableZoneIds().contains(z) ? z : "UTC";
    }

    /**
     * The reference for a new jail of {@code making}: the server's PHP while it is installed; once it is gone (stage 7),
     * the default version's jail, where the owner's settings from the PHP page are, or another jail running; with none,
     * the panel's own: the extensions and php.ini its installer gave the server's PHP.
     */
    static Reference reference(String making) {
        if (!hostVersion().isEmpty()) {
            String ini = null;
            try {
                Path i = Path.of(hostIni);
                if (Files.isRegularFile(i)) ini = FileText.read(i);
            } catch (IOException e) {
                LOGGER.warning("[PhpJails] the server's php.ini not read: " + e.getMessage());
            }
            return new Reference("the server's PHP", run(Duration.ofSeconds(30), "/usr/sbin/pkg", "query", "%n").output(),
                    ini != null ? ini : panelIni(serverZone()), run(Duration.ofSeconds(30), "/usr/local/bin/php", "-m").output());
        }
        List<String> order = new ArrayList<>();
        order.add(defaultVersion());
        order.addAll(present());
        for (String v : order) {
            if (pkgName(v) == null || v.equals(making) || !present().contains(v) || !running(v)) continue;
            Path j = path(v), i = j.resolve("usr/local/etc/php.ini");
            String ini = null;
            try {
                if (JailFiles.isFile(j, i)) ini = JailFiles.read(j, i);
            } catch (IOException e) {
                LOGGER.warning("[PhpJails] PHP " + v + "'s php.ini not read: " + e.getMessage());
            }
            return new Reference("PHP " + v + "'s jail", run(Duration.ofSeconds(30), "/usr/sbin/pkg", "-j", jailName(v), "query", "%n").output(),
                    ini != null ? ini : panelIni(serverZone()), run(Duration.ofSeconds(30), "/usr/sbin/jexec", jailName(v), "/usr/local/bin/php", "-m").output());
        }
        StringBuilder pkgs = new StringBuilder();
        for (String e : PANEL_EXTENSIONS) pkgs.append("php00-").append(e).append('\n');
        return new Reference("the panel's own", pkgs.toString(), panelIni(serverZone()), null);
    }

    /** The modules "php -m" lists, lower case, without its headings. Pure. */
    static TreeSet<String> modules(String phpM) {
        TreeSet<String> out = new TreeSet<>();
        for (String l : phpM.split("\n")) {
            String m = l.trim();
            if (!m.isEmpty() && !m.startsWith("[")) out.add(m.toLowerCase(java.util.Locale.ROOT));
        }
        return out;
    }

    /**
     * The files of a jail the sites' PHP reads, rw-r--r-- (30/11/2026): written by the panel, whose umask is 077, they
     * came out rw-------, and measured on the VM a site's PHP could not read /etc/resolv.conf (no name resolved) nor
     * php.ini and the panel's PHP file (PHP from the command line, a site's cron, ran without them). Only regular files
     * of root's; what was changed, as paths.
     *
     * <p>And the folders on the way to them, rwxr-xr-x (28/12/2026): on a server with repositories of its own the panel
     * makes the jail's usr/local/etc before any package does, and it came out rwx------ (found on a real server: a site's
     * PHP from the command line had no php.ini and no extension, and the PHP page said each one was not loaded).
     */
    static List<String> readable(Path jail) throws IOException {
        List<String> changed = new ArrayList<>();
        for (String f : PASSABLE) {
            Path x = jail.resolve(f);
            try {
                if (JailFiles.folderPermissions(jail, x, "rwxr-xr-x")) changed.add(x + "/");
            } catch (IOException e) {
                LOGGER.warning("[PhpJails] " + x + " not checked: " + e.getMessage());
            }
        }
        for (String f : READABLE) {
            Path x = jail.resolve(f);
            // Through JailFiles: a link (on the way or in the file's place) is left alone, never followed.
            try {
                if (JailFiles.permissions(jail, x, "rw-r--r--")) changed.add(x.toString());
            } catch (IOException e) {
                LOGGER.warning("[PhpJails] " + x + " not checked: " + e.getMessage());
            }
        }
        return changed;
    }

    /**
     * The mount point, in the jail, of a host folder mounted at the same path (a site's public_html, tmp and site_logs,
     * MySQL's socket folder): each folder on the way made if missing and given the host's owner, group and rights, so the
     * jail sees the path as the host does (30/11/2026: made by the panel, whose umask is 077, they were root's alone, and
     * measured on the VM the sites' PHP in the jail answered "File not found." for every script, its user unable to pass
     * through /home and /home/panel). The mount point itself keeps its own owner: once mounted it is the host's folder.
     *
     * <p>Pinned (security review of 01/12/2026, F13, F31, F64): until then each folder was checked for a link and then
     * used by its path, by mount(8), mkdir, chown and chmod, and the jail's root could swap one for a link in between
     * and send them onto a folder of the host's. Now each folder on the way, from the jail's own root, is reached inside
     * the one before through descriptors (NativeFiles, never through a link), made with mkdirat if missing, and given the
     * system's flag sunlnk, which nobody in a jail may clear (allow.chflags is off: measured, rename, rmdir and chflags
     * all refused there). It is checked to be a folder before the flag (a link the jail's root put there is refused, not
     * pinned) and again once the flag is on, so from then on the path cannot change under the panel: mount(8) and
     * everything after it land where they were checked. A folder on the way where something is mounted already (another
     * file system than the jail's) is never flagged nor changed (that would be the mounted folder, the host's): the mount
     * point itself, mounted with this very host folder, is fine as it is (pinned before its mount, or by the start of a
     * release before this one); anything else is refused. What was made or changed, as paths.
     */
    static List<String> mountPoint(Path jail, Path hostFolder) throws IOException {
        if (!hostFolder.isAbsolute() || hostFolder.getNameCount() == 0) throw new IOException("not a folder to mount: " + hostFolder);
        List<String> changed = new ArrayList<>();
        Path host = hostFolder.getRoot(), at = jail;
        int n = hostFolder.getNameCount();
        NativeFiles.Fd folder;
        try {
            folder = NativeFiles.openTrusted(jail.toRealPath());
        } catch (NativeFiles.Failure f) {
            throw new IOException(jail + ": " + f.getMessage());
        }
        try {
            long dev = folder.stat().dev();
            for (int i = 0; i < n; i++) {
                String name = hostFolder.getName(i).toString();
                if (name.equals("..") || name.equals(".") || name.isEmpty()) throw new IOException("not a folder to mount: " + hostFolder);
                byte[] b = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                host = host.resolve(name);
                at = at.resolve(name);
                if (folder.makeFolder(b, 0700)) changed.add(at.toString());
                NativeFiles.Stat st;
                try (NativeFiles.Fd e = folder.entry(b)) {
                    if (e == null) throw new IOException(at + " is gone");
                    st = e.stat();
                }
                if (st.dev() != dev) {
                    if (i == n - 1 && mounted.test(hostFolder.toString(), at.toString())) return changed;
                    throw new IOException(at + ": something else is mounted there");
                }
                // A link (or anything but a folder) refused before the flag, which would pin what the jail's root put there.
                if (!st.folder()) throw new IOException(at + " is a link or not a folder");
                if (!st.pinned()) folder.flags(b, st.flags() | NativeFiles.SF_NOUNLINK);
                NativeFiles.Fd next;
                try (NativeFiles.Fd e = folder.entry(b)) {
                    if (e == null) throw new IOException(at + " is gone");
                    st = e.stat();
                    // Checked only now that it cannot be swapped any more.
                    if (!st.pinned()) throw new IOException(at + ": the flag sunlnk did not stay on");
                    if (!st.folder()) throw new IOException(at + " is a link or not a folder");
                    if (i < n - 1) {
                        PosixFileAttributes h = Files.readAttributes(host, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        int uid = NativeFiles.uid(h.owner().getName()), gid = NativeFiles.gid(h.group().getName());
                        int mode = modeOf(h.permissions());
                        if (uid < 0 || gid < 0) throw new IOException(host + "'s owner or group not known");
                        if (st.uid() != uid || st.gid() != gid || st.permissions() != mode) {
                            e.chown(uid, gid);
                            e.chmod(mode);
                            if (!changed.contains(at.toString())) changed.add(at.toString());
                        }
                    }
                    next = e.openFolder();
                }
                folder.close();
                folder = next;
            }
        } catch (NativeFiles.Failure f) {
            throw new IOException(at + ": " + f.getMessage());
        } finally {
            folder.close();
        }
        return changed;
    }

    /** rwxr-x--x and the like as a number. Pure. */
    static int modeOf(java.util.Set<java.nio.file.attribute.PosixFilePermission> p) {
        int m = 0;
        for (java.nio.file.attribute.PosixFilePermission x : p) m |= switch (x) {
            case OWNER_READ -> 0400; case OWNER_WRITE -> 0200; case OWNER_EXECUTE -> 0100;
            case GROUP_READ -> 040; case GROUP_WRITE -> 020; case GROUP_EXECUTE -> 010;
            case OTHERS_READ -> 04; case OTHERS_WRITE -> 02; case OTHERS_EXECUTE -> 01;
        };
        return m;
    }

    /**
     * True when {@code from} is mounted at {@code at} now (mount -p): after each mount the panel looks that it landed
     * where it was asked, the pinned path notwithstanding (F13, F31).
     */
    static java.util.function.BiPredicate<String, String> mounted = PhpJails::mountedAt;

    static boolean mountedAt(String from, String at) {
        for (String l : run(Duration.ofSeconds(10), "/sbin/mount", "-p").output().split("\n")) {
            String[] f = l.trim().split("\\s+");
            if (f.length >= 3 && f[0].equals(from) && f[1].equals(at) && f[2].equals("nullfs")) return true;
        }
        return false;
    }

    /** The mount points of the jail's fstab, the panel's lines (a host folder at the same path), checked again. */
    static List<String> mountPoints(String version) throws IOException {
        List<String> changed = new ArrayList<>();
        Path f = fstab(version);
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return changed;
        Path jail = path(version);
        for (String l : FileText.lines(f)) {
            String[] x = l.trim().split("\\s+");
            if (x.length < 3 || x[0].startsWith("#") || !x[2].equals("nullfs") || !x[0].startsWith("/")) continue;
            if (!x[1].equals(jail + x[0])) continue;
            changed.addAll(mountPoint(jail, Path.of(x[0])));
        }
        return changed;
    }

    /**
     * The jail's folders every user passes through, as on any FreeBSD: the ones the panel makes (its umask is 077), each
     * before what is in it. A folder the panel makes in a jail is here, or made with its rights (PhpJailsTest reads the source).
     */
    static final List<String> PASSABLE = List.of("usr/local/etc", "usr/local/etc/pkg", "usr/local/etc/pkg/repos", "usr/local/etc/php");

    /** The jail's files every user reads, as on any FreeBSD. */
    static final List<String> READABLE = List.of("etc/resolv.conf", "etc/localtime", "etc/rc.conf", "usr/local/etc/php.ini",
            "usr/local/etc/php/" + PhpIsolation.FILE, "usr/local/etc/php/zz-daemoxcp-mysql.ini");

    static String sha256(Path f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(f)) {
            byte[] b = new byte[1 << 16];
            for (int n; (n = in.read(b)) > 0; ) md.update(b, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /** What make did, undone; the reason given back. The dataset is destroyed only when nothing is mounted below it. */
    static String undo(String version, String ds, Log log, String why) {
        log.line("NOT made: " + why + ". Undoing what was done.");
        String r = takeDown(version, ds, log);
        log.line(r == null ? "undone: nothing of PHP " + version + "'s jail is left" : "NOT undone: " + r);
        return why + (r == null ? "" : "; and " + r);
    }

    /** How long a stopped jail may stay dying before the removal gives up, in seconds. */
    static final int DYING_WAIT = 120;
    /** A pause between two looks; tests make it nothing. */
    static java.util.function.LongConsumer pause = ms -> {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    };

    /** True when the jail is gone, not even dying ("jls -d" finds a dying jail by its name only in its list). */
    static boolean gone(String version) {
        for (String l : run(Duration.ofSeconds(10), "/usr/sbin/jls", "-d", "name").output().split("\n"))
            if (l.strip().equals(jailName(version))) return false;
        return true;
    }

    /**
     * The jail stopped, its dataset destroyed, then its configuration and rc entry removed; null when all of it is done.
     * A stopped jail stays "dying" for a while (its TCP connections closing; measured on the VM after a release upgrade:
     * the dataset "busy" right after the stop), holding its root: waited out first. The dataset goes before the
     * configuration, so that a failure leaves a jail the panel still knows (stopped, to be removed again), never a
     * dataset of nobody's.
     */
    static String takeDown(String version, String ds, Log log) {
        if (running(version)) step(log, Duration.ofMinutes(2), null, "/usr/sbin/service", "jail", "onestop", jailName(version));
        if (running(version)) step(log, Duration.ofMinutes(1), null, "/usr/sbin/jail", "-r", jailName(version));
        if (running(version)) return "the jail did not stop";
        List<String> left = mountsBelow(version);
        if (!left.isEmpty()) return "still mounted below " + path(version) + ": " + left + " (the dataset is not destroyed)";
        if (!gone(version)) {
            log.line("the jail is stopped and still dying (its connections closing): waited for, " + DYING_WAIT + " s at most");
            for (int i = 0; i < DYING_WAIT && !gone(version); i++) pause.accept(1000);
            if (!gone(version)) return "the jail is stopped but still dying after " + DYING_WAIT + " s: try again in a minute (nothing removed)";
        }
        if (run(Duration.ofSeconds(15), "/sbin/zfs", "list", "-H", "-o", "name", ds).success()
                && !step(log, Duration.ofMinutes(5), null, "/sbin/zfs", "destroy", "-r", ds))
            return ds + " was not destroyed (the jail is stopped, still the panel's: remove it again)";
        try {
            HandEdits.putAside(place(version));   // changed by hand, a copy of it stays
            Files.deleteIfExists(conf(version));
            Files.deleteIfExists(fstab(version));
            // Its console's log, which rc kept writing at each start and stop: nothing reads it once the jail is gone.
            Files.deleteIfExists(Path.of(consoleLog(version)));
            PhpJailsService.removeIfUnused();
        } catch (IOException e) {
            return "its configuration was not removed: " + e.getMessage();
        }
        return null;
    }

    /**
     * Removes the version's jail: null when it is gone, otherwise why not. Refused while a site's pool or a mount is in
     * it, and for the default version.
     */
    public static synchronized String remove(String version, String defaultVersion, Log log) {
        if (pkgName(version) == null) return "not a PHP version: " + version;
        if (!present().contains(version)) return "PHP " + version + " has no jail";
        if (version.equals(defaultVersion)) return "PHP " + version + " is the default version";
        List<String> sites = pools(version);
        if (!sites.isEmpty()) return "PHP " + version + " still serves " + sites;
        List<String> mounts = new ArrayList<>(mountsBelow(version));
        // The jail's own: its devfs, and MySQL's socket folder (read-only, SitePhp); a site's folder is not.
        mounts.removeIf(m -> m.equals(path(version) + "/dev") || m.equals(path(version) + MysqlSocket.folder()));
        if (!mounts.isEmpty()) return "still mounted in PHP " + version + "'s jail: " + mounts;
        String pool = pool();
        if (pool == null) return "the system is not on ZFS";
        log.line("== PHP " + version + "'s jail removed (" + jailName(version) + ")");
        String r = takeDown(version, dataset(pool, version), log);
        if (r == null) {
            log.line("== DONE: PHP " + version + "'s jail is gone");
            LOGGER.info("[PhpJails] DONE: PHP " + version + "'s jail removed");
        }
        return r;
    }

    /** Each version offered or present: its state, its FreeBSD and PHP, its sites. */
    public static List<Map<String, Object>> status() {
        List<String> present = present();
        String rq = run(Duration.ofMinutes(2), "/usr/sbin/pkg", "rquery", "-x", "%n %v", "^php[0-9]{2,3}$").output();
        List<Map<String, Object>> out = new ArrayList<>();
        for (String v : offered(rq, present)) {
            Map<String, Object> m = new TreeMap<>();
            m.put("version", v);
            // One without PHP (a making of before 1.0.4 that was interrupted) is to be installed, not a version to use.
            boolean there = present.contains(v) && !withoutPhp(v);
            boolean up = there && running(v);
            m.put("state", !there ? "absent" : up ? "ready" : "stopped");
            if (up) {
                m.put("freebsd", run(Duration.ofSeconds(10), "/usr/sbin/jexec", jailName(v), "/bin/freebsd-version", "-u").outputTrim());
                String php = run(Duration.ofSeconds(20), "/usr/sbin/jexec", jailName(v), "/usr/local/bin/php", "-r", "echo PHP_VERSION;").outputTrim();
                m.put("php", php.matches("[0-9.]+") ? php : "");
            }
            m.put("sites", there ? pools(v) : List.of());
            out.add(m);
        }
        return out;
    }

    /**
     * The jails' datasets without setuid (security review of 01/12/2026, F62). The jail's tree is under a path every
     * user of the host may cross (nginx, as www, reaches the pools' sockets in it), and the jail's root may make any file
     * of its own root's and setuid: with setuid on, whoever on the host ran it from the host's path became root. Nothing
     * the panel does in a jail needs a setuid program: PHP-FPM's master, cron, pkg and crontab -u start as root through
     * jexec. What a site's PHP loses in the jail: su, passwd, crontab, ping and mail through the local dma, none of
     * which it may use anyway (its mail goes through an external SMTP, port 25 is closed to it; its crontab is the
     * panel's to write). Made so, and at every start the jails made before are set so (zfs applies it at once).
     */
    static List<String> noSetuid() {
        List<String> changed = new ArrayList<>();
        String pool = pool();
        if (pool == null) return changed;
        List<String> sets = new ArrayList<>();
        if (run(Duration.ofSeconds(15), "/sbin/zfs", "list", "-H", "-o", "name", pool + "/" + PARENT).success()) sets.add(pool + "/" + PARENT);
        for (String v : present()) sets.add(dataset(pool, v));
        for (String ds : sets) {
            Shell.Result r = run(Duration.ofSeconds(15), "/sbin/zfs", "get", "-H", "-o", "value", "setuid", ds);
            if (!r.success() || r.outputTrim().equals("off")) continue;
            if (run(Duration.ofSeconds(30), "/sbin/zfs", "set", "setuid=off", ds).success()) changed.add(ds);
            else LOGGER.warning("[PhpJails] setuid NOT turned off on " + ds);
        }
        return changed;
    }

    /**
     * How long after the server's boot the check at start waits: at a boot rc starts the jails itself, maybe while the
     * panel starts. A later start (an upgrade, a restart of the panel) does not wait: its moves are then seen by the
     * upgrade, which waits for the end of the start's work (StartWork), instead of coming 90 seconds after it.
     */
    static Duration bootWait = Duration.ofSeconds(90);

    /** How long the server has been up (kern.boottime); zero when it cannot be read, so that the start waits. */
    static java.util.function.Supplier<Duration> sinceBoot = PhpJails::sinceBoot;

    static Duration sinceBoot() {
        Shell.Result r = Shell.run(Duration.ofSeconds(10), "/sbin/sysctl", "-n", "kern.boottime");
        Matcher m = Pattern.compile("\\{ sec = ([0-9]+),").matcher(r.success() ? r.output() : "");
        if (!m.find()) return Duration.ZERO;
        Duration up = Duration.between(java.time.Instant.ofEpochSecond(Long.parseLong(m.group(1))), java.time.Instant.now());
        return up.isNegative() ? Duration.ZERO : up;
    }

    /** What the check at start still waits, given how long the server has been up. Pure. */
    static Duration waitAtStart(Duration bootWait, Duration up) {
        Duration w = bootWait.minus(up);
        return w.isNegative() ? Duration.ZERO : w;
    }

    /**
     * At every start (RootPartStart.bootRepairs), as root, in a thread of its own: once the server has been up bootWait,
     * each of the panel's jails that is not running is started (rc starts them at boot; this is for one stopped since).
     */
    public static void ensureAtBoot() {
        // A jail whose making was interrupted, removed: in a thread of its own, a jail that dies may take two minutes.
        StartWork.start("php-jails-interrupted", () -> {
            for (String l : removeInterrupted(line -> { })) {
                if (l.contains("NOT removed")) LOGGER.warning("[PhpJails] a jail whose making was interrupted: " + l);
                else LOGGER.info("[PhpJails] DONE: a jail whose making was interrupted: " + l + ". It can be asked for again.");
            }
        });
        if (present().isEmpty()) return;
        // A jail's PHP-FPM a panel held still while it moved a site (SitePhp.Held) and that stopped before letting it go.
        for (String v : present()) {
            List<String> left = SitePhp.letGoHeld(v);
            if (!left.isEmpty()) LOGGER.info("[PhpJails] DONE: PHP " + v + "'s PHP-FPM let go (" + String.join(" ", left) + "): it was held still by a panel that stopped while moving a site");
        }
        List<String> nosuid = noSetuid();
        if (!nosuid.isEmpty()) LOGGER.info("[PhpJails] DONE: setuid off on " + String.join(", ", nosuid) + " (F62)");
        // The jails made before 30/11/2026's fixes: their files the sites read, readable again (readable), and the
        // folders on the way to each mounted folder as the host's (mountPoints).
        for (String v : present()) {
            try {
                List<String> c = readable(path(v));
                if (!c.isEmpty()) LOGGER.info("[PhpJails] DONE: readable by the sites' PHP again: " + String.join(", ", c));
                List<String> m = mountPoints(v);
                if (!m.isEmpty()) LOGGER.info("[PhpJails] DONE: the folders on the way to the mounted folders as the host's again: " + String.join(", ", m));
            } catch (IOException e) {
                LOGGER.warning("[PhpJails] PHP " + v + "'s files not checked: " + e.getMessage());
            }
        }
        StartWork.start("php-jails-at-start", () -> {
            try {
                Thread.sleep(waitAtStart(bootWait, sinceBoot.get()).toMillis());
                PhpJailsService.atStart();
                startStopped();
                // Each jail's PHP-FPM lets the requests in flight end at a reload (PhpFpmGraceful, 20/12/2026).
                PhpFpmGraceful.jailsAtBoot();
                // The sites still mounted whole in a jail: their three mounts instead (SITE-JAIL-BOUNDARY.md stage 2).
                SitePhp.threeMountsAtBoot();
                // Each site's copies of its MySQL accounts' certificates, read-only in its jail (MYSQL-ACCOUNT-CERTS.md stage 3).
                SitePhp.mysqlTlsAtBoot();
                // Then each jail's cron and the sites' crontabs where their PHP runs (stage 5).
                JailCron.ensureAtBoot();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** Each of the panel's jails that is not running, started. */
    static void startStopped() {
        try {
            for (String v : present()) {
                if (running(v)) continue;
                Shell.Result r = run(Duration.ofMinutes(2), "/usr/sbin/service", "jail", "onestart", jailName(v));
                if (running(v)) LOGGER.info("[PhpJails] DONE: PHP " + v + "'s jail started");
                else LOGGER.warning("[PhpJails] PHP " + v + "'s jail NOT started: " + r.outputTrim().lines().reduce((a, b) -> b).orElse(""));
            }
        } catch (Throwable t) {
            LOGGER.warning("[PhpJails] not checked at this start: " + t.getMessage());
        }
        SitesToJails.markFresh();
    }

    /** The default version: the one chosen on the PHP page (stage 4), or, until one is, the host's PHP. */
    public static String defaultVersion() {
        String d = SitePhp.settings.get(SitesToJails.DEFAULT);
        return pkgName(d) != null ? d : hostVersion();
    }

    /**
     * "8.4" for the host's PHP (php84-* installed) that the sites run on, or did before they were moved; or "". On a server
     * whose sites were in the jails from the first there is none: one found there is somebody's, for something of their own,
     * and the panel neither offers it to the sites nor to remove it.
     */
    public static String hostVersion() {
        return SitesToJails.fresh() ? "" : installedVersion();
    }

    /** The version of the PHP installed on the server itself, whoever put it there; or "". */
    static String installedVersion() {
        for (String l : run(Duration.ofSeconds(30), "/usr/sbin/pkg", "query", "%n").output().split("\n")) {
            String v = version(l.trim());
            if (v != null) return v;
        }
        return "";
    }

}
