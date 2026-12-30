package org.daemoxcp.web.db;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * The panel's connections to this server's MySQL (MysqlLocal; security review 01/12/2026, F17, F24, F26, F37, F38, F39,
 * F50, F63). Before, every one went as root over TCP to "localhost" or 127.0.0.1:3306, TLS optional and any server
 * certificate accepted: whatever held port 3306 (a site's PHP, while MySQL restarts) got root's password. Now they go
 * over MySQL's Unix socket, and only once the kernel says the listener is MySQL's user.
 *
 * <ol>
 *   <li>the URL: the socket factory, no TLS, the timeouts, a database name checked;</li>
 *   <li>a listener that is not MySQL's user (this test's own): refused before a byte is read or sent, whatever it says;
 *       the same listener, taken for MySQL's, does receive root's name (so the check is what stops it); a socket that is
 *       not there; a listener that never answers is left after the timeout;</li>
 *   <li>the real MySQL of the VM, with root's password from the panel's secrets file (PANEL_SECRETS=its path): root at
 *       localhost over the socket, no TLS, require_secure_transport ON as well, a wrong password refused by MySQL
 *       itself, the mysql program with cliSocket, the TLS status; and full authentication (MySQL's cache of password
 *       hashes empty, as after MySQL starts or FLUSH PRIVILEGES): a new account and root get in, where Connector/J's own
 *       caching_sha2_password (the URL before 05/12/2026) is refused; the password never goes in clear over TCP;</li>
 *   <li>the installation script: who listens is checked with sockstat before root's new password goes, and on FreeBSD
 *       the check itself is run against the real socket and a listener that is not MySQL's;</li>
 *   <li>the sources: no root URL over TCP left, no certificate taken on trust, every mysql and mysqldump as root given
 *       the checked socket.</li>
 * </ol>
 *
 * Run it on the VM as root, from a folder linking src/ (the sources are read):
 *   PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp tests:daemoxcp-web.jar org.daemoxcp.web.db.MysqlLocalTest
 */
