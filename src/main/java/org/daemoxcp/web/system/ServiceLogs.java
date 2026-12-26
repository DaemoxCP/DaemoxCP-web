package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

/**
 * The logs of nginx and PHP: in folders only root writes, readable by nobody else (28/11/2026, security review,
 * group C).
 *
 * <p>The NGINX installer made /var/log/nginx www's ({@code chown www:www}). nginx's master opens error.log and
 * access.log there as root at every start and reload, following links: whoever runs as www (the shared PHP pool, a
 * worker) could put a link there and have root append to any file. The folder is root:wheel 0755 now; the files stay
 * whose they are (nginx gives them to its workers' user when it reopens them), without the right for others to read
 * them: the access log holds the visitors' addresses, and the PHP logs the sites' errors, paths included. A link or a
 * file with a second name found in the folder is removed, never followed. The installer does the same from the start.
 *
 * <p>And rotated (28/12/2026): nothing did, and on a real server PHP-FPM's log was 241 MB, the visitors' addresses in
 * nginx's kept for ever. A file of the panel's for newsyslog ({@code daemoxcp-services.conf}): every night, fourteen
 * kept, compressed, USR1 to the program, which opens them again (nginx's workers too: they can enter the folder). PHP-FPM's
 * only while the server's own PHP-FPM is on: without it nobody writes there, and newsyslog would complain every night of
 * the pid file that is not there. A log the server's owner already rotates in a file of theirs is left to it. A PHP jail's
 * PHP-FPM is rotated by the jail's own newsyslog (JailCron).
 */
public final class ServiceLogs {

    private static final Logger LOGGER = Logger.getLogger(ServiceLogs.class.getName());

    private ServiceLogs() {}

    static Path nginxLogs = Path.of("/var/log/nginx");
    static List<Path> phpLogs = List.of(Path.of("/var/log/php_errors.log"), Path.of("/var/log/php-fpm.log"));

    /** At every start (RootPartStart.bootRepairs), as root. */
    public static void ensureAtBoot() {
        try {
            List<String> done = apply();
            if (!done.isEmpty()) LOGGER.info("[ServiceLogs] DONE: " + String.join("; ", done));
        } catch (Throwable t) {
            LOGGER.warning("[ServiceLogs] not applied: " + t.getMessage());
        }
        rotationQuietly();
    }

