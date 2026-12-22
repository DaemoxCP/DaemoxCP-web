package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * MysqlSocket (PHP-JAILS.md, the owner's choice 1): MySQL's socket moved to a folder of its own, which the PHP jails
 * mount read-only. A fake MySQL that "restarts" by opening a real unix socket where its configuration says: the move
 * (configuration, restart, the new socket waited for, PHP's default socket written after it, no link in /tmp), MySQL not
 * coming back with it (put back as it was, restarted again), MySQL not running (nothing done), already moved (no
 * restart), the folder a link (refused), the start-time check (the folder made again), and my.cnf written again
 * without its include line by MySQL installed again from the terminal menu (the line back, MySQL on its socket again).
 *
 * Run as root on the FreeBSD machine (the folder is given to the mysql user); MySQL itself is never touched.
 */
public class MysqlSocketTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> asked = new ArrayList<>();
    static boolean running = true, comesBack = true;
    static ServerSocketChannel server;

    static Shell.Result answer(Duration t, String... cmd) {
        String c = String.join(" ", cmd);
        asked.add(c);
        try {
            if (c.equals("/usr/sbin/service mysql-server status")) return new Shell.Result(running ? 0 : 1, running ? "mysql is running" : "not running", false, List.of());
            if (c.equals("/usr/sbin/service mysql-server restart")) {
                if (server != null) { server.close(); server = null; }
                // As MySQL does: conf.d's files count only when my.cnf includes the folder (no my.cnf: another layout)
                Path where = MysqlSocket.moved() && comesBack && included() ? Path.of(MysqlSocket.socket()) : root.resolve("tmp/mysql.sock");
                Files.deleteIfExists(where);
                server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                server.bind(UnixDomainSocketAddress.of(where));
                return new Shell.Result(0, "Stopping mysql.\nStarting mysql.", false, List.of());
            }
            return new Shell.Result(1, "not expected: " + c, false, List.of());
        } catch (Exception e) {
            return new Shell.Result(1, e.toString(), false, List.of());
        }
    }

    static Path root;
    static int afterMoves = 0;

    static boolean included() throws java.io.IOException {
        Path cnf = root.resolve("my.cnf");
        return !Files.exists(cnf) || Files.readString(cnf).lines().anyMatch(l -> l.strip().equals("!includedir " + root.resolve("conf.d") + "/"));
    }

    static void reset() throws Exception {
        if (server != null) { server.close(); server = null; }
        if (root != null) try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        root = Files.createTempDirectory("mysqlsocket");
        Files.createDirectories(root.resolve("conf.d"));
        Files.createDirectories(root.resolve("tmp"));
        MysqlSocket.confDirs = List.of(root.resolve("conf.d").toString());
        MysqlSocket.myCnfs = List.of(root.resolve("my.cnf").toString());
        MysqlSocket.dir = root.resolve("run/mysql").toString();
        asked.clear();
        running = true;
        comesBack = true;
        // MySQL as it is before: its socket in /tmp.
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(root.resolve("tmp/mysql.sock")));
        afterMoves = 0;
    }

    static long restarts() { return asked.stream().filter(a -> a.endsWith("restart")).count(); }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The configuration ==");
        String t = MysqlSocket.confText();
        check("the socket for mysqld and for the clients", t.contains("[mysqld]\nsocket = " + MysqlSocket.socket()) && t.contains("[client]\nsocket = " + MysqlSocket.socket()));

        List<String> keepDirs = MysqlSocket.confDirs, keepCnfs = MysqlSocket.myCnfs;
        String keepDir = MysqlSocket.dir;
        Runnable keepAfter = MysqlSocket.afterMove;
        MysqlSocket.afterMove = () -> afterMoves++;
        MysqlSocket.Runner keepRunner = MysqlSocket.runner;
        Duration keepWait = MysqlSocket.wait;
        MysqlSocket.runner = MysqlSocketTest::answer;
        MysqlSocket.wait = Duration.ofSeconds(2);
        List<String> log = new ArrayList<>();
        try {
            System.out.println("\n== 2. Moved ==");
            reset();
            String r = MysqlSocket.ensure(log::add);
            check("moved: " + r, r == null && MysqlSocket.moved());
            check("  MySQL restarted once, its socket in its folder", restarts() == 1 && MysqlSocket.isSocket(Path.of(MysqlSocket.socket())));
            String owner = Files.getOwner(Path.of(MysqlSocket.dir), LinkOption.NOFOLLOW_LINKS).getName();
            String rights = PosixFilePermissions.toString(Files.getPosixFilePermissions(Path.of(MysqlSocket.dir), LinkOption.NOFOLLOW_LINKS));
            check("  the folder mysql's, rwxr-xr-x (the jails' PHP passes through it): " + owner + " " + rights, owner.equals("mysql") && rights.equals("rwxr-xr-x"));
            check("  then PHP's default socket written (once), and no link left in /tmp: " + afterMoves, afterMoves == 1
                    && !Files.isSymbolicLink(root.resolve("tmp/mysql.sock")));
            check("  PHP's file of the panel's names the new socket, for the sites that say localhost",
                    PhpIsolation.text().contains("mysqli.default_socket = " + MysqlSocket.socket()) && PhpIsolation.text().contains("pdo_mysql.default_socket = " + MysqlSocket.socket()));
            asked.clear();
            check("the second time: nothing restarted", MysqlSocket.ensure(log::add) == null && restarts() == 0 && afterMoves == 1);
            Files.delete(Path.of(MysqlSocket.dir).resolve("mysql.sock"));
            Files.delete(Path.of(MysqlSocket.dir));
            MysqlSocket.ensureAtBoot();
            check("the folder gone: made again at the start, mysql's, no restart", Files.isDirectory(Path.of(MysqlSocket.dir)) && restarts() == 0
                    && "mysql".equals(Files.getOwner(Path.of(MysqlSocket.dir), LinkOption.NOFOLLOW_LINKS).getName()));

            System.out.println("\n== 2b. A new server: MySQL's my.cnf includes no conf.d (measured: the console's MySQL) ==");
            reset();
            Files.delete(root.resolve("conf.d"));
            Files.writeString(root.resolve("my.cnf"), "[mysqld]\nbind-address = 127.0.0.1\n\n[client]\ndefault-character-set = utf8mb4\n");
            check("MySQL there by its my.cnf alone", MysqlSocket.installed());
            r = MysqlSocket.ensure(log::add);
            String cnf = Files.readString(root.resolve("my.cnf"));
            check("moved (" + r + "): conf.d made next to my.cnf (rwxr-xr-x), my.cnf including it, the rest of my.cnf as it was",
                    r == null && MysqlSocket.moved() && Files.isDirectory(root.resolve("conf.d"))
                            && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("conf.d"))).equals("rwxr-xr-x")
                            && cnf.startsWith("[mysqld]\nbind-address = 127.0.0.1\n\n[client]\ndefault-character-set = utf8mb4\n")
                            && cnf.endsWith("!includedir " + root.resolve("conf.d") + "/\n"));
            // conf.d gone (removed by hand, the socket's file with it) while my.cnf still names it: made again, the line once.
            Files.delete(root.resolve("conf.d").resolve(MysqlSocket.CONF));
            Files.delete(root.resolve("conf.d"));
            r = MysqlSocket.ensure(log::add);
            check("  conf.d removed by hand: made again (" + r + "), my.cnf's line not added a second time",
                    r == null && Files.isDirectory(root.resolve("conf.d")) && Files.readString(root.resolve("my.cnf")).split("!includedir", -1).length == 2);
            reset();
            Files.delete(root.resolve("conf.d"));
            r = MysqlSocket.ensure(log::add);
            check("no my.cnf, no conf.d: MySQL is not installed here, nothing done (" + r + ")", r != null && !MysqlSocket.installed()
                    && restarts() == 0 && !Files.exists(root.resolve("conf.d")));

            System.out.println("\n== 2c. MySQL installed again from the terminal menu: my.cnf written again, without its line ==");
            reset();
            Files.writeString(root.resolve("conf.d").resolve(MysqlSocket.CONF), MysqlSocket.confText());
            Files.writeString(root.resolve("my.cnf"), "[mysqld]\nbind-address = 127.0.0.1\n\n[client]\ndefault-character-set = utf8mb4\n");
            check("the panel's configuration there, MySQL on /tmp (measured on the VM, 22/12/2026)", MysqlSocket.moved()
                    && !MysqlSocket.isSocket(Path.of(MysqlSocket.socket())) && MysqlSocket.isSocket(root.resolve("tmp/mysql.sock")));
            r = MysqlSocket.ensure(log::add);
            cnf = Files.readString(root.resolve("my.cnf"));
            check("moved again (" + r + "): my.cnf's line back once, MySQL restarted once, on its socket, PHP's default socket written",
                    r == null && cnf.split("!includedir", -1).length == 2 && restarts() == 1
                            && MysqlSocket.isSocket(Path.of(MysqlSocket.socket())) && afterMoves == 1);
            asked.clear();
            check("  the second time: nothing restarted", MysqlSocket.ensure(log::add) == null && restarts() == 0);
            reset();
            Files.writeString(root.resolve("conf.d").resolve(MysqlSocket.CONF), MysqlSocket.confText());
            Files.writeString(root.resolve("my.cnf"), "[mysqld]\n");
            comesBack = false;
            r = MysqlSocket.ensure(log::add);
            check("  MySQL not coming back on it even so: refused (" + r + "), the configuration gone, restarted again, on /tmp, PHP's default socket written back",
                    r != null && !MysqlSocket.moved() && restarts() == 2 && MysqlSocket.isSocket(root.resolve("tmp/mysql.sock")) && afterMoves == 1);
            reset();
            Files.writeString(root.resolve("my.cnf"), "[mysqld]\n");
            Files.delete(root.resolve("conf.d"));
            Path other = root.resolve("other.d");
            Files.createDirectories(other);
            List<String> keepOne = MysqlSocket.confDirs;
            MysqlSocket.confDirs = List.of(other.toString());
            try {
                MysqlSocket.confDirMade(log::add);
                check("another layout's folder (not next to my.cnf): my.cnf not touched", Files.readString(root.resolve("my.cnf")).equals("[mysqld]\n"));
            } finally {
                MysqlSocket.confDirs = keepOne;
            }

            System.out.println("\n== 3. Not moved ==");
            reset();
            comesBack = false;
            r = MysqlSocket.ensure(log::add);
            check("MySQL not coming back with its new socket: refused (" + r + ")", r != null && !MysqlSocket.moved());
            check("  put back as it was: the configuration gone, restarted again, its socket in /tmp, PHP's file not changed", restarts() == 2
                    && MysqlSocket.isSocket(root.resolve("tmp/mysql.sock")) && afterMoves == 0 && !PhpIsolation.text().contains("default_socket"));
            reset();
            running = false;
            r = MysqlSocket.ensure(log::add);
            check("MySQL not running: refused, nothing written (" + r + ")", r != null && !MysqlSocket.moved() && restarts() == 0);
            reset();
            Files.createDirectories(root.resolve("run"));
            Files.createSymbolicLink(Path.of(MysqlSocket.dir), root.resolve("tmp"));
            r = MysqlSocket.ensure(log::add);
            check("the folder a link: refused, nothing written (" + r + ")", r != null && !MysqlSocket.moved() && restarts() == 0);
            reset();
            asked.clear();
            MysqlSocket.ensureAtBoot();
            check("at a start before any move: nothing", asked.isEmpty() && !Files.exists(Path.of(MysqlSocket.dir)));
        } finally {
            if (server != null) server.close();
            MysqlSocket.confDirs = keepDirs;
            MysqlSocket.myCnfs = keepCnfs;
            MysqlSocket.dir = keepDir;
            MysqlSocket.afterMove = keepAfter;
            MysqlSocket.runner = keepRunner;
            MysqlSocket.wait = keepWait;
            if (root != null) try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
