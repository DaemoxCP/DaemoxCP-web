package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * MysqlCrl: one MySQL client certificate revoked without touching the others (30/11/2026). The pure parts (serials, the
 * CRL's end, MySQL's configuration with its line), then the CRL and OpenSSL's database made with the real openssl in a
 * folder of its own: what a revocation refuses and what it keeps (checked by openssl verify -crl_check, as MySQL does),
 * a CRL made again when it is not the CA's or near its end, a new CA starting afresh, links not followed, nothing without
 * the panel's own CA.
 *
 * Run as root on the FreeBSD machine (the CRL is root:mysql); it never touches MySQL nor the real folder. What MySQL
 * does with the CRL is measured on the VM itself (MysqlCrl's comment).
 */
public class MysqlCrlTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** openssl with these arguments: its exit code and output. */
    record Run(int code, String out) {}

    static Run openssl(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("/usr/bin/openssl");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        return new Run(p.waitFor(), out);
    }

    static String describe(Path p) throws Exception {
        PosixFileAttributes a = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }

    /** A CA in the folder: ca-key.pem and ca-cert.pem. */
    static void ca(Path ssl, String cn) throws Exception {
        openssl("genrsa", "-out", ssl.resolve("ca-key.pem").toString(), "2048");
        openssl("req", "-new", "-x509", "-key", ssl.resolve("ca-key.pem").toString(), "-days", "7300", "-subj", "/CN=" + cn,
                "-out", ssl.resolve("ca-cert.pem").toString());
    }

    /** A client certificate signed by the CA in the folder, as the SSL page makes them: its PEM, its file in out. */
    static Path cert(Path ssl, Path out, String cn, String days) throws Exception {
        Path key = out.resolve(cn + "-key.pem"), req = out.resolve(cn + "-req.pem"), cert = out.resolve(cn + "-cert.pem");
        openssl("genrsa", "-out", key.toString(), "2048");
        openssl("req", "-new", "-key", key.toString(), "-out", req.toString(), "-subj", "/CN=" + cn + "/O=Panel/C=IT");
        openssl("x509", "-req", "-in", req.toString(), "-days", days, "-CA", ssl.resolve("ca-cert.pem").toString(),
                "-CAkey", ssl.resolve("ca-key.pem").toString(), "-set_serial", MysqlCerts.newSerial(), "-out", cert.toString());
        return cert;
    }

    /** What MySQL does with a client certificate and the CRL: openssl verify with the CRL checked. */
    static boolean taken(Path ssl, Path cert) throws Exception {
        return openssl("verify", "-crl_check", "-CRLfile", ssl.resolve("ca-crl.pem").toString(), "-CAfile",
                ssl.resolve("ca-cert.pem").toString(), cert.toString()).code() == 0;
    }

    static void delete(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. Serials ==");
        check("as OpenSSL's database writes them: upper case, no leading zeros, no colons",
                "DF33".equals(MysqlCrl.normal("00df33")) && "DF33".equals(MysqlCrl.normal("df:33")) && "0".equals(MysqlCrl.normal("000"))
                        && "647FAB26E6F5AB0ED810AD24C8A65B24".equals(MysqlCrl.normal(" 647fab26e6f5ab0ed810ad24c8a65b24 ")));
        check("anything else is none: letters past F, a path, empty, null, 65 digits",
                MysqlCrl.normal("xyz") == null && MysqlCrl.normal("../ca-key") == null && MysqlCrl.normal("") == null
                        && MysqlCrl.normal(null) == null && MysqlCrl.normal("1".repeat(65)) == null);
        java.util.Set<String> serials = new java.util.HashSet<>();
        boolean shaped = true;
        for (int i = 0; i < 2000; i++) {
            String s = MysqlCerts.newSerial();
            java.math.BigInteger v = new java.math.BigInteger(s.substring(2), 16);
            shaped &= s.startsWith("0x") && v.signum() > 0 && v.bitLength() <= 127;
            serials.add(s);
        }
        check("a new serial: 2000 all different, each positive and at most 127 bits (a certificate's serial is 20 bytes at most)",
                shaped && serials.size() == 2000);

        System.out.println("\n== 2. The CRL's end ==");
        ZonedDateTime d = MysqlCrl.nextUpdate("nextUpdate=Nov 25 12:59:25 2046 GMT");
        check("nextUpdate=Nov 25 12:59:25 2046 GMT: " + d, d != null && d.getYear() == 2046 && d.getMonthValue() == 11
                && d.getDayOfMonth() == 25 && d.withZoneSameInstant(ZoneOffset.UTC).getHour() == 12);
        check("a day of one digit, as openssl writes it (two spaces): \"Dec  5 ...\"",
                MysqlCrl.nextUpdate("nextUpdate=Dec  5 01:02:03 2030 GMT") != null);
        check("no end, something else, nothing: none", MysqlCrl.nextUpdate("nextUpdate=NONE") == null
                && MysqlCrl.nextUpdate("lastUpdate=Nov 25 12:59:25 2026 GMT") == null && MysqlCrl.nextUpdate(null) == null);

        System.out.println("\n== 3. MySQL's configuration with the CRL ==");
        String conf = "[mysqld]\nssl-ca=/x/ca-cert.pem\nssl-cert=/x/server-cert.pem\nssl-key=/x/server-key.pem\nrequire_secure_transport=ON\n";
        Path crl = Path.of("/x/ca-crl.pem");
        String with = MysqlCrl.withCrl(conf, crl);
        check("the line right after ssl-key", with.contains("ssl-key=/x/server-key.pem\nssl-crl=/x/ca-crl.pem\nrequire_secure_transport=ON"));
        check("the same again: one line, not two", MysqlCrl.withCrl(with, crl).equals(with));
        check("an old line of either spelling (ssl_crl, ssl-crl) replaced", MysqlCrl.withCrl(conf.replace("[mysqld]\n",
                "[mysqld]\nssl_crl = /old.pem\n  ssl-crl=/older.pem\n"), crl).equals(with));
        check("without the CA's CRL: every ssl-crl line gone, nothing else", MysqlCrl.withCrl(with, null).equals(conf));
        check("no ssl-key: after [mysqld]", MysqlCrl.withCrl("[mysqld]\nport=3306\n", crl).equals("[mysqld]\nssl-crl=/x/ca-crl.pem\nport=3306\n"));
        check("not MySQL's server section: left as it is", MysqlCrl.withCrl("[client]\nssl-key=/k\n", crl).equals("[client]\nssl-key=/k\n"));
        check("  a client's ssl-key before [mysqld] does not count: after the server's", MysqlCrl.withCrl("[client]\nssl-key=/k\n[mysqld]\nssl-key=/s\nport=1\n", crl)
                .equals("[client]\nssl-key=/k\n[mysqld]\nssl-key=/s\nssl-crl=/x/ca-crl.pem\nport=1\n"));
        check("OpenSSL's configuration lets two certificates share a name (a user's new certificate before the old is revoked)",
                MysqlCrl.config(Path.of("/d")).contains("unique_subject = no") && MysqlCrl.config(Path.of("/d")).contains("default_crl_days = 7300"));

        Path base = Files.createTempDirectory("mysqlcrl");
        Path keep = MysqlSslDir.dir;
        try {
            Path ssl = Files.createDirectory(base.resolve("ssl"));
            Path out = Files.createDirectory(base.resolve("out"));
            MysqlSslDir.dir = ssl;

            System.out.println("\n== 4. Only with the panel's own CA ==");
            check("no CA: nothing", !MysqlCrl.ourCa() && MysqlCrl.prepare() == null);
            ca(ssl, "Imported CA");
            Path key = ssl.resolve("ca-key.pem");
            Files.move(key, base.resolve("ca-key.aside"));
            check("a CA without its key (an imported one): no CRL, nothing made",
                    !MysqlCrl.ourCa() && MysqlCrl.prepare() == null && !Files.exists(ssl.resolve("crl")) && !Files.exists(ssl.resolve("ca-crl.pem")));
            openssl("genrsa", "-out", key.toString(), "2048");
            check("a key that is not the certificate's: not the panel's either", !MysqlCrl.ourCa() && MysqlCrl.prepare() == null);
            boolean threw = false;
            try {
                MysqlCrl.revoke(Files.readString(ssl.resolve("ca-cert.pem")));
            } catch (java.io.IOException e) {
                threw = true;
            }
            check("  and nothing revoked: refused", threw);
            Files.delete(key);
            Files.move(base.resolve("ca-key.aside"), key);
            check("the CA with its own key: the panel's", MysqlCrl.ourCa());

            System.out.println("\n== 5. The CRL made ==");
            Path made = MysqlCrl.prepare();
            check("prepare gives ssl/ca-crl.pem: " + made, ssl.resolve("ca-crl.pem").equals(made) && Files.isRegularFile(made));
            check("signed by the CA, valid more than a year", MysqlCrl.valid(made));
            check("root:mysql rw-r--r-- (mysqld reads it): " + describe(made), describe(made).equals("root:mysql rw-r--r--"));
            Path db = ssl.resolve("crl");
            check("OpenSSL's database root's alone: " + describe(db) + ", index.txt " + describe(db.resolve("index.txt")),
                    describe(db).startsWith("root:") && describe(db).endsWith("rwx------") && describe(db.resolve("index.txt")).endsWith("rw-------"));
            check("nothing revoked, nothing exposed", MysqlCrl.revoked().isEmpty() && MysqlCrl.exposed().isEmpty());
            byte[] first = Files.readAllBytes(made);
            MysqlCrl.prepare();
            check("the second time: the same CRL, not made again", java.util.Arrays.equals(first, Files.readAllBytes(made)));
            check("no file left aside", !Files.exists(db.resolve("ca-crl.pem.new")));

            System.out.println("\n== 6. One revoked, the others kept ==");
            Path a = cert(ssl, out, "user_a", "7300"), b = cert(ssl, out, "user_b", "7300");
            check("before: MySQL would take both", taken(ssl, a) && taken(ssl, b));
            String serialA = MysqlCrl.serialOf(a), serialB = MysqlCrl.serialOf(b);
            MysqlCrl.revoke(Files.readString(a));
            check("after revoking A: A refused", !taken(ssl, a));
            check("  B still taken", taken(ssl, b));
            check("  the database says A, only A: " + MysqlCrl.revoked(), MysqlCrl.revoked().equals(java.util.Set.of(serialA)));
            check("  the CRL still valid, still root:mysql rw-r--r--", MysqlCrl.valid(made) && describe(made).equals("root:mysql rw-r--r--"));
            byte[] afterA = Files.readAllBytes(made);
            MysqlCrl.revoke(Files.readString(a));
            check("A again: not an error, A still refused, B taken", !taken(ssl, a) && taken(ssl, b) && MysqlCrl.revoked().size() == 1);
            check("  the file left aside for the revocation removed", !Files.exists(db.resolve("revoke.pem")));

            Path other = Files.createDirectory(base.resolve("other"));
            ca(other, "Someone else's CA");
            // Its own folder: the same name as B, not B's files.
            Path foreign = cert(other, other, "user_b", "7300");
            threw = false;
            try {
                MysqlCrl.revoke(Files.readString(foreign));
            } catch (java.io.IOException e) {
                threw = true;
            }
            check("a certificate of another CA: refused, nothing revoked (B, its name's twin, still taken)",
                    threw && MysqlCrl.revoked().size() == 1 && taken(ssl, b));
            threw = false;
            try {
                MysqlCrl.revoke("-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n");
            } catch (java.io.IOException e) {
                threw = true;
            }
            check("not a certificate: refused", threw && MysqlCrl.revoked().size() == 1);

            System.out.println("\n== 7. The certificates every user could read ==");
            MysqlCrl.markExposed(Files.readString(b));
            check("B marked: exposed-" + serialB + ".pem", MysqlCrl.exposed().size() == 1
                    && MysqlCrl.exposed().get(0).getFileName().toString().equals("exposed-" + serialB + ".pem"));
            check("  root's alone: " + describe(MysqlCrl.exposed().get(0)), describe(MysqlCrl.exposed().get(0)).endsWith("rw-------"));
            MysqlCrl.markExposed(Files.readString(a));
            check("A, revoked already: not marked", MysqlCrl.exposed().size() == 1);
            MysqlCrl.revoke(Files.readString(b));
            check("B revoked: no longer exposed, and refused", MysqlCrl.exposed().isEmpty() && !taken(ssl, b));
            Path c = cert(ssl, out, "user_c", "7300");
            check("a certificate made after them: taken", taken(ssl, c));

            System.out.println("\n== 8. A CRL made again ==");
            Files.writeString(db.resolve("short.cnf"), MysqlCrl.config(db).replace("default_crl_days = 7300", "default_crl_days = 100"));
            openssl("ca", "-batch", "-config", db.resolve("short.cnf").toString(), "-gencrl", "-keyfile", key.toString(),
                    "-cert", ssl.resolve("ca-cert.pem").toString(), "-out", made.toString());
            check("a CRL of 100 days: not good enough", !MysqlCrl.valid(made));
            MysqlCrl.prepare();
            check("  made again: valid more than a year, A and B still refused, C taken",
                    MysqlCrl.valid(made) && !taken(ssl, a) && !taken(ssl, b) && taken(ssl, c));
            openssl("ca", "-batch", "-config", db.resolve("short.cnf").toString().replace("short", "panel"), "-gencrl",
                    "-keyfile", other.resolve("ca-key.pem").toString(), "-cert", other.resolve("ca-cert.pem").toString(), "-out", made.toString());
            check("a CRL of another CA in its place: not good", !MysqlCrl.valid(made));
            MysqlCrl.prepare();
            check("  made again from the database: A and B still refused", MysqlCrl.valid(made) && !taken(ssl, a) && !taken(ssl, b));
            Files.delete(made);
            MysqlCrl.prepare();
            check("a CRL removed: made again, the revocations kept", MysqlCrl.valid(made) && !taken(ssl, a) && taken(ssl, c));

            System.out.println("\n== 9. A new CA ==");
            MysqlCrl.markExposed(Files.readString(c));
            ca(ssl, "New panel CA");
            MysqlCrl.prepare();
            check("the database afresh: nothing revoked, nothing exposed (the old CA's certificates are no good anyway)",
                    MysqlCrl.revoked().isEmpty() && MysqlCrl.exposed().isEmpty());
            check("  a CRL of the new CA", MysqlCrl.valid(made));
            check("  the old CA's certificates refused by the CA itself", !taken(ssl, c));
            Path n = cert(ssl, out, "user_n", "7300");
            check("  one of the new CA: taken", taken(ssl, n));

            System.out.println("\n== 10. Links ==");
            Path elsewhere = Files.createDirectory(base.resolve("elsewhere"));
            Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rwxr-xr-x"));
            delete(db);
            Files.createSymbolicLink(db, elsewhere);
            threw = false;
            try {
                MysqlCrl.prepare();
            } catch (java.io.IOException e) {
                threw = true;
            }
            check("crl/ a link: refused, the folder behind untouched (" + describe(elsewhere) + ", empty)",
                    threw && describe(elsewhere).endsWith("rwxr-xr-x") && Files.list(elsewhere).findAny().isEmpty());
            Files.delete(db);
            MysqlCrl.prepare();
            Path decoy = Files.writeString(base.resolve("decoy"), "root's");
            Files.setPosixFilePermissions(decoy, PosixFilePermissions.fromString("rw-------"));
            Files.delete(db.resolve("panel.cnf"));
            Files.createSymbolicLink(db.resolve("panel.cnf"), decoy);
            MysqlCrl.prepare();
            check("a link in place of a file of the database: replaced, never written through",
                    Files.readString(decoy).equals("root's") && !Files.isSymbolicLink(db.resolve("panel.cnf")));
        } finally {
            MysqlSslDir.dir = keep;
            delete(base);
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