    /** newsyslog's file for these logs, and where the owner's own may be; a test puts its own. */
    static Path rotation = Path.of("/usr/local/etc/newsyslog.conf.d/daemoxcp-services.conf");
    static List<Path> newsyslogFiles = List.of(Path.of("/etc/newsyslog.conf"), Path.of("/etc/newsyslog.conf.d"), Path.of("/usr/local/etc/newsyslog.conf.d"));
    static Path fpmPid = Path.of("/var/run/php-fpm.pid");
    /** True when the server's own PHP-FPM starts at boot (rc.conf). */
    static java.util.function.BooleanSupplier fpmEnabled = () -> org.daemoxcp.web.util.RcValue.on(
            org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(15), "/usr/sbin/sysrc", "-n", "php_fpm_enable").output());
    static final int KEEP = 14;

    /** A line of newsyslog's: this log every night, KEEP kept, bzip2, USR1 to the program of the pid file. Pure. */
    static String line(Path log, String owner, Path pid) {
        return log + "\t" + owner + "\t640\t" + KEEP + "\t*\t@T00\tJ\t" + pid + "\t30\n";
    }

    /** newsyslog's file: nginx's two logs, PHP-FPM's when it is on, without the ones the owner rotates; null when none. */
    static String rotationText(boolean fpm, java.util.function.Predicate<Path> others) {
        StringBuilder sb = new StringBuilder();
        for (String n : List.of("access.log", "error.log")) {
            Path log = nginxLogs.resolve(n);
            if (!others.test(log)) sb.append(line(log, "www:www", Path.of(SiteLogs.NGINX_PID)));
        }
        Path php = phpLogs.get(1);
        if (fpm && !others.test(php)) sb.append(line(php, "root:wheel", fpmPid));
        return sb.isEmpty() ? null : "# Written by DaemoxCP Web: nginx's own logs and PHP-FPM's, rotated every night, " + KEEP + " kept. A log rotated by\n"
                + "# another file of newsyslog's is left to that one.\n"
                + "# logfilename\t\t[owner:group]\tmode\tcount\tsize\twhen\tflags\t[/pid_file]\t[sig_num]\n" + sb;
    }

    /** True when a line of this newsyslog file rotates the log: its first word is the log's path, or a pattern that takes it. Pure. */
    static boolean rotates(String text, Path log) {
        for (String l : text.split("\n")) {
            String first = l.strip().split("\\s+")[0];
            if (first.equals(log.toString())) return true;
            if (first.startsWith("/") && first.matches(".*[*?\\[].*")) {
                try {
                    if (FileSystems.getDefault().getPathMatcher("glob:" + first).matches(log)) return true;
                } catch (java.util.regex.PatternSyntaxException e) { /* not a pattern newsyslog would take either */ }
            }
        }
        return false;
    }

    /** True when a newsyslog file that is not this class's rotates the log. */
    private static boolean rotatedByOthers(Path log) {
        for (Path p : newsyslogFiles) {
            List<Path> files = new ArrayList<>();
            if (Files.isDirectory(p)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(p, "*.conf")) {
                    ds.forEach(files::add);
                } catch (IOException e) {
                    LOGGER.warning("[ServiceLogs] " + p + " not read: " + e.getMessage());
                }
            } else files.add(p);
            for (Path f : files) {
                if (f.equals(rotation)) continue;
                String t = org.daemoxcp.web.util.SmallFiles.read(f, 256 << 10);
                if (t != null && rotates(t, log)) return true;
            }
        }
        return false;
    }

    /** newsyslog's file as it should be now: true when written or removed, false when it already was. */
    static synchronized boolean rotation() throws IOException {
        boolean nginx = Files.isDirectory(nginxLogs, LinkOption.NOFOLLOW_LINKS);
        String want = nginx ? rotationText(Files.exists(fpmPid) || fpmEnabled.getAsBoolean(), ServiceLogs::rotatedByOthers) : null;
        if (want == null) return Files.deleteIfExists(rotation);
        if (Files.isRegularFile(rotation, LinkOption.NOFOLLOW_LINKS) && want.equals(org.daemoxcp.web.util.SmallFiles.read(rotation, 64 << 10))) return false;
        if (!Files.isDirectory(rotation.getParent(), LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(rotation.getParent());
        AtomicReplace.text(rotation, want, "rw-r--r--");
        return true;
    }

    /** At every start, and when the server's PHP-FPM is switched on or off: never an error of its own, only said. */
    public static void rotationQuietly() {
        try {
            if (rotation()) LOGGER.info("[ServiceLogs] DONE: " + rotation + (Files.exists(rotation, LinkOption.NOFOLLOW_LINKS)
                    ? " written: nginx's own logs and PHP-FPM's rotated every night, " + KEEP + " kept" : " removed: nothing of its to rotate"));
        } catch (Throwable t) {
            LOGGER.warning("[ServiceLogs] " + rotation + " not written: " + t.getMessage());
        }
    }

    /** What changed. */
    static List<String> apply() throws IOException {
        List<String> done = new ArrayList<>();
        if (Files.isDirectory(nginxLogs, LinkOption.NOFOLLOW_LINKS)) {
            var lookup = nginxLogs.getFileSystem().getUserPrincipalLookupService();
            PosixFileAttributeView view = Files.getFileAttributeView(nginxLogs, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            PosixFileAttributes a = view.readAttributes();
            String before = describe(a);
            var root = lookup.lookupPrincipalByName("root");
            var wheel = lookup.lookupPrincipalByGroupName("wheel");
            if (!a.owner().equals(root)) view.setOwner(root);
            if (!a.group().equals(wheel)) view.setGroup(wheel);
            Set<PosixFilePermission> mode = PosixFilePermissions.fromString("rwxr-xr-x");
            if (!a.permissions().equals(mode)) view.setPermissions(mode);
            String after = describe(view.readAttributes());
            if (!before.equals(after)) done.add(nginxLogs + " " + before + " -> " + after);
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(nginxLogs)) {
                for (Path f : ds) closeFile(f, done);
            }
        }
        for (Path f : phpLogs) if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) closeFile(f, done);
        return done;
    }

    /** A log: a link or a second name removed; a file without the others' rights. */
    private static void closeFile(Path f, List<String> done) throws IOException {
        if (Files.isSymbolicLink(f)) {
            done.add("link " + f + " -> " + Files.readSymbolicLink(f) + " removed");
            Files.delete(f);
            return;
        }
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return;
        if (((Number) Files.getAttribute(f, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue() > 1) {
            done.add(f + " had another name (a hard link): this name removed");
            Files.delete(f);
            return;
        }
        PosixFileAttributeView view = Files.getFileAttributeView(f, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        Set<PosixFilePermission> m = view.readAttributes().permissions();
        if (m.removeAll(Set.of(PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE))) {
            String before = describe(view.readAttributes());
            view.setPermissions(m);
            done.add(f + " " + before + " -> " + describe(view.readAttributes()));
        }
    }

    private static String describe(PosixFileAttributes a) {
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }
}
