package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.logging.Logger;

/**
 * MySQL's socket in a folder of its own, {@code /var/run/mysql/mysql.sock} (PHP-JAILS.md, the owner's choice 1 of
 * 30/11/2026).
 *
 * <p>Most applications reach MySQL as "localhost", which PHP takes as the socket. A site's PHP in a jail does not see
 * the host's {@code /tmp/mysql.sock} (measured: error 2002), and the host's {@code /tmp} holds other users' files, so it
 * is not mounted there. The socket's own folder is, read-only: measured on the VM, a unix socket is reached through a
 * read-only nullfs mount.
 *
 * <p>The move: the folder (mysql's, 0755), a configuration file of the panel's in MySQL's conf.d with the socket for
 * mysqld and for the clients, MySQL restarted once, the new socket waited for. If MySQL does not come back with it, the
 * file goes and MySQL is restarted again as it was. Then PHP's default socket names the new one, on the host and in the
 * jails (PhpIsolation's file), and the host's PHP-FPM is reloaded; the host's other clients read it from MySQL's
 * configuration, and the panel's own go to it too, once it is known to be MySQL's (MysqlLocal). No link is left at the old path: root writes no fixed name in /tmp, which
 * anyone can prepare in advance (RootTempFilesTest). At every start the folder is put back if missing ({@code /var/run}'s
 * folders survive a boot, rc's cleanvar removes only its files and sockets).
 */
public final class MysqlSocket {

    private static final Logger LOGGER = Logger.getLogger(MysqlSocket.class.getName());

    private MysqlSocket() {}

    /** Where things are; tests point them elsewhere. */
    static String dir = "/var/run/mysql";
    static List<String> confDirs = List.of("/usr/local/etc/mysql/conf.d", "/etc/mysql/conf.d", "/etc/my.cnf.d", "/usr/local/etc/mysql/my.cnf.d");
    /** MySQL's own configuration, where FreeBSD's package puts it. */
    static List<String> myCnfs = List.of("/usr/local/etc/mysql/my.cnf", "/etc/mysql/my.cnf");
    static final String CONF = "panel-socket.cnf";

    interface Runner { Shell.Result run(Duration timeout, String... cmd); }
    static Runner runner = Shell::run;
    /** After a move: PHP's default socket written and the host's PHP-FPM reloaded (PhpIsolation); tests replace it. */
    static Runnable afterMove = PhpIsolation::ensureAtBoot;
    /** How long MySQL is waited for. */
    static Duration wait = Duration.ofSeconds(90);

    public static String socket() { return dir + "/mysql.sock"; }
    public static String folder() { return dir; }

    /** The conf.d folder MySQL includes (the first that exists), or null. */
    static Path confDir() {
        for (String d : confDirs) if (Files.isDirectory(Path.of(d), LinkOption.NOFOLLOW_LINKS)) return Path.of(d);
        return null;
    }

    /** MySQL's my.cnf (the first that is there), or null. */
    static Path myCnf() {
        for (String f : myCnfs) if (Files.isRegularFile(Path.of(f), LinkOption.NOFOLLOW_LINKS)) return Path.of(f);
        return null;
    }

    /**
     * MySQL installed here: its my.cnf, or a conf.d folder, is there. Without it (a server whose sites use a database
     * elsewhere, or MySQL not installed yet: the console installs nginx first) a site goes into a jail without the
     * socket's folder, and installing MySQL adds it to the jails (PHP-JAILS.md stage 7). A conf.d folder is not enough
     * to tell: measured on a new server, the console's MySQL has none until its TLS is set up.
     */
    public static boolean installed() {
        return confDir() != null || myCnf() != null;
    }

