package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.DirectoryStream;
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
