package org.daemoxcp.web.system;

import org.daemoxcp.web.util.DiskCopy;
import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The PHP the PHP page acts on (PHP-JAILS.md stage 4, 01/12/2026): the server's own, while it is installed, or a
 * version's jail. Every control of the page (php.ini, its quick settings, the extensions, OPcache, the error log,
 * PHP-FPM's state, restart and reload, the copies kept) asks this which files and which commands are its PHP's.
 *
 * <p>A jail's files are the same paths below the jail's folder, read and written by the server's root without ever
 * following a link (JailFiles); its commands run inside the jail ({@code jexec}, {@code pkg -j}), php as the jail's
 * nobody in a clean environment ({@code jexec -U nobody ... env -i}). The server's own PHP keeps what it had: its files
 * where they are, php as the server's nobody (RunAs).
 */
public final class PhpTarget {

    /** The server's own PHP. */
    public static final String HOST = "host";

    private final String id, version, jail;
    private final Path root;

    private PhpTarget(String id, String version, Path root, String jail) {
        this.id = id;
        this.version = version;
        this.root = root;
        this.jail = jail;
    }

    /** What runs a command; tests replace it (public: the PHP page's tests are in another package). */
    public interface Runner { Shell.Result run(Duration timeout, String... cmd); }
    public static Runner runner = Shell::run;

    /** php as nobody on the server (RunAs); tests replace it. */
    public interface AsNobody { Shell.Result run(Duration timeout, String... cmd); }
    public static AsNobody asNobody = (t, cmd) -> RunAs.run(t, "nobody", "nobody", cmd);

    /**
     * For tests only, never called by the panel (PhpTargetTest reads the sources for it): a target of their own, its
     * files below {@code root}, its commands as a jail's of that name (null: the server's PHP).
     */
    public static PhpTarget forTest(String id, String version, Path root, String jail) {
        return new PhpTarget(id, version, root, jail);
    }

    /** The target of that id: "host" while the server has PHP, or a version whose jail is there; null otherwise. */
    public static PhpTarget of(String id) {
        if (id == null) return null;
        if (id.equals(HOST)) {
            String v = PhpJails.hostVersion();
            return v.isEmpty() ? null : new PhpTarget(HOST, v, Path.of("/"), null);
        }
        if (PhpJails.pkgName(id) == null || !PhpJails.present().contains(id)) return null;
        return new PhpTarget(id, id, PhpJails.path(id), PhpJails.jailName(id));
    }

    /**
     * The PHP the page opens on: the one the sites use. Once every site has moved (SitesToJails) or with no PHP on the
     * server, the default version's jail; otherwise the server's PHP; any jail there is when neither is.
     */
    public static PhpTarget preferred() {
        PhpTarget host = of(HOST);
        PhpTarget def = of(PhpJails.defaultVersion());
        if (def != null && !def.host() && (SitesToJails.moved() || host == null)) return def;
        if (host != null) return host;
        if (def != null) return def;
        for (String v : PhpJails.present()) {
            PhpTarget t = of(v);
            if (t != null) return t;
        }
        return null;
    }

    /** The targets the page offers: the server's PHP while installed, then each version's jail. */
    public static List<Map<String, Object>> all() {
        List<Map<String, Object>> out = new ArrayList<>();
        String def = PhpJails.defaultVersion();
        boolean moved = SitesToJails.moved();
        if (!PhpJails.hostVersion().isEmpty()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", HOST);
            m.put("version", PhpJails.hostVersion());
            m.put("host", true);
            m.put("default", false);
            // Null when not read (the page shows -), never 0 sites: the folder, or a jail's pools ("?").
            List<String> onHost = moved ? List.of() : SitesToJails.onHost();
            m.put("sites", onHost == null ? null : onHost.size());
            out.add(m);
        }
        for (String v : PhpJails.present()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", v);
            m.put("version", v);
            m.put("host", false);
            m.put("default", v.equals(def));
            m.put("sites", poolCount(v));
            out.add(m);
        }
        return out;
    }

    public String id() { return id; }
    public String version() { return version; }
    public boolean host() { return jail == null; }
    /** The jail's name, or null for the server's PHP. */
    public String jail() { return jail; }
    /** The folder its files are below: / for the server's PHP. */
    public Path root() { return root; }
    /** Its packages' prefix: "php84". */
    public String pkgPrefix() { return PhpJails.pkgName(version); }

