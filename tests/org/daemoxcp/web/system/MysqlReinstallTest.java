package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * MysqlReinstall: before the terminal menu installs MySQL again, the TLS configuration and the certificates' folder of
 * the MySQL of before are renamed aside, nothing deleted (22/12/2026, the release round of 1.0.0). A first installation
 * (nothing there: nothing done), a reinstall (both renamed, the socket's file left), a name already taken and a link in
 * place of the folder (refused, nothing renamed), the second rename failing (the first put back).
 *
 * Plain files in a folder of its own: runs as any user.
 */
public class MysqlReinstallTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Path root;
    static final String SUFFIX = ".before-reinstall-20261222T031400Z";

    static void reset() throws IOException {
        if (root != null) remove(root);
        root = Files.createTempDirectory("mysqlreinstall");
        Files.createDirectories(root.resolve("conf.d"));
        MysqlReinstall.tlsConfs = List.of(root.resolve("conf.d/panel-ssl.cnf").toString(), root.resolve("my.cnf.d/panel-ssl.cnf").toString());
        MysqlSslDir.dir = root.resolve("mysql/ssl");
    }

    static void remove(Path p) throws IOException {
        try (Stream<Path> s = Files.walk(p)) {
            for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
        }
    }

    /** A MySQL of before as the panel leaves it: TLS required with a CRL, the CA, its list, a client certificate. */
    static void before() throws IOException {
        Files.writeString(root.resolve("conf.d/panel-ssl.cnf"), "[mysqld]\nrequire_secure_transport = ON\nssl_crl = " + MysqlSslDir.dir.resolve("ca-crl.pem") + "\n");
        Files.writeString(root.resolve("conf.d/panel-socket.cnf"), MysqlSocket.confText());
        Files.createDirectories(MysqlSslDir.dir.resolve("crl"));
        for (String f : List.of("ca-cert.pem", "ca-key.pem", "ca-crl.pem", "crl/index.txt", "client-cert.pem"))
            Files.writeString(MysqlSslDir.dir.resolve(f), f);
    }

    public static void main(String[] args) throws Exception {
        List<String> keepConfs = MysqlReinstall.tlsConfs;
        Path keepSsl = MysqlSslDir.dir;
        Clock keepClock = MysqlReinstall.clock;
        MysqlReinstall.clock = Clock.fixed(Instant.parse("2026-12-22T03:14:00Z"), ZoneOffset.UTC);
        try {
            System.out.println("== 1. The name ==");
            check("the suffix in UTC: " + MysqlReinstall.suffix(MysqlReinstall.clock), MysqlReinstall.suffix(MysqlReinstall.clock).equals(SUFFIX)
                    && MysqlReinstall.suffix(Clock.fixed(Instant.parse("2026-12-22T03:14:00Z"), ZoneOffset.ofHours(1))).equals(SUFFIX));
            check("  it does not end in .cnf: MySQL's !includedir leaves it out", !("panel-ssl.cnf" + SUFFIX).endsWith(".cnf"));

            System.out.println("\n== 2. A first installation ==");
            reset();
            List<String> lines = MysqlReinstall.setAside();
            check("nothing there: nothing done, nothing said", lines.isEmpty() && !Files.exists(root.resolve("mysql")));

            System.out.println("\n== 3. MySQL installed again ==");
            reset();
            before();
            lines = MysqlReinstall.setAside();
            Path aside = root.resolve("mysql/ssl" + SUFFIX);
            check("two things said: " + lines, lines.size() == 2);
            check("  the TLS configuration renamed in its folder, its text as it was",
                    !Files.exists(root.resolve("conf.d/panel-ssl.cnf")) && Files.readString(root.resolve("conf.d/panel-ssl.cnf" + SUFFIX)).contains("require_secure_transport = ON"));
            check("  the certificates' folder renamed whole: the CA's key, its list, OpenSSL's database, the client certificate",
                    !Files.exists(MysqlSslDir.dir) && Files.isRegularFile(aside.resolve("ca-key.pem")) && Files.isRegularFile(aside.resolve("ca-crl.pem"))
                            && Files.isRegularFile(aside.resolve("crl/index.txt")) && Files.isRegularFile(aside.resolve("client-cert.pem")));
            check("  the socket's file left where it is", Files.readString(root.resolve("conf.d/panel-socket.cnf")).equals(MysqlSocket.confText()));

            System.out.println("\n== 4. Refused, nothing renamed ==");
            reset();
            before();
            Files.createDirectories(root.resolve("mysql/ssl" + SUFFIX));
            String why = null;
            try {
                MysqlReinstall.setAside();
            } catch (IOException e) {
                why = e.getMessage();
            }
            check("a name already taken: refused (" + why + "), both where they were", why != null && why.contains("there already")
                    && Files.isRegularFile(root.resolve("conf.d/panel-ssl.cnf")) && Files.isRegularFile(MysqlSslDir.dir.resolve("ca-key.pem")));
            reset();
            Files.createDirectories(root.resolve("mysql"));
            Files.createDirectories(root.resolve("elsewhere"));
            Files.createSymbolicLink(MysqlSslDir.dir, root.resolve("elsewhere"));
            Files.writeString(root.resolve("conf.d/panel-ssl.cnf"), "[mysqld]\n");
            why = null;
            try {
                MysqlReinstall.setAside();
            } catch (IOException e) {
                why = e.getMessage();
            }
            check("a link in place of the certificates' folder: refused (" + why + "), the TLS configuration not renamed",
                    why != null && Files.isSymbolicLink(MysqlSslDir.dir) && Files.isRegularFile(root.resolve("conf.d/panel-ssl.cnf")));
            reset();
            Files.createDirectories(root.resolve("conf.d/panel-ssl.cnf"));
            why = null;
            try {
                MysqlReinstall.setAside();
            } catch (IOException e) {
                why = e.getMessage();
            }
            check("a folder in place of the TLS configuration: refused (" + why + ")", why != null && why.contains("not a regular file"));

            System.out.println("\n== 5. The second rename fails: the first put back ==");
            reset();
            before();
            // The certificates' folder's rename refused (as a full disk or a read-only file system would), after the
            // configuration's went.
            MysqlReinstall.Mover keepMover = MysqlReinstall.mover;
            MysqlReinstall.mover = (from, to) -> {
                if (from.equals(MysqlSslDir.dir)) throw new java.nio.file.AccessDeniedException(from.toString());
                keepMover.move(from, to);
            };
            why = null;
            try {
                MysqlReinstall.setAside();
            } catch (IOException e) {
                why = e.getMessage();
            } finally {
                MysqlReinstall.mover = keepMover;
            }
            check("the folder's rename refused (" + why + "), the TLS configuration put back, nothing aside",
                    why != null && Files.isRegularFile(root.resolve("conf.d/panel-ssl.cnf")) && !Files.exists(root.resolve("conf.d/panel-ssl.cnf" + SUFFIX))
                            && Files.isDirectory(MysqlSslDir.dir) && !Files.exists(root.resolve("mysql/ssl" + SUFFIX)));
        } finally {
            MysqlReinstall.tlsConfs = keepConfs;
            MysqlSslDir.dir = keepSsl;
            MysqlReinstall.clock = keepClock;
            if (root != null) remove(root);
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
