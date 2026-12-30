package org.daemoxcp.web.db;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The panel's connections to the MySQL of this server, as root or as any other account: the only way in, over MySQL's
 * Unix socket, and only once the process listening there is known to be MySQL's own user.
 *
 * <p>Security review 01/12/2026, F17, F24, F26, F37, F38, F39, F50, F63. Until then every connection went over TCP to
 * "localhost" or 127.0.0.1:3306 with TLS optional, any server certificate accepted and the server's RSA key taken from
 * the server: whatever held port 3306 got the root password. Port 3306 is not privileged, and a site's PHP shares the
 * host's addresses, so while MySQL restarts (or on ::1, where it does not listen) a site's user could hold it. The socket
 * instead is a file: in {@code /var/run/mysql} (MysqlSocket, mysql's folder, where nobody else creates anything) once
 * moved, otherwise {@code /tmp/mysql.sock}, where anyone could create one while MySQL is down; so wherever it is, the
 * panel first asks the kernel who is listening (LOCAL_PEERCRED, which nobody can forge) and talks only to the user
 * {@value #MYSQL_USER}. The password then never leaves for anyone else, and TLS adds nothing on a socket (MySQL counts a
 * socket as secure transport, require_secure_transport included).
 *
 * <p>The mysql and mysqldump programs (the backups, the TLS status' second way) cannot check who listens: they are given
 * the same socket, checked here just before (cliSocket).
 */
public final class MysqlLocal {

    private MysqlLocal() {}

    /** The user mysqld runs as on FreeBSD (the package's, uid 88). */
    public static final String MYSQL_USER = "mysql";
    /** Where MySQL's socket is when the panel has not moved it (the FreeBSD package's default). */
    static final String DEFAULT_SOCKET = "/tmp/mysql.sock";

    /** Who must be listening, and where; tests point them elsewhere. */
    static volatile String expectedUser = MYSQL_USER;
    static volatile Path socketOverride;

    /** How long a connection waits for MySQL by default: to connect, and for each answer. */
    public static final int CONNECT_TIMEOUT_MS = 10_000;

    /** A database name as the panel's URLs may carry it ("" none). */
    private static final Pattern DATABASE = Pattern.compile("[A-Za-z0-9_$]{0,64}");

    /** MySQL's socket: in MySQL's own folder once moved (MysqlSocket), otherwise where the package puts it. */
    public static Path socket() {
        Path o = socketOverride;
        if (o != null) return o;
        return Path.of(org.daemoxcp.web.system.MysqlSocket.moved() ? org.daemoxcp.web.system.MysqlSocket.socket() : DEFAULT_SOCKET);
    }

    /**
     * A channel to MySQL's socket whose listener is MySQL's user; IOException otherwise, before a byte is sent. The
     * caller closes it.
     */
    static SocketChannel open() throws IOException {
        Path socket = socket();
        SocketChannel c = SocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            c.connect(UnixDomainSocketAddress.of(socket));
            String who = listener(c);
            if (!expectedUser.equals(who))
                throw new IOException("the socket " + socket + " is not MySQL's: it is held by the user " + who + ", not " + expectedUser);
            return c;
        } catch (IOException | RuntimeException e) {
            c.close();
            throw e;
        }
    }

    /** The user of the process listening on the other end, as the kernel says it. */
    static String listener(SocketChannel c) throws IOException {
        try {
            return c.getOption(jdk.net.ExtendedSocketOptions.SO_PEERCRED).user().getName();
        } catch (UnsupportedOperationException e) {
            throw new IOException("the listener of MySQL's socket cannot be known here: " + e.getMessage());
        }
    }

    /**
     * The URL of a connection: the host is only a name, the socket factory goes to MySQL's socket. No TLS on the socket.
     * caching_sha2_password goes through MysqlSocketPassword, which on full authentication sends the password as MySQL's
     * own programs do on a socket; Connector/J's own would ask for the server's RSA key, which MySQL on a socket takes
     * for the password. No RSA key is ever asked. Pure.
     */
    static String url(String database, int timeoutMs) {
        if (database == null) database = "";
        if (!DATABASE.matcher(database).matches()) throw new IllegalArgumentException("not a database name: " + database);
        return "jdbc:mysql://localhost/" + database + "?socketFactory=" + MysqlSocketFactory.class.getName()
                + "&sslMode=DISABLED&allowPublicKeyRetrieval=false&authenticationPlugins=" + MysqlSocketPassword.class.getName()
                + "&connectTimeout=" + timeoutMs + "&socketTimeout=" + (timeoutMs * 6);
    }

    /** A connection to the local MySQL as this account, to this database ("" none), which the caller closes. */
    public static Connection connect(String user, String password, String database) throws SQLException {
        return connect(user, password, database, CONNECT_TIMEOUT_MS);
    }

    /** The same, waiting at most {@code timeoutMs} to connect and six times as long for each answer. */
    public static Connection connect(String user, String password, String database, int timeoutMs) throws SQLException {
        return DriverManager.getConnection(url(database, timeoutMs), user, password);
    }

    /** As root, the panel's own account on this MySQL. */
    public static Connection root(String password, String database) throws SQLException {
        return connect("root", password, database);
    }

    /** How long {@link #ready} waits for a MySQL that runs, or is starting, and does not answer yet. */
    static volatile java.time.Duration coming = java.time.Duration.ofSeconds(20);
    /** MySQL runs, or is starting; tests say it themselves. */
    static volatile java.util.function.BooleanSupplier atWork = () -> org.daemoxcp.web.system.PackageServices.runsOrStarts("mysql-server");

    /**
     * MySQL waited for, by the steps that speak to it right after a restart or at the start of the server: true as soon
     * as it answers (a refused account is an answer), false when it neither runs nor starts, or after {@link #coming}.
     */
    public static boolean ready(String password) {
        long end = System.nanoTime() + coming.toNanos();
        while (true) {
            try (Connection c = connect("root", password, "", 5000)) {
                return true;
            } catch (SQLException e) {
                // 08: nobody at the other end. Anything else was said by MySQL.
                if (e.getSQLState() != null && !e.getSQLState().startsWith("08")) return true;
            }
            if (System.nanoTime() >= end || !atWork.getAsBoolean()) return false;
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /**
     * The options that send the mysql and mysqldump programs to the same socket, after checking who listens there now.
     * IOException if it is not MySQL: then the program is not started, and no password leaves.
     */
    public static List<String> cliSocket() throws IOException {
        Path socket = socket();
        try (SocketChannel ignored = open()) {
            return List.of("--protocol=SOCKET", "--socket=" + socket);
        }
    }

    /** The level to log a failure with: MySQL off, or not answering yet, is a state of the server and no fault of the panel's. */
    public static java.util.logging.Level level(Throwable e) {
        return e instanceof SQLException s && s.getSQLState() != null && s.getSQLState().startsWith("08") ? java.util.logging.Level.INFO : java.util.logging.Level.WARNING;
    }

    /**
     * What was not done because of MySQL, in the log: an INFO when it is off or does not answer yet, a WARNING otherwise. A start's
     * work says it here: the update program goes back at a WARNING, and at the name of an exception, so with MySQL turned off on
     * purpose no update could end (30/12/2026).
     */
    public static void notDone(java.util.logging.Logger log, String what, Throwable e) {
        java.util.logging.Level level = level(e);
        log.log(level, what + ": " + (level == java.util.logging.Level.INFO ? "MySQL does not answer" : e instanceof Exception x ? said(x) : e.getClass().getSimpleName()));
    }

    /**
     * What failed in MySQL, said for a page: its error number and SQLSTATE, never its text, which may hold a name, a
     * path or a value (rule r19: the log has it); another exception by its kind alone.
     */
    public static String said(Exception e) {
        if (e instanceof SQLException q) {
            List<String> parts = new java.util.ArrayList<>();
            if (q.getErrorCode() != 0) parts.add("MySQL error " + q.getErrorCode());
            if (q.getSQLState() != null && q.getSQLState().matches("[0-9A-Z]{5}")) parts.add("SQLSTATE " + q.getSQLState());
            if (!parts.isEmpty()) return String.join(", ", parts);
        }
        return e.getClass().getSimpleName();
    }
}