public class MysqlLocalTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        url();
        fakeListener();
        ready();
        try {
            realMysql();
        } catch (Exception e) {
            check("the real MySQL: " + e, false);
        }
        installer();
        sources();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    // ---------- 1 ----------

    static boolean refusedName(String db) {
        try {
            MysqlLocal.url(db, 1000);
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    static void url() {
        System.out.println("\n== 1. The URL ==");
        String u = MysqlLocal.url("mysql", 5000);
        check("MySQL's socket through the factory, no TLS, no RSA key asked, our caching_sha2_password, the timeouts: " + u,
                u.equals("jdbc:mysql://localhost/mysql?socketFactory=org.daemoxcp.web.db.MysqlSocketFactory"
                        + "&sslMode=DISABLED&allowPublicKeyRetrieval=false&authenticationPlugins=org.daemoxcp.web.db.MysqlSocketPassword"
                        + "&connectTimeout=5000&socketTimeout=30000"));
        check("  no database: null and \"\" alike", MysqlLocal.url(null, 1).startsWith("jdbc:mysql://localhost/?")
                && MysqlLocal.url("", 1).equals(MysqlLocal.url(null, 1)));
        check("  a database name that could add an option or a path is refused",
                refusedName("a?b") && refusedName("a&socketFactory=x") && refusedName("../x") && refusedName("a b")
                        && refusedName("db;") && refusedName("a".repeat(65)) && !refusedName("db_1$x"));
    }

    // ---------- 2 ----------

    /** A fake MySQL on a Unix socket of this process: it sends a server greeting and keeps what it receives. */
    static final class Fake implements AutoCloseable {
        final Path path;
        final ServerSocketChannel server;
        final AtomicInteger accepted = new AtomicInteger();
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final boolean greet;
        final Thread thread;

        Fake(Path path, boolean greet) throws IOException {
            this.path = path;
            this.greet = greet;
            server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            server.bind(UnixDomainSocketAddress.of(path));
            thread = new Thread(this::serve, "fake-mysql");
            thread.setDaemon(true);
            thread.start();
        }

        void serve() {
            while (server.isOpen()) {
                try (SocketChannel c = server.accept()) {
                    accepted.incrementAndGet();
                    if (greet) c.write(ByteBuffer.wrap(greeting()));
                    InputStream in = Channels.newInputStream(c);
                    byte[] b = new byte[4096];
                    int n;
                    // A greeting answered: the client's answer, then this fake closes. Without one: wait until the
                    // client goes.
                    while ((n = in.read(b)) > 0) {
                        synchronized (received) { received.write(b, 0, n); }
                        if (greet) break;
                    }
                } catch (IOException e) {
                    // closed
                }
            }
        }

        int bytes() { synchronized (received) { return received.size(); } }

        String text() { synchronized (received) { return received.toString(StandardCharsets.ISO_8859_1); } }

        @Override public void close() throws IOException {
            server.close();
            Files.deleteIfExists(path);
        }
    }

    /** MySQL's HandshakeV10, as a server sends it first: protocol 41, mysql_native_password. */
    static byte[] greeting() {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.write(10);
        p.writeBytes("8.4.7\0".getBytes(StandardCharsets.US_ASCII));
        p.writeBytes(new byte[]{1, 0, 0, 0});
        p.writeBytes("abcdefgh".getBytes(StandardCharsets.US_ASCII));
        p.write(0);
        int caps = 0x1 | 0x2 | 0x4 | 0x8 | 0x200 | 0x2000 | 0x8000 | 0x20000 | 0x80000 | 0x200000;
        p.write(caps & 0xff);
        p.write((caps >> 8) & 0xff);
        p.write(255);
        p.writeBytes(new byte[]{2, 0});
        p.write((caps >> 16) & 0xff);
        p.write((caps >> 24) & 0xff);
        p.write(21);
        p.writeBytes(new byte[10]);
        p.writeBytes("ijklmnopqrst\0".getBytes(StandardCharsets.US_ASCII));
        p.writeBytes("mysql_native_password\0".getBytes(StandardCharsets.US_ASCII));
        byte[] payload = p.toByteArray();
        byte[] out = new byte[payload.length + 4];
        out[0] = (byte) payload.length;
        out[1] = (byte) (payload.length >> 8);
        out[2] = (byte) (payload.length >> 16);
        out[3] = 0;
        System.arraycopy(payload, 0, out, 4, payload.length);
        return out;
    }

    static String failure(ThrowingRunnable r) {
        try {
            r.run();
            return null;
        } catch (Exception e) {
            Throwable t = e;
            // Connector/J's CommunicationsException is an SQLException: said as such, whatever its own name.
            StringBuilder s = new StringBuilder(e instanceof SQLException ? "[SQLException] " : "");
            while (t != null) {
                s.append(t.getClass().getSimpleName()).append(": ").append(t.getMessage()).append(" | ");
                t = t.getCause();
            }
            return s.toString();
        }
    }

    interface ThrowingRunnable { void run() throws Exception; }

    static void waitFor(java.util.function.BooleanSupplier done, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!done.getAsBoolean() && System.currentTimeMillis() < end) Thread.sleep(20);
    }

    static void fakeListener() throws Exception {
        System.out.println("\n== 2. A listener that is not MySQL's ==");
        String me = System.getProperty("user.name");
        Path dir = Files.createTempDirectory("mysql-local-");
        Path sock = dir.resolve("fake.sock");
        try (Fake fake = new Fake(sock, true)) {
            MysqlLocal.socketOverride = sock;
            MysqlLocal.expectedUser = MysqlLocal.MYSQL_USER;
            String why = failure(() -> MysqlLocal.open().close());
            check("the kernel says who listens: " + me + ", not mysql, and the channel is refused: " + why,
                    why != null && why.contains("held by the user " + me));
            String jdbc = failure(() -> MysqlLocal.root("Secret-Root-Pw-42", "mysql").close());
            check("  a JDBC connection as root fails: " + jdbc, jdbc != null && jdbc.startsWith("[SQLException]") && jdbc.contains("held by the user " + me));
            String cli = failure(MysqlLocal::cliSocket);
            check("  the mysql program gets no socket: " + cli, cli != null && cli.contains("not MySQL's"));
            waitFor(() -> fake.accepted.get() >= 3, 2000);
            Thread.sleep(300);
            check("  the fake was reached (" + fake.accepted.get() + " times) and received nothing at all: " + fake.bytes()
                    + " bytes", fake.accepted.get() >= 3 && fake.bytes() == 0);

            // The same fake taken for MySQL: Connector/J answers its greeting with root's name. Only the check stops that.
            MysqlLocal.expectedUser = me;
            String taken = failure(() -> MysqlLocal.connect("root", "Secret-Root-Pw-42", "mysql", 3000).close());
            waitFor(() -> fake.bytes() > 0, 3000);
            check("  taken for MySQL (the check off), the same fake does receive the login of root: " + fake.bytes()
                    + " bytes, the connection then " + taken, fake.text().contains("root") && taken != null && taken.startsWith("[SQLException]"));
            check("  and the channel itself is accepted for the user that listens", failure(() -> MysqlLocal.open().close()) == null);
        } finally {
            MysqlLocal.expectedUser = MysqlLocal.MYSQL_USER;
            MysqlLocal.socketOverride = null;
        }

        MysqlLocal.socketOverride = dir.resolve("none.sock");
        String none = failure(() -> MysqlLocal.root("x", "").close());
        check("no socket there: SQLException, at once: " + none, none != null && none.startsWith("[SQLException]") && none.contains("No such file"));
        MysqlLocal.socketOverride = null;

        // A listener of the right user that never answers: the read waits socketTimeout (6 x 1000 ms), then gives up.
        Path silent = dir.resolve("silent.sock");
        try (Fake fake = new Fake(silent, false)) {
            MysqlLocal.socketOverride = silent;
            MysqlLocal.expectedUser = me;
            long t0 = System.currentTimeMillis();
            // In a thread of its own, waited at most 20 s: a timeout that does not work fails here instead of hanging.
            java.util.concurrent.ExecutorService one = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "silent-connect");
                t.setDaemon(true);
                return t;
            });
            String slow;
            try {
                slow = one.submit(() -> failure(() -> MysqlLocal.connect("root", "x", "", 1000).close())).get(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                slow = "still waiting after 20 s";
            }
            one.shutdownNow();
            long took = System.currentTimeMillis() - t0;
            check("a listener that never answers is left after the timeout (" + took + " ms): " + slow,
                    slow != null && slow.contains("SocketTimeoutException") && took >= 4000 && took < 20_000);
        } finally {
            MysqlLocal.expectedUser = MysqlLocal.MYSQL_USER;
            MysqlLocal.socketOverride = null;
        }
        Files.deleteIfExists(dir);
    }

    // ---------- 3 ----------

    static String one(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(rs.getMetaData().getColumnCount()) : null;
        }
    }

    /** MySQL waited for: nobody there and nobody starting, starting for ever, there after a while, there and refusing root. */
    static void ready() throws Exception {
        System.out.println("\n== ready(): MySQL just restarted is waited for ==");
        Path was = MysqlLocal.socketOverride;
        java.util.function.BooleanSupplier work = MysqlLocal.atWork;
        java.time.Duration wait = MysqlLocal.coming;
        String user = MysqlLocal.expectedUser;
        Path dir = Files.createTempDirectory(Path.of("/tmp"), "rdy.");
        Path sock = dir.resolve("s");
        try {
            MysqlLocal.socketOverride = sock;
            MysqlLocal.expectedUser = System.getProperty("user.name");
            MysqlLocal.coming = java.time.Duration.ofSeconds(3);
            MysqlLocal.atWork = () -> false;
            long t = System.nanoTime();
            check("nobody there, nobody starting: no at once", !MysqlLocal.ready("x") && System.nanoTime() - t < 2_000_000_000L);
            MysqlLocal.atWork = () -> true;
            t = System.nanoTime();
            boolean never = MysqlLocal.ready("x");
            long ms = (System.nanoTime() - t) / 1_000_000;
            check("starting and never there: no after the wait (" + ms + " ms)", !never && ms >= 2900 && ms < 9000);
            // A MySQL that refuses root (error 1045, in the greeting's place): an answer
            Thread late = new Thread(() -> {
                try {
                    Thread.sleep(1200);
                    try (java.nio.channels.ServerSocketChannel s = java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
                        s.bind(java.net.UnixDomainSocketAddress.of(sock));
                        try (java.nio.channels.SocketChannel c = s.accept()) {
                            byte[] text = "#28000Access denied".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(7 + text.length);
                            b.put((byte) (3 + text.length)).put((byte) 0).put((byte) 0).put((byte) 0).put((byte) 0xff).put((byte) 0x15).put((byte) 0x04).put(text).flip();
                            c.write(b);
                            Thread.sleep(500);
                        }
                    }
                } catch (Exception e) {
                    System.out.println("  the late MySQL: " + e);
                }
            });
            late.start();
            t = System.nanoTime();
            boolean came = MysqlLocal.ready("x");
            ms = (System.nanoTime() - t) / 1_000_000;
            check("there after a while, and refusing root: yes, waited for (" + ms + " ms)", came && ms >= 1100);
            late.join(5000);
        } finally {
            MysqlLocal.socketOverride = was;
            MysqlLocal.atWork = work;
            MysqlLocal.coming = wait;
            MysqlLocal.expectedUser = user;
            Files.deleteIfExists(sock);
            Files.deleteIfExists(dir);
        }
    }

    static void realMysql() throws Exception {
        System.out.println("\n== 3. The real MySQL ==");
        String secrets = System.getenv("PANEL_SECRETS");
        if (secrets == null || secrets.isEmpty()) {
            System.out.println("  (no PANEL_SECRETS: the real MySQL is checked on the VM)");
            return;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(secrets))) { p.load(in); }
        String pw = p.getProperty(org.daemoxcp.web.security.PanelSecrets.MYSQL_ROOT_PASSWORD, "");
        check("root's password read from the panel's secrets file", !pw.isEmpty());

        Path sock = MysqlLocal.socket();
        check("the socket is MySQL's, where the panel put it: " + sock, Files.exists(sock)
                && (sock.toString().equals(org.daemoxcp.web.system.MysqlSocket.socket()) || sock.toString().equals("/tmp/mysql.sock")));
        try (Connection c = MysqlLocal.root(pw, "mysql")) {
            check("  root at localhost: " + one(c, "SELECT CURRENT_USER()"), "root@localhost".equals(one(c, "SELECT CURRENT_USER()")));
            String type = one(c, "SELECT CONNECTION_TYPE FROM performance_schema.threads WHERE PROCESSLIST_ID = CONNECTION_ID()");
            check("  over the socket, as MySQL says it: " + type, "Socket".equals(type));
            check("  without TLS (nothing to encrypt on a socket)", "".equals(one(c, "SHOW SESSION STATUS LIKE 'Ssl_cipher'")));
            String rst = one(c, "SELECT @@GLOBAL.require_secure_transport");
            if ("0".equals(rst)) {
                try (Statement st = c.createStatement()) {
                    st.execute("SET GLOBAL require_secure_transport = ON");
                    try (Connection again = MysqlLocal.root(pw, "")) {
                        check("  with require_secure_transport ON as well: the socket counts as secure",
                                "root@localhost".equals(one(again, "SELECT CURRENT_USER()")));
                    } catch (SQLException e) {
                        check("  with require_secure_transport ON as well: " + e.getMessage(), false);
                    } finally {
                        st.execute("SET GLOBAL require_secure_transport = OFF");
                    }
                }
            } else {
                check("  require_secure_transport is ON here, and the socket counts as secure", true);
            }
        }
        String wrong = failure(() -> MysqlLocal.root(pw + "x", "").close());
        check("a wrong password: MySQL itself refuses it (1045): " + wrong, wrong != null && wrong.startsWith("[SQLException]") && wrong.contains("Access denied"));

        List<String> opt = MysqlLocal.cliSocket();
        check("cliSocket: " + opt, opt.equals(List.of("--protocol=SOCKET", "--socket=" + sock)));
        try (org.daemoxcp.web.system.MysqlOptionFile options = org.daemoxcp.web.system.MysqlOptionFile.of(pw)) {
            List<String> cmd = new ArrayList<>(List.of(org.daemoxcp.web.system.MysqlClient.MYSQL, options.option()));
            cmd.addAll(opt);
            cmd.addAll(List.of("-u", "root", "-N", "-e", "SELECT CURRENT_USER(), CONNECTION_TYPE FROM performance_schema.threads"
                    + " WHERE PROCESSLIST_ID = CONNECTION_ID()"));
            Process pr = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(pr.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            pr.waitFor();
            check("  the mysql program on it: " + out, out.equals("root@localhost\tSocket"));
        }
        org.json.JSONObject tls = org.daemoxcp.web.system.MysqlTlsStatus.read(pw);
        check("the TLS status read over the socket: " + tls.optString("source") + ", " + tls.optString("tlsState"),
                tls.optBoolean("measured") && "JDBC".equals(tls.optString("source")));
        fullAuthentication(pw);
    }

    /** The URL MysqlLocal had before 05/12/2026: Connector/J's own caching_sha2_password, the RSA key asked. */
    static String connectorJsOwn() {
        return "jdbc:mysql://localhost/?socketFactory=" + MysqlSocketFactory.class.getName()
                + "&sslMode=DISABLED&allowPublicKeyRetrieval=true&connectTimeout=5000&socketTimeout=30000";
    }

    /**
     * Full authentication: MySQL has no hash of the password in its cache (a new account; root after FLUSH PRIVILEGES, as
     * after MySQL starts) and wants the password itself. An account of this test, dropped at the end.
     */
    static void fullAuthentication(String rootPw) throws Exception {
        System.out.println("\n== 3b. Full authentication (MySQL's cache empty) ==");
        String user = "mlt_cold_" + Long.toString(System.nanoTime() & 0xffffff, 36);
        byte[] r = new byte[18];
        new java.security.SecureRandom().nextBytes(r);
        String pw = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(r);
        try (Connection root = MysqlLocal.root(rootPw, "mysql"); Statement st = root.createStatement()) {
            st.execute("CREATE USER '" + user + "'@'localhost' IDENTIFIED WITH caching_sha2_password BY '" + pw + "'");
            try {
                String before = failure(() -> java.sql.DriverManager.getConnection(connectorJsOwn(), user, pw).close());
                check("a new account, Connector/J's own caching_sha2_password (the URL before): refused by MySQL: " + before,
                        before != null && before.contains("Access denied") && before.contains("using password: YES"));
                int full = MysqlSocketPassword.FULL_AUTHENTICATIONS.get();
                try (Connection c = MysqlLocal.connect(user, pw, "")) {
                    check("  through MysqlLocal: in, at once: " + one(c, "SELECT CURRENT_USER()"), (user + "@localhost").equals(one(c, "SELECT CURRENT_USER()")));
                } catch (SQLException e) {
                    check("  through MysqlLocal: " + e.getMessage(), false);
                }
                check("  the password went to MySQL once: " + (MysqlSocketPassword.FULL_AUTHENTICATIONS.get() - full),
                        MysqlSocketPassword.FULL_AUTHENTICATIONS.get() - full == 1);
                full = MysqlSocketPassword.FULL_AUTHENTICATIONS.get();
                try (Connection c = MysqlLocal.connect(user, pw, "")) {
                    check("  again, MySQL's cache full: in with the scramble alone, the password not sent: "
                            + (MysqlSocketPassword.FULL_AUTHENTICATIONS.get() - full) + " times", MysqlSocketPassword.FULL_AUTHENTICATIONS.get() == full
                            && (user + "@localhost").equals(one(c, "SELECT CURRENT_USER()")));
                } catch (SQLException e) {
                    check("  again: " + e.getMessage(), false);
                }
                // MySQL filled its cache with that full authentication: Connector/J's own scramble now passes too.
                String after = failure(() -> java.sql.DriverManager.getConnection(connectorJsOwn(), user, pw).close());
                check("  and it was a full authentication: MySQL now has the hash, Connector/J's own gets in: " + after, after == null);
                String wrong = failure(() -> MysqlLocal.connect(user, pw + "x", "").close());
                check("  a wrong password, cache full: refused: " + wrong, wrong != null && wrong.contains("Access denied"));
                st.execute("FLUSH PRIVILEGES");
                String wrongCold = failure(() -> MysqlLocal.connect(user, pw + "x", "").close());
                check("  a wrong password, cache empty: refused too: " + wrongCold, wrongCold != null && wrongCold.contains("Access denied"));

                // Over TCP (not MySQL's checked socket) the class sends nothing: refused before a byte of the password.
                String tcp = failure(() -> java.sql.DriverManager.getConnection("jdbc:mysql://127.0.0.1:3306/?sslMode=DISABLED"
                        + "&allowPublicKeyRetrieval=false&authenticationPlugins=" + MysqlSocketPassword.class.getName()
                        + "&connectTimeout=5000&socketTimeout=30000", user, pw).close());
                check("  over TCP the class refuses to answer at all: " + tcp, tcp != null && tcp.contains("only to MySQL's own socket"));
            } finally {
                st.execute("DROP USER IF EXISTS '" + user + "'@'localhost'");
            }
            st.execute("FLUSH PRIVILEGES");
        }
        try {
            String rootBefore = failure(() -> java.sql.DriverManager.getConnection(connectorJsOwn(), "root", rootPw).close());
            check("root after FLUSH PRIVILEGES, Connector/J's own: refused (the bug the browser found): " + rootBefore,
                    rootBefore != null && rootBefore.contains("Access denied"));
            int full = MysqlSocketPassword.FULL_AUTHENTICATIONS.get();
            try (Connection c = MysqlLocal.root(rootPw, "")) {
                check("  root through MysqlLocal: in: " + one(c, "SELECT CURRENT_USER()"), "root@localhost".equals(one(c, "SELECT CURRENT_USER()")));
            } catch (SQLException e) {
                check("  root through MysqlLocal: " + e.getMessage(), false);
            }
            check("  with the password itself, once", MysqlSocketPassword.FULL_AUTHENTICATIONS.get() - full == 1);
            check("  and the cache is full again: Connector/J's own gets in as root",
                    failure(() -> java.sql.DriverManager.getConnection(connectorJsOwn(), "root", rootPw).close()) == null);
        } finally {
            warmRoot(rootPw);
        }
    }

    /**
     * Root logs in once with the mysql program, which fills MySQL's cache whatever this class did: a failed run leaves
     * the VM's panel as it found it (the running panel may be one with Connector/J's own plugin).
     */
    static void warmRoot(String rootPw) {
        try (org.daemoxcp.web.system.MysqlOptionFile options = org.daemoxcp.web.system.MysqlOptionFile.of(rootPw)) {
            List<String> cmd = new ArrayList<>(List.of(org.daemoxcp.web.system.MysqlClient.MYSQL, options.option()));
            cmd.addAll(MysqlLocal.cliSocket());
            cmd.addAll(List.of("-u", "root", "-N", "-e", "SELECT 1"));
            Process pr = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            pr.getInputStream().readAllBytes();
            pr.waitFor();
        } catch (Exception e) {
            System.out.println("  (root's hash not put back in MySQL's cache: " + e.getMessage() + ")");
        }
    }

    // ---------- 4 ----------

    static void installer() throws Exception {
        System.out.println("\n== 4. The installation script ==");
        String script = new org.daemoxcp.web.scripts.MysqlScript().getScriptContent();
        int check = script.indexOf("sockstat -luw"), refuse = script.indexOf("root's password is not sent\"\n    exit 1\nfi");
        int first = script.indexOf("mysql --protocol=SOCKET --socket=\"$MYSQL_SOCK\" -u root");
        // The password goes to MySQL twice: to the initialization of a new data folder (--init-file, before MySQL starts:
        // MysqlDataFolderTest), and over the socket when a data folder has a root without one: only after the check.
        int started = script.indexOf("service mysql-server start");
        check("who listens is checked before root's new password goes over the socket", check > started && check < refuse && refuse < first
                && first < script.indexOf("BY '$MYSQL_ROOT_PASSWORD'", refuse)
                && script.lastIndexOf("BY '$MYSQL_ROOT_PASSWORD'", check) < started);
        List<String> bare = new ArrayList<>();
        for (String line : script.split("\n")) {
            String t = line.trim();
            if ((t.startsWith("mysql ") || t.startsWith("if mysql ")) && !t.contains("--socket=\"$MYSQL_SOCK\"")) bare.add(t);
        }
        check("  every mysql of the script goes to that socket: " + bare, bare.isEmpty() && first > 0);

        if (!Files.isExecutable(Path.of("/usr/bin/sockstat"))) {
            System.out.println("  (no sockstat here: the script's check is run on the VM)");
            return;
        }
        String start = "MYSQL_SOCK=$(", end = "fi\n";
        int a = script.indexOf(start), b = script.indexOf(end, script.indexOf("MYSQL_LISTENERS=")) + end.length();
        String snippet = script.substring(a, b) + "echo PASSED\n", words = org.daemoxcp.web.scripts.MysqlDataFolder.SHELL;
        String real = run(words + snippet);
        check("  the real socket passes: " + real, real.endsWith("PASSED"));
        Path dir = Files.createTempDirectory("mysql-script-");
        Path sock = dir.resolve("fake.sock");
        try (Fake fake = new Fake(sock, false)) {
            String forced = words + "MYSQL_SOCK=" + sock + "\n" + snippet.substring(snippet.indexOf("\n") + 1);
            String out = run(forced);
            check("  a listener that is not MySQL's stops it: " + out, out.contains("is not MySQL's (listening: "
                    + System.getProperty("user.name") + ")") && !out.contains("PASSED"));
            String gone = run(words + "MYSQL_SOCK=" + dir.resolve("none.sock") + "\n" + snippet.substring(snippet.indexOf("\n") + 1));
            check("  nobody listening stops it too: " + gone, gone.contains("listening: nobody") && !gone.contains("PASSED"));
        }
        Files.deleteIfExists(dir);
    }

    static String run(String sh) throws Exception {
        Process p = new ProcessBuilder("/bin/sh", "-c", sh).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor();
        return out;
    }

    // ---------- 5 ----------

    static void sources() throws Exception {
        System.out.println("\n== 5. The sources ==");
        List<String> tcpRoot = new ArrayList<>(), trusted = new ArrayList<>(), mysqlUrl = new ArrayList<>(), cli = new ArrayList<>();
        try (Stream<Path> s = Files.walk(Path.of("src/main/java"))) {
            for (Path p : (Iterable<Path>) s.filter(x -> x.toString().endsWith(".java"))::iterator) {
                String name = p.getFileName().toString();
                String text = Files.readString(p, StandardCharsets.UTF_8);
                if (text.contains("jdbc:mysql://127.0.0.1") || text.contains("jdbc:mysql://localhost:") || text.contains(":3306/"))
                    tcpRoot.add(name);
                if (text.contains("trustServerCertificate")) trusted.add(name);
                if (text.contains("\"jdbc:mysql://") && !name.equals("MysqlLocal.java") && !name.equals("ConnectorMysql.java"))
                    mysqlUrl.add(name);
                // A program's line as root: one argument each, or a sh -c line ("mysql " + ..., "| mysql ...").
                boolean asRoot = text.contains("\"-u\", \"root\"") || text.contains(" -u root");
                boolean runsClient = text.contains("MysqlClient.MYSQL, ") || text.contains("MysqlClient.MYSQLDUMP, ")
                        || text.contains("\"mysql \" + ") || text.contains("| mysql ") || text.contains("\"mysqldump\"")
                        || text.contains("\"mysqldump ");
                if (asRoot && runsClient && !name.equals("MysqlScript.java") && !text.contains("MysqlLocal.cliSocket()")) cli.add(name);
            }
        }
        check("no JDBC URL to MySQL over TCP on this machine: " + tcpRoot, tcpRoot.isEmpty());
        check("no server certificate taken on trust: " + trusted, trusted.isEmpty());
        check("a MySQL URL only in MysqlLocal (and ConnectorMysql's, for another machine): " + mysqlUrl, mysqlUrl.isEmpty());
        String connector = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/ConnectorMysql.java"));
        String remote = connector.substring(connector.indexOf("private static java.sql.Connection connectorMysql("));
        check("  ConnectorMysql's own URL only after this machine went to MysqlLocal", remote.indexOf("isLocal(host)) return getLocalRootConnection(")
                < remote.indexOf("\"jdbc:mysql://") && remote.indexOf("isLocal(host)) return getLocalRootConnection(") > 0);
        check("every mysql and mysqldump as root is given the checked socket: " + cli, cli.isEmpty());
    }
}
