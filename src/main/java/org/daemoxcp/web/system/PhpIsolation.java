package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.logging.Logger;

/**
 * The sites share one OPcache, and none may look into it or empty it (28/11/2026, security review, group C).
 *
 * <p>Every pool hangs off one PHP-FPM master, so all the sites share one OPcache in memory. With
 * {@code opcache.restrict_api} empty (its default: "no restriction", php.net), any site's PHP calls
 * opcache_get_status() and sees the other sites' scripts, and opcache_reset() or opcache_invalidate() empties the
 * cache for everyone. Measured on the VM: a script of site1 listed /home/panel/f7.rehearsal.test/public_html/secret.php,
 * a file of another site's user it cannot read. (Including that file from site1 through the cache was not
 * reproduced: PHP did not enter the other site's folder.)
 *
 * <p>So a file of the panel's in PHP's scan folder, read after php.ini, sets:
 * <ul>
 *   <li>{@code opcache.restrict_api = /var/empty/}: the API only for scripts whose path starts there, and FreeBSD's
 *       /var/empty is an empty folder of root's, so no site has one;</li>
 *   <li>{@code opcache.validate_permission = 1}: "Validates the cached file permissions against the current user";</li>
 *   <li>{@code opcache.validate_root = 1}: the same in a chroot.</li>
 * </ul>
 * And {@code mysqli.allow_persistent = Off} (29/11/2026, M7, the owner's decision): a persistent connection stays open
 * in each PHP-FPM child after the request, so every site kept up to one idle MySQL connection per child, out of
 * MySQL's max_connections shared by all. Measured on the VM before the change: an application asking "p:" still
 * connects, with an ordinary connection.
 *
 * <p>It is the panel's file, not php.ini: the PHP page edits php.ini, and a later file wins. PHP-FPM is reloaded when
 * the file changes. The PHP page's own OPcache figures (PhpOpcache, as nobody) pass {@code -d opcache.restrict_api=}.
 */
public final class PhpIsolation {

    private static final Logger LOGGER = Logger.getLogger(PhpIsolation.class.getName());

    private PhpIsolation() {}

    static Path scanFolder = Path.of("/usr/local/etc/php");
    static final String FILE = "zz-daemoxcp-isolation.ini";

    static final List<String> LINES = List.of(
            "; Written by DaemoxCP Web: the sites share one OPcache (one PHP-FPM master); none may look into it or empty it.",
            "; Read after php.ini, so it wins over it. Do not edit: the panel writes it again at its start.",
            "opcache.restrict_api = /var/empty/",
            "opcache.validate_permission = 1",
            "opcache.validate_root = 1",
            "; No connection kept open to MySQL after a request: none of the sites holds MySQL's connections idle.",
            "mysqli.allow_persistent = Off");

    /**
     * The file's lines: LINES, and once MySQL's socket has moved to its own folder (MysqlSocket, PHP-JAILS.md) PHP's
     * default socket there, for the sites that say "localhost", on the host and in the jails.
     */
    static List<String> lines() {
        if (!MysqlSocket.moved()) return LINES;
        List<String> l = new java.util.ArrayList<>(LINES);
        l.add("; MySQL's socket in its own folder, which the PHP jails mount read-only (PHP-JAILS.md).");
        l.add("mysqli.default_socket = " + MysqlSocket.socket());
        l.add("pdo_mysql.default_socket = " + MysqlSocket.socket());
        return l;
    }

    /** The file's text. */
    static String text() {
        return String.join("\n", lines()) + "\n";
    }

    /** At every start (RootPartStart.bootRepairs), as root. */
    public static void ensureAtBoot() {
        try {
            if (apply()) {
                boolean reloaded = org.daemoxcp.web.util.Shell.run(Duration.ofSeconds(60), "/usr/sbin/service", "php_fpm", "reload").success();
                LOGGER.info("[PhpIsolation] DONE: " + scanFolder.resolve(FILE) + " written (no site looks into or empties another's"
                        + " OPcache)" + (reloaded ? ", PHP-FPM reloaded" : "; PHP-FPM not reloaded now, it reads it at its next start"));
            }
        } catch (Throwable t) {
            LOGGER.warning("[PhpIsolation] not applied: " + t.getMessage());
        }
    }

    /** The file written if PHP is there and the file is not already the same; true if written. */
    static boolean apply() throws IOException {
        if (!Files.isDirectory(scanFolder, LinkOption.NOFOLLOW_LINKS)) return false;
        Path f = scanFolder.resolve(FILE);
        if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) && Files.readString(f, StandardCharsets.UTF_8).equals(text())) return false;
        if (Files.isSymbolicLink(f)) Files.delete(f);
        AtomicReplace.lines(f, lines(), "rw-r--r--");
        return true;
    }
}