    /** A path of its PHP ("/usr/local/etc/php.ini") where the server sees it. */
    public Path file(String absolute) {
        if (!absolute.startsWith("/")) throw new IllegalArgumentException("not an absolute path: " + absolute);
        return host() ? Path.of(absolute) : root.resolve(absolute.substring(1));
    }

    // ---------- its commands ----------

    /** A command of its PHP's system: as it is on the server, inside the jail for a jail. */
    public String[] command(String... cmd) {
        if (host()) return cmd;
        String[] c = new String[cmd.length + 2];
        c[0] = "/usr/sbin/jexec";
        c[1] = jail;
        System.arraycopy(cmd, 0, c, 2, cmd.length);
        return c;
    }

    public Shell.Result run(Duration timeout, String... cmd) {
        return runner.run(timeout, command(cmd));
    }

    /**
     * The jail's php as the jail's nobody, in an environment of its own: {@code env -i} with a PATH and HOME=/ (measured on
     * the VM, 01/12/2026: {@code jexec -l} first goes to the user's home, nobody's is /nonexistent, and php never ran).
     */
    static final List<String> JAIL_NOBODY = List.of("-U", "nobody");
    static final List<String> CLEAN_ENV = List.of("/usr/bin/env", "-i", "PATH=/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin", "HOME=/");

    /**
     * {@code php <args>} as nobody: on the server through RunAs, in a jail as the jail's nobody in a clean environment.
     * php loads what php.ini names before it answers: never as root (PhpCli).
     */
    public Shell.Result php(Duration timeout, String... args) {
        List<String> c = new ArrayList<>();
        if (!host()) {
            c.add("/usr/sbin/jexec");
            c.addAll(JAIL_NOBODY);
            c.add(jail);
            c.addAll(CLEAN_ENV);
        }
        c.add("/usr/local/bin/php");
        c.addAll(List.of(args));
        return host() ? asNobody.run(timeout, c.toArray(new String[0])) : runner.run(timeout, c.toArray(new String[0]));
    }

    /** {@code pkg <args>} for its PHP: the server's, or the jail's ({@code pkg -j}). */
    public Shell.Result pkg(Duration timeout, String... args) {
        List<String> c = new ArrayList<>(List.of("/usr/sbin/pkg"));
        if (!host()) c.addAll(List.of("-j", jail));
        c.addAll(List.of(args));
        return runner.run(timeout, c.toArray(new String[0]));
    }

    /** {@code service php_fpm <action>} for its PHP-FPM. */
    public Shell.Result fpm(Duration timeout, String action) {
        return run(timeout, "/usr/sbin/service", "php_fpm", action);
    }