    /**
     * The conf.d folder, made next to my.cnf when MySQL has none (a new server: the console's my.cnf includes nothing),
     * and my.cnf's {@code !includedir} line for the folder next to it whenever the line is not there: the terminal
     * menu's MySQL installed again writes my.cnf again without it (found by the release round of 1.0.0, 22/12/2026),
     * and MySQL then left the panel's socket and settings aside while the panel still named them. Null when MySQL is
     * not installed here.
     */
    static Path confDirMade(PhpJails.Log log) throws IOException {
        Path cnf = myCnf();
        Path d = confDir();
        if (d == null) {
            if (cnf == null) return null;
            d = cnf.getParent().resolve("conf.d");
            if (Files.isSymbolicLink(d)) throw new IOException(d + " is a link");
            Files.createDirectories(d);
            Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        // Only the folder next to my.cnf: another layout's folder is included by its own files, never touched here.
        if (cnf != null && d.equals(cnf.getParent().resolve("conf.d"))) {
            Path made = d;
            String text = Files.readString(cnf, StandardCharsets.UTF_8), line = "!includedir " + made + "/";
            if (text.lines().noneMatch(l -> l.strip().equals(line) || l.strip().equals("!includedir " + made))) {
                AtomicReplace.text(cnf, text.stripTrailing() + "\n\n# DaemoxCP Web: the panel's own settings, one file each.\n" + line + "\n", "rw-r--r--");
                log.line(cnf + ": " + line);
            }
        }
        return d;
    }

    static Path conf() {
        Path d = confDir();
        return d == null ? null : d.resolve(CONF);
    }

    /** The configuration's text. Pure. */
    static String confText() {
        return "# Written by DaemoxCP Web (PHP-JAILS.md): MySQL's socket in a folder of its own, which the PHP jails mount.\n"
                + "[mysqld]\nsocket = " + socket() + "\n"
                + "[client]\nsocket = " + socket() + "\n";
    }

    /** True once the socket has moved: the panel's configuration is there. */
    public static boolean moved() {
        Path c = conf();
        return c != null && Files.isRegularFile(c, LinkOption.NOFOLLOW_LINKS);
    }

    /** True when the path is a socket (not a link, not a file). */
    static boolean isSocket(Path p) {
        try {
            return Files.exists(p, LinkOption.NOFOLLOW_LINKS) && Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).isOther();
        } catch (IOException e) {
            return false;
        }
    }

    /** MySQL is installed and running here. */
    static boolean running() {
        return runner.run(Duration.ofSeconds(15), "/usr/sbin/service", "mysql-server", "status").success();
    }

    /** The folder: mysql's, 0755 (the jails' PHP passes through it to the socket). */
    static void folder(Path d) throws IOException {
        if (Files.isSymbolicLink(d)) throw new IOException(d + " is a link");
        if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(d);
        var lookup = d.getFileSystem().getUserPrincipalLookupService();
        PosixFileAttributeView v = Files.getFileAttributeView(d, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        v.setOwner(lookup.lookupPrincipalByName("mysql"));
        v.setGroup(lookup.lookupPrincipalByGroupName("mysql"));
        Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /**
     * The socket moved, if it has not been: null when it is in its folder (and MySQL answers there), otherwise why
     * not, MySQL left as it was.
     */
    public static synchronized String ensure(PhpJails.Log log) {
        try {
            if (!installed()) return "MySQL is not installed here";
            if (!running()) return "MySQL is not running here";
            Path d = confDirMade(log);
            if (d == null) return "MySQL's conf.d folder was not found";
            Path c = d.resolve(CONF);
            boolean wasMoved = moved();
            if (wasMoved) {
                folder(Path.of(dir));
                if (isSocket(Path.of(socket()))) return null;
                // The panel's configuration there and MySQL not on its socket: my.cnf written again without its line
                // (MySQL installed again from the terminal menu), put back just above. MySQL takes it with a restart.
                log.line("MySQL does not answer on " + socket() + " although the panel's configuration names it");
            }
            log.line("== MySQL's socket moves to " + socket() + " (MySQL restarted once)");
            folder(Path.of(dir));
            Files.writeString(c, confText(), StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(c, PosixFilePermissions.fromString("rw-r--r--"));
            Shell.Result r = runner.run(Duration.ofMinutes(3), "/usr/sbin/service", "mysql-server", "restart");
            if (!r.outputTrim().isEmpty()) log.line(r.outputTrim());
            if (!waitFor(Path.of(socket()))) {
                log.line("MySQL did not come back with its socket in " + socket() + ": put back as it was");
                Files.deleteIfExists(c);
                runner.run(Duration.ofMinutes(3), "/usr/sbin/service", "mysql-server", "restart");
                // PHP's default socket back to MySQL's own, when an earlier move had named the panel's
                if (wasMoved && afterMove != null) afterMove.run();
                return "MySQL did not come back with its socket in " + socket() + " (put back as it was)";
            }
            // PHP's default socket the new one: the host's PHP-FPM, whose sites still say "localhost", reloaded.
            if (afterMove != null) afterMove.run();
            log.line("== DONE: MySQL answers on " + socket() + "; PHP's default socket names it");
            LOGGER.info("[MysqlSocket] DONE: MySQL's socket moved to " + socket());
            return null;
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    static boolean waitFor(Path p) {
        long until = System.nanoTime() + wait.toNanos();
        while (System.nanoTime() < until) {
            if (isSocket(p)) return true;
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return isSocket(p);
    }

    /** At every start (RootPartStart.bootRepairs), as root: once moved, its folder there. */
    public static void ensureAtBoot() {
        try {
            if (!moved()) return;
            if (!Files.isDirectory(Path.of(dir), LinkOption.NOFOLLOW_LINKS)) {
                folder(Path.of(dir));
                LOGGER.info("[MysqlSocket] DONE: " + dir + " made again");
            }
        } catch (Throwable t) {
            LOGGER.warning("[MysqlSocket] not checked at this start: " + t.getMessage());
        }
    }
}