    /** The jail's id for ps (0 for the server's own processes), or -1 when the jail is not running. */
    public int jid() {
        if (host()) return 0;
        Shell.Result r = runner.run(Duration.ofSeconds(10), "/usr/sbin/jls", "-j", jail, "jid");
        try {
            return r.success() ? Integer.parseInt(r.outputTrim()) : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Its PHP-FPM's processes: {how many, their resident memory in kB}, from ps by the jail's id (the server's own
     * processes are jail 0). A jail that is not running has none.
     */
    public long[] fpmProcesses() {
        int jid = jid();
        long count = 0, kb = 0;
        if (jid < 0) return new long[]{0, 0};
        // One -o per column: "-o jid=,rss=,comm=" makes ",rss=,comm=" a header on FreeBSD (measured: no line matched).
        Shell.Result r = runner.run(Duration.ofSeconds(10), "/bin/ps", "-ax", "-o", "jid=", "-o", "rss=", "-o", "comm=");
        // ps that failed is not "no process" (MAIL-PARITY.md stage 6): until 18/12/2026 the PHP page said 0 and 0.0 MB.
        if (!r.success()) return null;
        for (String l : r.output().split("\n")) {
            String[] f = l.trim().split("\\s+", 3);
            if (f.length < 3 || !f[2].startsWith("php-fpm")) continue;
            try {
                if (Integer.parseInt(f[0]) != jid) continue;
                kb += Long.parseLong(f[1]);
                count++;
            } catch (NumberFormatException e) {
                // not a process line
            }
        }
        return new long[]{count, kb};
    }

    /** A jail's sites' pools (one per site); 0 for the server's PHP, whose pools are counted by the sites; null when not read. */
    public Integer sitePools() {
        return host() ? Integer.valueOf(0) : poolCount(version);
    }

    /** How many sites' pools PHP {@code v}'s jail has; null when its folder could not be read (PhpJails.pools gives "?"). */
    static Integer poolCount(String v) {
        List<String> pools = PhpJails.pools(v);
        return pools.contains("?") ? null : pools.size();
    }

    // ---------- its files ----------

    /** True when the file is there and is a regular file (in a jail, a link is not). */
    public boolean isFile(String absolute) {
        Path f = file(absolute);
        return host() ? Files.isRegularFile(f) : JailFiles.isFile(root, f);
    }

    /** The file's text. */
    public String read(String absolute) throws IOException {
        Path f = file(absolute);
        return host() ? FileText.read(f) : JailFiles.read(root, f);
    }

    /**
     * The file replaced by this text in one step, its permissions kept (rw-r--r-- for a new one). On the server
     * AtomicReplace; in a jail JailFiles, never through a link.
     */
    public void replace(String absolute, String text) throws IOException {
        Path f = file(absolute);
        if (!host()) {
            JailFiles.replace(root, f, text, null);
            return;
        }
        String perms = Files.isRegularFile(f)
                ? PosixFilePermissions.toString(Files.getPosixFilePermissions(f)) : "rw-r--r--";
        AtomicReplace.text(f, text, perms);
    }

    /** A copy of the file under a new name next to it, only if that name is free: false when it is taken. */
    public boolean copyNew(String absolute, String copyName, String permissions) throws IOException {
        if (!copyName.matches("[A-Za-z0-9_.-]{1,128}") || copyName.startsWith(".")) throw new IOException("not a plain file name: " + copyName);
        return createNew(absolute.substring(0, absolute.lastIndexOf('/') + 1) + copyName, read(absolute), permissions);
    }

    /** A new file with this text, only if no file (nor link) of that name is there: false when one is. */
    public boolean createNew(String absolute, String text, String permissions) throws IOException {
        Path f = file(absolute);
        if (!host()) return JailFiles.createNew(root, f, text, permissions);
        if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) return false;
        DiskCopy.write(f, org.daemoxcp.web.util.FileText.bytes(text), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString(permissions));
        return true;
    }

    /** The files of a folder whose names the filter takes: name, size, time. Links are left out. */
    public List<JailFiles.Entry> files(String absoluteDir, Predicate<String> names) throws IOException {
        Path d = file(absoluteDir);
        if (!host()) return JailFiles.list(root, d, names).stream().filter(JailFiles.Entry::file).toList();
        List<JailFiles.Entry> out = new ArrayList<>();
        if (!Files.isDirectory(d)) return out;
        try (var s = Files.newDirectoryStream(d)) {
            for (Path p : s) {
                String n = p.getFileName().toString();
                if (!names.test(n)) continue;
                BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (a.isRegularFile()) out.add(new JailFiles.Entry(n, true, false, a.size(), a.lastModifiedTime().toMillis()));
            }
        }
        return out;
    }

    /** The folders of a folder whose names the filter takes. Links are left out. */
    public List<String> folders(String absoluteDir, Predicate<String> names) throws IOException {
        Path d = file(absoluteDir);
        if (!host()) return JailFiles.list(root, d, names).stream().filter(JailFiles.Entry::folder).map(JailFiles.Entry::name).toList();
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(d)) return out;
        try (var s = Files.newDirectoryStream(d)) {
            for (Path p : s) {
                String n = p.getFileName().toString();
                if (names.test(n) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) out.add(n);
            }
        }
        return out;
    }

    /** A file emptied, if it is there (in a jail, a link is not followed). */
    public void empty(String absolute) throws IOException {
        if (isFile(absolute)) replace(absolute, "");
    }

    /** A copy put back over the file (the copy read as the file is, never through a link). */
    public void restore(String absoluteCopy, String absolute) throws IOException {
        replace(absolute, read(absoluteCopy));
    }

    /** For the log and the page: "PHP 8.4's jail" or "the server's PHP 8.4". */
    public String describe() {
        return host() ? "the server's PHP " + version : "PHP " + version + "'s jail";
    }

    @Override
    public String toString() { return id; }

}
