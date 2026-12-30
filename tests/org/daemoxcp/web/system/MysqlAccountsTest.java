package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Every MySQL account opens only with its own certificate (MYSQL-ACCOUNT-CERTS.md, 19/12/2026): MysqlAccountRequire's
 * rule, MysqlAccountCert's store (made, kept, made again, revoked, forgotten, its rights, never through a link, nothing
 * without the panel's own CA) and MysqlAccounts writing every account of a real MySQL as the rule says, quiet the second
 * time.
 *
 * Run as root on the FreeBSD machine. The certificates go to a folder of the test's own (never MySQL's real one), the CRL
 * is never put in the running MySQL. With PANEL_SECRETS (the panel's secrets file) the third part uses the real MySQL, as
 * root over its checked socket, with accounts of its own named acct_t_*, dropped at the end.
 */
public class MysqlAccountsTest {

    static int failed = 0;

    /** The test accounts' password: random at every run, never written in the sources. */
    static final String PASSWORD = "Aa1-" + java.util.HexFormat.of().formatHex(randomBytes());

    static byte[] randomBytes() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        return b;
    }

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String openssl(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("/usr/bin/openssl");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        p.waitFor();
        return out;
    }

    static String describe(Path p) throws Exception {
        PosixFileAttributes a = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }

    static void delete(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
        }
    }

    static void ca(Path ssl, String subject) throws Exception {
        openssl("genrsa", "-out", ssl.resolve("ca-key.pem").toString(), "2048");
        openssl("req", "-new", "-x509", "-key", ssl.resolve("ca-key.pem").toString(), "-days", "7300", "-subj", subject,
                "-out", ssl.resolve("ca-cert.pem").toString());
    }

    static X509Certificate cert(String user) {
        return MysqlAccountCert.certificate(MysqlAccountCert.client(user));
    }

    static long daysLeft(X509Certificate c) {
        return Duration.between(Instant.now(), c.getNotAfter().toInstant()).toDays();
    }

    /** The bound accounts (MysqlBoundAccounts) in memory, and the certificates kept for them. */
    static final Map<String, String> BOUND = new LinkedHashMap<>();
    static final List<String[]> KEPT = new ArrayList<>();
    static volatile boolean keepRefused = false;

    public static void main(String[] args) throws Exception {
        rule();
        Path base = Files.createTempDirectory("mysqlaccounts");
        Path keep = MysqlSslDir.dir;
        MysqlAccountCert.CrlApply keepApply = MysqlAccountCert.crlApply;
        java.util.function.Supplier<Map<String, String>> keepStore = MysqlBoundAccounts.store;
        MysqlBoundAccounts.Writer keepWriter = MysqlBoundAccounts.writer;
        MysqlBoundAccounts.store = () -> new LinkedHashMap<>(BOUND);
        MysqlBoundAccounts.writer = new MysqlBoundAccounts.Writer() {
            public boolean bind(String user, String previous) { return BOUND.putIfAbsent(user, previous) == null; }
            public boolean unbind(String user) { BOUND.remove(user); return true; }
            public boolean keep(String user, MysqlAccountCert.Outside made) {
                if (keepRefused) return false;
                KEPT.add(new String[]{user, made.certPem()});
                return true;
            }
        };
        List<String> applied = new ArrayList<>();
        try {
            Path ssl = Files.createDirectory(base.resolve("ssl"));
            Files.setPosixFilePermissions(ssl, PosixFilePermissions.fromString("rwxr-x---"));
            MysqlSslDir.dir = ssl;
            MysqlAccountCert.crlApply = () -> { applied.add("crl"); return null; };
            store(base, ssl, applied);
            writers();
            String secrets = System.getenv("PANEL_SECRETS");
            if (secrets == null || secrets.isEmpty()) System.out.println("\n== 3. A real MySQL: skipped (PANEL_SECRETS not given) ==");
            else realMysql(secrets);
            bound(base);
        } finally {
            MysqlSslDir.dir = keep;
            MysqlAccountCert.crlApply = keepApply;
            MysqlBoundAccounts.store = keepStore;
            MysqlBoundAccounts.writer = keepWriter;
            delete(base);
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void rule() {
        System.out.println("== 1. The rule (MysqlAccountRequire) ==");
        String s = "/CN=u1/OU=account/O=Panel/C=IT", i = "/CN=MySQL_CA/O=Panel/C=IT";
        String own = "REQUIRE SUBJECT '" + s + "' AND ISSUER '" + i + "'";
        check("a site's account: its own certificate, from this machine", MysqlAccountRequire.clause(true, "site1.example", false, s, i).equals(own));
        check("  and from outside, the switch off too", MysqlAccountRequire.clause(false, "site1.example", false, s, i).equals(own));
        check("an account of this machine with no site: its own certificate, the switch off too", MysqlAccountRequire.clause(true, null, false, s, i).equals(own));
        check("an open account with no site, switch on: its own certificate", MysqlAccountRequire.clause(false, null, true, s, i).equals(own));
        check("an open account with no site, switch off: TLS without a certificate (the owner's choice)",
                MysqlAccountRequire.clause(false, null, false, s, i).equals("REQUIRE SSL") && !MysqlAccountRequire.wantsOwnCert(false, null, false));
        check("no CA of the panel's: X509 for an open account while the switch is on, as before",
                MysqlAccountRequire.clause(false, null, true, null, null).equals("REQUIRE X509"));
        check("  SSL for a site's or this machine's account (no certificate can be made)",
                MysqlAccountRequire.clause(true, null, true, null, null).equals("REQUIRE SSL")
                        && MysqlAccountRequire.clause(false, "site1.example", true, null, null).equals("REQUIRE SSL"));
        check("an account made by hand: open ones by the switch, this machine's left alone",
                "REQUIRE X509".equals(MysqlAccountRequire.clauseForOther(false, true)) && "REQUIRE NONE".equals(MysqlAccountRequire.clauseForOther(false, false))
                        && MysqlAccountRequire.clauseForOther(true, true) == null);
        boolean quote = false, slash = false, none = false;
        try { MysqlAccountRequire.bound("/CN=x' OR '1", i); } catch (IllegalArgumentException e) { quote = true; }
        try { MysqlAccountRequire.bound("/CN=x\\", i); } catch (IllegalArgumentException e) { slash = true; }
        try { MysqlAccountRequire.bound(s, null); } catch (IllegalArgumentException e) { none = true; }
        check("a quote, a backslash, no issuer: refused, never put into the statement", quote && slash && none);
        check("what mysql.user holds, in the clause's words: equal means nothing to write",
                MysqlAccountRequire.current("SPECIFIED", s, i, "").equals(own) && MysqlAccountRequire.current("", "", "", "").equals("REQUIRE NONE")
                        && MysqlAccountRequire.current("ANY", "", "", "").equals("REQUIRE SSL") && MysqlAccountRequire.current("X509", "", "", "").equals("REQUIRE X509"));
        check("  a subject alone, or a cipher, never equal to a clause the panel writes",
                !MysqlAccountRequire.current("SPECIFIED", s, "", "").equals(own) && !MysqlAccountRequire.current("SPECIFIED", s, i, "AES").equals(own));
        check("the subject apart from the panel's and Debezium's, even for an account named debezium",
                MysqlAccountCert.subject("debezium").equals("/CN=debezium/OU=account/O=Panel/C=IT")
                        && !MysqlAccountCert.subject("debezium").equals("/CN=debezium/O=Panel/C=IT"));
        boolean dots = false;
        try { MysqlAccountCert.of("../x"); } catch (IllegalArgumentException e) { dots = true; }
        check("a name the panel never gives: no folder for it", dots);
    }

    static void store(Path base, Path ssl, List<String> applied) throws Exception {
        System.out.println("\n== 2. The store (MysqlAccountCert) ==");
        Path accounts = ssl.resolve(MysqlAccountCert.FOLDER);
        boolean noCa = false;
        try { MysqlAccountCert.ensure("acct_a", null); } catch (IllegalStateException e) { noCa = true; }
        check("no CA: nothing signed", noCa && !Files.exists(accounts));
        ca(ssl, "/CN=MySQL_CA/O=Panel/C=IT");
        Files.move(ssl.resolve("ca-key.pem"), base.resolve("ca-key.aside"));
        boolean imported = false;
        try { MysqlAccountCert.ensure("acct_a", null); } catch (IllegalStateException e) { imported = true; }
        check("an imported CA (no key): nothing signed", imported && !Files.exists(accounts));
        Files.move(base.resolve("ca-key.aside"), ssl.resolve("ca-key.pem"));
        check("the CA's subject as MySQL compares it: " + MysqlAccountCert.caSubject(), "/CN=MySQL_CA/O=Panel/C=IT".equals(MysqlAccountCert.caSubject()));

        String r = MysqlAccountCert.ensure("acct_a", null);
        X509Certificate c = cert("acct_a");
        check("made for outside (" + r + ")", r != null && r.contains("(none, outside)") && c != null && MysqlAccountCert.why("acct_a", null) == null);
        check("  its subject, as MySQL compares it", MysqlAccountCert.subject("acct_a").equals(MysqlAccountCert.subjectOf(MysqlAccountCert.client("acct_a"))));
        check("  an ECDSA P-256 key", openssl("pkey", "-in", MysqlAccountCert.client("acct_a").toString(), "-noout", "-text").contains("P-256")
                || openssl("pkey", "-in", MysqlAccountCert.client("acct_a").toString(), "-noout", "-text").contains("prime256v1"));
        String text = openssl("x509", "-in", MysqlAccountCert.client("acct_a").toString(), "-noout", "-text");
        check("  for a client only (extended key usage clientAuth), not a CA", text.contains("TLS Web Client Authentication") && text.contains("CA:FALSE"));
        check("  one year, whatever it is for (it never leaves the machine): " + daysLeft(c) + " days", daysLeft(c) >= 363 && daysLeft(c) <= 365);
        check("  the CA's copy beside it", Files.mismatch(ssl.resolve("ca-cert.pem"), MysqlAccountCert.ca("acct_a")) == -1);
        check("  the store the work part's alone: " + describe(accounts) + ", " + describe(accounts.resolve("acct_a")) + ", "
                        + describe(MysqlAccountCert.client("acct_a")),
                describe(accounts).equals("root:" + MysqlSslDir.workGroup + " rwxr-x---")
                        && describe(accounts.resolve("acct_a")).equals("root:" + MysqlSslDir.workGroup + " rwxr-x---")
                        && describe(MysqlAccountCert.client("acct_a")).equals("root:" + MysqlSslDir.workGroup + " rw-r-----"));
        check("  nothing left in OpenSSL's database folder", Stream.of("account-key.new", "account-req.new", "account-cert.new", "account-ext.new",
                "account-client.new", "account-for.new", "account-ca.new").noneMatch(f -> Files.exists(ssl.resolve("crl").resolve(f))));
        byte[] made = Files.readAllBytes(MysqlAccountCert.client("acct_a"));

        // A certificate for a client outside (the SSL page): the account's subject, its key given once and kept nowhere.
        MysqlAccountCert.Outside out = MysqlAccountCert.outside("acct_a");
        check("for outside: the account's subject, signed by the CA, two years, its key its own", out.certificate()
                .getSubjectX500Principal().equals(c.getSubjectX500Principal()) && MysqlAccountCert.signedByCa(out.certificate())
                && java.time.Duration.between(out.certificate().getNotBefore().toInstant(), out.certificate().getNotAfter().toInstant()).toDays()
                        == MysqlAccountCert.OUTSIDE_DAYS
                && org.daemoxcp.web.security.PemTls.keyFits(out.certificate(), out.keyPem()) && out.caPem().equals(Files.readString(ssl.resolve("ca-cert.pem"))));
        check("  a serial of its own, the panel's copy untouched", !MysqlCerts.serial(out.certificate()).equals(MysqlCerts.serial(c))
                && java.util.Arrays.equals(made, Files.readAllBytes(MysqlAccountCert.client("acct_a"))));
        check("  its key in no file: nothing left in OpenSSL's database folder, nothing new in the account's",
                Stream.of("outside-key.new", "outside-req.new", "outside-cert.new", "outside-ext.new").noneMatch(f -> Files.exists(ssl.resolve("crl").resolve(f)))
                && Files.list(accounts.resolve("acct_a")).count() == 3);
        boolean notOurs = false;
        try { MysqlAccountCert.outside("acct_never_made"); } catch (IllegalArgumentException e) { notOurs = true; }
        check("  for an account the panel did not make: refused, nothing made", notOurs && !Files.exists(accounts.resolve("acct_never_made")));
        Files.move(ssl.resolve("ca-key.pem"), base.resolve("ca-key.aside"));
        boolean noKey = false;
        try { MysqlAccountCert.outside("acct_a"); } catch (IllegalStateException e) { noKey = true; }
        Files.move(base.resolve("ca-key.aside"), ssl.resolve("ca-key.pem"));
        check("  without the CA's key: refused", noKey);

        // The certificates for outside of an account the panel no longer has: revoked (an account made again with its
        // name would take them); kept while the panel has it.
        java.util.function.Supplier<List<String[]>> keepSaved = MysqlAccountCert.saved;
        MysqlAccountCert.Outside second = MysqlAccountCert.outside("acct_a");
        String outSerial = MysqlCerts.serial(out.certificate()), secondSerial = MysqlCerts.serial(second.certificate());
        // With the account's subject, but ended, or of another CA: MySQL refuses them already, never revoked.
        Path otherCa = base.resolve("other-ca");
        Files.createDirectories(otherCa);
        openssl("req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", otherCa.resolve("key.pem").toString(),
                "-out", otherCa.resolve("cert.pem").toString(), "-days", "30", "-subj", "/CN=Other CA");
        openssl("req", "-new", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", otherCa.resolve("leaf-key.pem").toString(),
                "-out", otherCa.resolve("leaf.req").toString(), "-subj", MysqlAccountCert.subject("acct_a"));
        openssl("x509", "-req", "-in", otherCa.resolve("leaf.req").toString(), "-CA", ssl.resolve("ca-cert.pem").toString(), "-CAkey", ssl.resolve("ca-key.pem").toString(),
                "-set_serial", MysqlCerts.newSerial(), "-not_before", "20200101000000Z", "-not_after", "20210101000000Z", "-out", otherCa.resolve("ended.pem").toString());
        openssl("x509", "-req", "-in", otherCa.resolve("leaf.req").toString(), "-CA", otherCa.resolve("cert.pem").toString(), "-CAkey", otherCa.resolve("key.pem").toString(),
                "-set_serial", MysqlCerts.newSerial(), "-days", "30", "-out", otherCa.resolve("foreign.pem").toString());
        String ended = Files.readString(otherCa.resolve("ended.pem")), foreign = Files.readString(otherCa.resolve("foreign.pem"));
        String endedSerial = MysqlCerts.serial(MysqlCerts.read(otherCa.resolve("ended.pem"))), foreignSerial = MysqlCerts.serial(MysqlCerts.read(otherCa.resolve("foreign.pem")));
        List<String[]> savedRows = new ArrayList<>(List.of(new String[]{"acct_a", out.certPem()}, new String[]{"acct_a", second.certPem()},
                new String[]{"acct_a", out.certPem()}, new String[]{"acct_b", out.certPem()}, new String[]{"acct_a", "not a certificate"},
                new String[]{"acct_a", Files.readString(ssl.resolve("ca-cert.pem"))}, new String[]{"acct_a", ended}, new String[]{"acct_a", foreign}));
        MysqlAccountCert.saved = () -> savedRows;
        check("  the panel still has the account: its certificates for outside kept", MysqlAccountCert.revokeOutside(u -> false) == null
                && !MysqlCrl.revoked().contains(outSerial) && !MysqlCrl.revoked().contains(secondSerial));
        check("  another name's row holding the account's certificate: not its subject, never revoked for that name",
                MysqlAccountCert.revokeOutside("acct_b"::equals) == null && !MysqlCrl.revoked().contains(outSerial));
        // Another key in place of the CA's (a CRL signed with it would be refused by MySQL): nothing revoked, said.
        Files.move(ssl.resolve("ca-key.pem"), base.resolve("ca-key.aside"));
        Files.copy(otherCa.resolve("key.pem"), ssl.resolve("ca-key.pem"));
        String keyless = MysqlAccountCert.revokeOutside("acct_a"::equals);
        Files.move(base.resolve("ca-key.aside"), ssl.resolve("ca-key.pem"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        check("  the account gone, the CA's key not the panel's: said, nothing revoked (" + keyless + ")", keyless != null
                && keyless.startsWith("NOT revoked") && keyless.contains(outSerial) && !MysqlCrl.revoked().contains(outSerial));
        r = MysqlAccountCert.revokeOutside("acct_a"::equals);
        check("  the account gone: each of its certificates for outside revoked, once, said (" + r + ")", r != null && !r.startsWith("NOT")
                && r.contains("acct_a serial " + outSerial) && r.contains("acct_a serial " + secondSerial) && r.split(outSerial, -1).length == 2
                && MysqlCrl.revoked().contains(outSerial) && MysqlCrl.revoked().contains(secondSerial));
        check("  the ended one and the other CA's not revoked", !MysqlCrl.revoked().contains(endedSerial) && !MysqlCrl.revoked().contains(foreignSerial)
                && !r.contains(endedSerial) && !r.contains(foreignSerial));
        check("  then nothing to do", MysqlAccountCert.revokeOutside("acct_a"::equals) == null);
        MysqlAccountCert.saved = () -> null;
        r = MysqlAccountCert.revokeOutside("acct_a"::equals);
        check("  the saved list not read: said (" + r + ")", r != null && r.startsWith("NOT read"));
        MysqlAccountCert.saved = keepSaved;

        check("the second time: nothing to do", MysqlAccountCert.ensure("acct_a", null) == null
                && java.util.Arrays.equals(made, Files.readAllBytes(MysqlAccountCert.client("acct_a"))));

        String before = MysqlCerts.serial(c);
        applied.clear();
        r = MysqlAccountCert.ensure("acct_a", "site1.example");
        X509Certificate s1 = cert("acct_a");
        check("given to a site: a new one (" + r + ")", r != null && r.contains("made for outside") && !MysqlCerts.serial(s1).equals(before));
        check("  one year for a site: " + daysLeft(s1) + " days", daysLeft(s1) >= 363 && daysLeft(s1) <= 365);
        check("  the one before revoked, and the CRL put in use", MysqlCrl.revoked().contains(before) && applied.contains("crl"));
        String s1Serial = MysqlCerts.serial(s1);
        r = MysqlAccountCert.ensure("acct_a", "site2.example");
        check("moved to another site: a new one, the first site's revoked (" + r + ")", r != null && r.contains("made for site site1.example")
                && MysqlCrl.revoked().contains(s1Serial));
        check("  then nothing to do", MysqlAccountCert.ensure("acct_a", "site2.example") == null);

        MysqlCrl.revoke(MysqlAccountCert.certificateBlock(Files.readString(MysqlAccountCert.client("acct_a"))));
        r = MysqlAccountCert.ensure("acct_a", "site2.example");
        check("revoked by hand: a new one (" + r + ")", r != null && r.contains("(revoked,"));
        Path file = MysqlAccountCert.client("acct_a");
        String good = Files.readString(file);
        openssl("genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", base.resolve("other.key").toString());
        Files.writeString(file, MysqlAccountCert.certificateBlock(good) + Files.readString(base.resolve("other.key")));
        r = MysqlAccountCert.ensure("acct_a", "site2.example");
        check("its key replaced by another: a new one (" + r + ")", r != null && r.contains("its key is not its own"));
        Files.writeString(MysqlAccountCert.ca("acct_a"), "not the CA");
        String certBefore = Files.readString(file);
        r = MysqlAccountCert.ensure("acct_a", "site2.example");
        check("the CA's copy changed: put back, the certificate kept (" + r + ")", r != null && r.contains("CA's copy")
                && Files.readString(file).equals(certBefore) && Files.mismatch(ssl.resolve("ca-cert.pem"), MysqlAccountCert.ca("acct_a")) == -1);
        Path other = Files.createDirectory(base.resolve("other"));
        openssl("req", "-new", "-key", base.resolve("other.key").toString(), "-out", other.resolve("r.pem").toString(), "-subj", "/CN=acct_b/OU=account/O=Panel/C=IT");
        openssl("x509", "-req", "-in", other.resolve("r.pem").toString(), "-days", "300", "-CA", ssl.resolve("ca-cert.pem").toString(),
                "-CAkey", ssl.resolve("ca-key.pem").toString(), "-set_serial", MysqlCerts.newSerial(), "-out", other.resolve("c.pem").toString());
        Files.writeString(file, Files.readString(other.resolve("c.pem")) + Files.readString(base.resolve("other.key")));
        r = MysqlAccountCert.ensure("acct_a", "site2.example");
        check("another account's certificate in its file: a new one (" + r + ")", r != null && r.contains("not its subject")
                && MysqlAccountCert.why("acct_a", "site2.example") == null);
        openssl("req", "-new", "-key", base.resolve("other.key").toString(), "-out", other.resolve("r50.pem").toString(), "-subj", "/CN=acct_a/OU=account/O=Panel/C=IT");
        openssl("x509", "-req", "-in", other.resolve("r50.pem").toString(), "-days", "50", "-CA", ssl.resolve("ca-cert.pem").toString(),
                "-CAkey", ssl.resolve("ca-key.pem").toString(), "-set_serial", MysqlCerts.newSerial(), "-out", other.resolve("c50.pem").toString());
        Files.writeString(file, Files.readString(other.resolve("c50.pem")) + Files.readString(base.resolve("other.key")));
        check("50 days left: made again, for a site and for outside alike", "less than 60 days left".equals(MysqlAccountCert.why("acct_a", "site2.example"))
                && "less than 60 days left".equals(MysqlAccountCert.why("acct_a", null)));
        r = MysqlAccountCert.ensure("acct_a", "site2.example");
        check("  a new one (" + r + "), one year again", r != null && r.contains("less than 60 days left") && daysLeft(cert("acct_a")) >= 363
                && MysqlAccountCert.why("acct_a", "site2.example") == null);
        Files.writeString(file, "-----BEGIN CERTIFICATE-----\nbm90IGEgY2VydGlmaWNhdGU=\n-----END CERTIFICATE-----\n" + Files.readString(base.resolve("other.key")));
        check("a certificate that does not read: a new one", String.valueOf(MysqlAccountCert.ensure("acct_a", "site2.example")).contains("(none,"));

        Path oldCa = base.resolve("old-ca");
        Files.createDirectory(oldCa);
        Files.copy(ssl.resolve("ca-cert.pem"), oldCa.resolve("ca-cert.pem"));
        ca(ssl, "/CN=MySQL_CA/O=Panel/C=IT");
        r = MysqlAccountCert.ensure("acct_a", "site2.example");
        check("the CA made again: a new one (" + r + ")", r != null && r.contains("not signed by the CA"));
        MysqlCrl.prepare();

        Path aside = base.resolve("aside");
        Files.createDirectory(aside);
        Files.createSymbolicLink(accounts.resolve("acct_l"), aside);
        r = MysqlAccountCert.ensure("acct_l", null);
        check("a link in place of an account's folder: removed by the store's rights, never followed, a folder of its own made",
                r != null && isEmpty(aside) && Files.isDirectory(accounts.resolve("acct_l"), LinkOption.NOFOLLOW_LINKS));
        Files.delete(MysqlAccountCert.client("acct_l"));
        Files.createSymbolicLink(MysqlAccountCert.client("acct_l"), ssl.resolve("ca-key.pem"));
        String caKey = Files.readString(ssl.resolve("ca-key.pem"));
        r = MysqlAccountCert.ensure("acct_l", null);
        check("a link in place of its file (to the CA's key): removed, the key untouched, a certificate of its own made",
                r != null && Files.readString(ssl.resolve("ca-key.pem")).equals(caKey) && !Files.isSymbolicLink(MysqlAccountCert.client("acct_l"))
                        && describe(ssl.resolve("ca-key.pem")).endsWith("rw-------"));
        MysqlAccountCert.forget("acct_l");

        MysqlAccountCert.ensure("acct_z", null);
        check("the accounts with a folder: " + MysqlAccountCert.stored(), MysqlAccountCert.stored().equals(List.of("acct_a", "acct_z")));
        String zSerial = MysqlCerts.serial(cert("acct_z"));
        r = MysqlAccountCert.forget("acct_z");
        check("forgotten: revoked and removed (" + r + ")", r != null && MysqlCrl.revoked().contains(zSerial) && !Files.exists(accounts.resolve("acct_z")));
        check("  forgotten again: nothing", MysqlAccountCert.forget("acct_z") == null);
    }

    static void writers() throws Exception {
        System.out.println("\n== 4. Every writer through MysqlAccounts (the sources) ==");
        String j = "src/main/java/org/daemoxcp/web/";
        String create = Files.readString(Path.of(j + "handlers/mysql/CreateMysqlUserDatabase.java"));
        int asked = create.indexOf("require = org.daemoxcp.web.system.MysqlAccounts.require(safeUsername, remote, site.isEmpty() ? null : site);");
        int made = create.indexOf("String createUserQuery = \"CREATE USER `\" + safeUsername + \"`@'\" + host + \"' \" + require");
        check("the creation asks MysqlAccounts before CREATE USER, and writes its clause", asked > 0 && made > asked);
        check("  a cdc_ name refused, whatever the case, before anything is made",
                create.contains("safeUsername.toLowerCase(java.util.Locale.ROOT).startsWith(\"cdc_\")") && create.indexOf("startsWith(\"cdc_\")") < asked);
        check("  no certificate made: no account made (500); a site the panel does not have: none made (400)", create.contains("\"server.db.certNotMade\"")
                && create.indexOf("catch (org.daemoxcp.web.system.MysqlAccounts.UnknownSite e)") > asked);
        check("  the row keeps the site the certificate was made for",
                create.contains("Main.dbManager.insertMysqlUser(safeUsername, password, safeDatabaseName, description, site);"));
        String siteHandler = Files.readString(Path.of(j + "handlers/mysql/MysqlUserSite.java"));
        check("the site changed: root first (its certificate for the new use), the list only after",
                siteHandler.indexOf("done = MysqlAccounts.setSite(") > 0 && siteHandler.indexOf("Main.dbManager.setMysqlUserSite(username, site)")
                        > siteHandler.indexOf("done = MysqlAccounts.setSite("));
        String siteOps = Files.readString(Path.of(j + "system/SiteOps.java"));
        check("a site deleted: the accounts it used lose it, their certificates made again", siteOps.indexOf("MysqlAccounts.siteGone(vhost);")
                > siteOps.indexOf("if (r.body().optBoolean(\"success\", false)) {"));
        String workPart = Files.readString(Path.of(j + "system/WorkPart.java"));
        check("an old panel's table moved with the column site added first",
                workPart.contains(": t == WorkTables.MYSQL_USERS ? org.daemoxcp.web.db.DatabaseManager::addMysqlUsersSite : null"));
        String accounts = Files.readString(Path.of(j + "system/MysqlAccounts.java"));
        check("the sites the panel has read at every rule applied: a site changed, one account, all of them, one forgotten",
                accounts.split("withKnownSites\\(panel\\.get\\(\\), sites\\.get\\(\\)\\)", -1).length == 5);
        check("an account forgotten (its database deleted) and one no longer in the panel's list: their certificates for outside revoked",
                accounts.contains("        if (done != null) LOGGER.info(\"[MysqlAccounts] DONE: \" + done);\n        outsideGone(user::equals);")
                        && accounts.indexOf("outsideGone(u -> !ours.containsKey(u) && bound != null && !bound.containsKey(u));")
                        > accounts.indexOf("for (String u : MysqlAccountCert.stored()) {"));
        String remote = Files.readString(Path.of(j + "handlers/mysql/MysqlUserRemote.java"));
        check("the host move asks MysqlAccounts for the clause at the new host",
                remote.contains("o -> org.daemoxcp.web.system.MysqlAccounts.require(username, o, null)"));
        String tls = Files.readString(Path.of(j + "handlers/mysql/MysqlTlsActions.java"));
        check("the switch and a new server certificate apply the rule to every account, the old X509 writer gone",
                tls.contains("org.daemoxcp.web.system.MysqlAccounts.applyAll(rootPass,") && !tls.contains("applyMysqlRequireSettings"));
        String del = Files.readString(Path.of(j + "system/DeleteDatabase.java"));
        check("a deleted account's certificate revoked, after DROP USER", del.indexOf("MysqlAccounts.forget(user);") > del.indexOf("DROP USER IF EXISTS"));
        String imp = Files.readString(Path.of(j + "handlers/sql/SqlImportStart.java"));
        check("the import makes sure of the account's certificate, never the panel's", imp.contains("org.daemoxcp.web.system.MysqlAccounts.ready(username)")
                && !imp.contains("MysqlTlsFiles.MYSQL_CLIENT"));
        String grants = Files.readString(Path.of(j + "system/SiteUserGrants.java"));
        check("every start: the rule applied once the connectors' users are known", grants.contains("used = run(20);")
                && grants.indexOf("MysqlAccounts.atBoot(used);") > grants.indexOf("used = run(20);"));
        String ops = Files.readString(Path.of(j + "system/WorkOps.java"));
        check("the work part asks root to forget only an account no longer in MySQL",
                ops.indexOf("if (SiteMysqlHost.existsAnywhere(c, user)) throw new Refused(") > ops.indexOf("\"mysql_account_forget\"")
                        && ops.indexOf("MysqlAccounts.forgetHere(user);") > ops.indexOf("existsAnywhere(c, user)"));
        String clients = Files.readString(Path.of(j + "system/MysqlClient.java"));
        check("the SQL import's client never sends the panel's own certificate", !clients.contains("MysqlTlsFiles"));
        String all = "";
        try (Stream<Path> st = Files.walk(Path.of(j))) {
            for (Path f : st.filter(f -> f.toString().endsWith(".java")).toList()) {
                String t = Files.readString(f);
                if (!f.getFileName().toString().equals("MysqlAccountRequire.java") && t.matches("(?s).*\"REQUIRE X509\".*")) all += " " + f.getFileName();
            }
        }
        check("no REQUIRE X509 written anywhere but by the rule:" + (all.isEmpty() ? " none" : all), all.isEmpty());
    }

    /** The accounts made by hand bound to their own certificate, without MySQL (MysqlBoundAccounts' pure parts). */
    static void bound(Path base) throws Exception {
        System.out.println("\n== 5. Accounts made by hand bound to their own certificate, without MySQL ==");
        MysqlAccounts.Account fine = new MysqlAccounts.Account("acct_t_x", "%", "X509", "", "", "");
        check("a name the panel cannot write: not bound (name)", "name".equals(MysqlBoundAccounts.whyNot("acct t", List.of(fine))));
        check("a host the panel cannot write: not bound (host)", "host".equals(MysqlBoundAccounts.whyNot("acct_t_x",
                List.of(fine, new MysqlAccounts.Account("acct_t_x", "a'b", "", "", "", "")))));
        java.util.Set<String> keepUse = MysqlAccounts.connectorsUse;
        MysqlAccounts.connectorsUse = java.util.Set.of("acct_t_x");
        check("one a connector logs in with: not bound (connector)", "connector".equals(MysqlBoundAccounts.whyNot("acct_t_x", List.of(fine))));
        MysqlAccounts.connectorsUse = keepUse;
        // The CA: the panel's (its key beside it, the key of its certificate), or nothing can be signed for it. A CA of this
        // test's own, in a folder of its own.
        Path here = MysqlSslDir.dir;
        Path other = Files.createTempDirectory(base, "ca-own");
        try {
            MysqlSslDir.dir = other;
            Process p = new ProcessBuilder("/usr/bin/openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                    "-subj", "/CN=Bound_Test_CA/O=Panel/C=IT", "-keyout", other.resolve("ca-key.pem").toString(),
                    "-out", other.resolve("ca-cert.pem").toString()).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            check("the panel's CA, a requirement the way back can write: bindable", p.waitFor() == 0
                    && MysqlBoundAccounts.whyNot("acct_t_x", List.of(fine)) == org.json.JSONObject.NULL);
            Files.delete(other.resolve("ca-key.pem"));
            boolean noKey = "ca".equals(MysqlBoundAccounts.whyNot("acct_t_x", List.of(fine)));
            p = new ProcessBuilder("/usr/bin/openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256",
                    "-out", other.resolve("ca-key.pem").toString()).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            boolean made = p.waitFor() == 0;
            boolean notItsKey = "ca".equals(MysqlBoundAccounts.whyNot("acct_t_x", List.of(fine)));
            Files.delete(other.resolve("ca-cert.pem"));
            boolean noCa = "ca".equals(MysqlBoundAccounts.whyNot("acct_t_x", List.of(fine)));
            check("  a CA not the panel's: not bound (ca): its key missing, a key not its own, no CA at all", noKey && made && notItsKey && noCa);
        } finally {
            MysqlSslDir.dir = here;
            try (Stream<Path> s = Files.list(other)) {
                for (Path f : s.toList()) Files.delete(f);
            }
            Files.delete(other);
        }
        BOUND.clear();
        BOUND.put("acct_t_p", "{}");
        BOUND.put("acct_t_q", "{}");
        String tidied = MysqlBoundAccounts.tidy(java.util.Set.of("acct_t_p", "acct_t_q"), Map.of("acct_t_p", "x"), new LinkedHashMap<>(BOUND));
        check("a bound one the panel's list now has: its row gone, the other kept (" + tidied + ")", BOUND.keySet().equals(java.util.Set.of("acct_t_q"))
                && tidied != null && tidied.contains("acct_t_p now the panel's"));
        check("  nothing to tidy: nothing said; the bound list not read: nothing done",
                MysqlBoundAccounts.tidy(java.util.Set.of("acct_t_q"), Map.of(), new LinkedHashMap<>(BOUND)) == null
                        && MysqlBoundAccounts.tidy(java.util.Set.of(), Map.of(), null) == null && BOUND.containsKey("acct_t_q"));
        java.util.function.Supplier<List<String[]>> keepSaved = MysqlAccountCert.saved;
        MysqlAccountCert.saved = () -> null;
        String notRead = MysqlBoundAccounts.tidy(java.util.Set.of(), Map.of(), new LinkedHashMap<>(BOUND));
        check("  gone from MySQL but its certificates not readable to revoke: its row kept for the next start", notRead == null && BOUND.containsKey("acct_t_q"));
        MysqlAccountCert.saved = () -> List.of();
        String goneSaid = MysqlBoundAccounts.tidy(java.util.Set.of(), Map.of(), new LinkedHashMap<>(BOUND));
        check("  gone from MySQL, nothing of its own to revoke: its row gone (" + goneSaid + ")", !BOUND.containsKey("acct_t_q")
                && goneSaid != null && goneSaid.contains("acct_t_q gone from MySQL"));
        MysqlAccountCert.saved = keepSaved;
        BOUND.clear();
        String src = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/MysqlBoundAccounts.java"));
        check("bind and unbind hold MysqlAccounts' lock, as the start's run does", src.split("synchronized \\(MysqlAccounts\\.class\\)", -1).length == 3);
    }

    static boolean isEmpty(Path p) throws Exception {
        try (Stream<Path> s = Files.list(p)) {
            return s.findAny().isEmpty();
        }
    }

    /** One account's requirement as mysql.user keeps it, in the clause's words. */
    static String now(Connection c, String user, String host) throws Exception {
        try (PreparedStatement p = c.prepareStatement("SELECT ssl_type, CONVERT(x509_subject USING utf8mb4), CONVERT(x509_issuer USING utf8mb4),"
                + " CONVERT(ssl_cipher USING utf8mb4) FROM mysql.user WHERE User = ? AND Host = ?")) {
            p.setString(1, user);
            p.setString(2, host);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? MysqlAccountRequire.current(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)) : "none";
            }
        }
    }

    /** The mysql client the SQL import runs (MysqlClient's arguments), SELECT CURRENT_USER(): its output and exit. */
    static String[] login(Path base, String user, List<String> swapCert) throws Exception {
        Path opt = base.resolve("client-" + user + ".cnf");
        Files.writeString(opt, "[client]\npassword=\"" + PASSWORD + "\"\n");
        Files.setPosixFilePermissions(opt, PosixFilePermissions.fromString("rw-------"));
        List<String> cmd = new ArrayList<>(MysqlClient.connection("--defaults-extra-file=" + opt, user));
        if (swapCert != null) cmd.replaceAll(a -> a.startsWith("--ssl-cert=") ? swapCert.get(0) : a.startsWith("--ssl-key=") ? swapCert.get(1) : a);
        cmd.addAll(List.of("-N", "-B", "-e", "SELECT CURRENT_USER()"));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes()).trim();
        int exit = p.waitFor();
        Files.delete(opt);
        return new String[]{out, String.valueOf(exit)};
    }

    /** Accounts made by hand bound to their own certificate (MysqlBoundAccounts, MYSQL-ACCOUNT-CERTS.md 3.1), on the real MySQL. */
    static void realBound(Connection c, Statement st, Path base, String issuer) throws Exception {
        System.out.println("\n== 3b. Accounts made by hand bound to their own certificate (MysqlBoundAccounts) ==");
        java.util.function.Supplier<List<String[]>> keepSaved = MysqlAccountCert.saved;
        MysqlAccountCert.saved = () -> new ArrayList<>(KEPT);
        BOUND.clear();
        KEPT.clear();
        try {
            st.execute("ALTER USER `acct_t_bound`@'localhost' REQUIRE NONE");
            st.execute("ALTER USER `acct_t_bound`@'%' REQUIRE X509");
            st.execute("ALTER USER `acct_t_other`@'%' REQUIRE CIPHER 'ECDHE-ECDSA-AES128-GCM-SHA256'");
            String own = MysqlAccountRequire.bound(MysqlAccountCert.subject("acct_t_bound"), issuer);
            org.json.JSONArray list = MysqlBoundAccounts.list(c);
            org.json.JSONObject b = find(list, "acct_t_bound");
            check("listed: one made by hand, its two hosts each in its own word, not the same on both, bindable", b != null
                    && "mixed".equals(b.optString("state")) && !b.optBoolean("bound") && b.isNull("why") && b.getJSONArray("hosts").length() == 2
                    && "none".equals(hostState(b, "localhost")) && "any".equals(hostState(b, "%")));
            check("  one with a cipher of someone's choice: listed, not bindable (outside)", find(list, "acct_t_other") != null
                    && "outside".equals(find(list, "acct_t_other").optString("why")));
            check("  the panel's own accounts and MySQL's own never listed", find(list, "acct_t_site") == null && find(list, "root") == null);
            // Its certificate's record not kept: nothing bound, the certificate made revoked.
            int before = MysqlCrl.revoked().size();
            keepRefused = true;
            boolean notKept = false;
            try { MysqlBoundAccounts.bind(c, "acct_t_bound"); } catch (java.io.IOException e) { notKept = true; } catch (Exception e) { said(e); }
            keepRefused = false;
            check("its certificate's record not kept: refused, both hosts as they were, the certificate made revoked, no row", notKept
                    && now(c, "acct_t_bound", "localhost").equals("REQUIRE NONE") && now(c, "acct_t_bound", "%").equals("REQUIRE X509")
                    && MysqlCrl.revoked().size() == before + 1 && BOUND.isEmpty());
            // A failure once the first host is written.
            MysqlBoundAccounts.afterHost = h -> { throw new IllegalStateException("planted after " + h); };
            boolean half = false;
            try { MysqlBoundAccounts.bind(c, "acct_t_bound"); } catch (IllegalStateException e) { half = true; } catch (Exception e) { said(e); }
            MysqlBoundAccounts.afterHost = h -> {};
            check("a failure half way: both hosts as they were, its certificate revoked, its row gone", half
                    && now(c, "acct_t_bound", "localhost").equals("REQUIRE NONE") && now(c, "acct_t_bound", "%").equals("REQUIRE X509")
                    && MysqlCrl.revoked().size() == before + 2 && BOUND.isEmpty());
            check("refused: one of the panel's (panel), one MySQL does not have (none), a name the panel cannot write (name)",
                    bindRefused(c, "acct_t_site", "panel") && bindRefused(c, "acct_t_nobody", "none") && bindRefused(c, "acct t", "name"));
            check("  a cipher of someone's choice (outside): refused, left as it was (" + now(c, "acct_t_other", "%") + ")",
                    bindRefused(c, "acct_t_other", "outside") && now(c, "acct_t_other", "%").equals("REQUIRE (with a cipher)"));
            MysqlAccountCert.Outside made;
            try {
                made = MysqlBoundAccounts.bind(c, "acct_t_bound");
            } catch (Exception e) {
                check("bound: not refused (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")", false);
                throw e;
            }
            check("bound: both hosts require its own subject and the panel's CA", now(c, "acct_t_bound", "localhost").equals(own)
                    && now(c, "acct_t_bound", "%").equals(own));
            org.json.JSONObject prev = new org.json.JSONObject(BOUND.getOrDefault("acct_t_bound", "{}"));
            check("  what each host required kept for the way back", "REQUIRE NONE".equals(prev.optString("localhost"))
                    && "REQUIRE X509".equals(prev.optString("%")));
            check("  its certificate in the list, the account's subject, two years; the panel holding no copy and no key of it",
                    KEPT.stream().anyMatch(r -> r[1].equals(made.certPem()))
                            && made.certificate().getSubjectX500Principal().getName().equals("C=IT,O=Panel,OU=account,CN=acct_t_bound")
                            && Duration.between(made.certificate().getNotBefore().toInstant(), made.certificate().getNotAfter().toInstant()).toDays()
                            == MysqlAccountCert.OUTSIDE_DAYS
                            && !Files.exists(MysqlAccountCert.of("acct_t_bound"), LinkOption.NOFOLLOW_LINKS)
                            && !Files.exists(MysqlCrl.db().resolve("outside-key.new"), LinkOption.NOFOLLOW_LINKS));
            Path pem = base.resolve("bound.pem");
            Files.writeString(pem, made.certPem() + made.keyPem());
            Files.setPosixFilePermissions(pem, PosixFilePermissions.fromString("rw-------"));
            String[] in = handLogin(base, "acct_t_bound", pem);
            check("  MySQL lets it in with the ZIP's certificate (" + in[0] + ")", in[1].equals("0") && in[0].equals("acct_t_bound@localhost"));
            String[] noCert = handLogin(base, "acct_t_bound", null);
            check("  no certificate, with its password: refused", !noCert[1].equals("0") && noCert[0].contains("1045"));
            String[] swap = handLogin(base, "acct_t_bound", MysqlAccountCert.client("acct_t_site"));
            check("  another account's certificate of the same CA, with its password: refused", !swap[1].equals("0") && swap[0].contains("1045"));
            check("  bound again: refused (already)", bindRefused(c, "acct_t_bound", "already"));
            org.json.JSONObject listed = find(MysqlBoundAccounts.list(c), "acct_t_bound");
            check("  listed as bound, its own certificate", listed != null && listed.optBoolean("bound") && "own".equals(listed.optString("state")));
            MysqlAccounts.applyAll(c, false);
            String otherOff = now(c, "acct_t_other", "%");
            MysqlAccounts.applyAll(c, true);
            check("the start's run, the switch off then on: still bound on both hosts, its certificate kept", now(c, "acct_t_bound", "localhost").equals(own)
                    && now(c, "acct_t_bound", "%").equals(own) && !MysqlCrl.revoked().contains(MysqlCerts.serial(made.certificate())));
            check("  an open one made by hand with a cipher of someone's choice: left as it was, the switch off (" + otherOff + ") and on",
                    otherOff.equals("REQUIRE (with a cipher)") && now(c, "acct_t_other", "%").equals("REQUIRE (with a cipher)"));
            MysqlAccountCert.Outside second = MysqlAccountCert.outside("acct_t_bound", true);
            KEPT.add(new String[]{"acct_t_bound", second.certPem()});
            Files.writeString(pem, second.certPem() + second.keyPem());
            check("a second certificate for outside for it: MySQL takes it too", handLogin(base, "acct_t_bound", pem)[1].equals("0"));
            boolean notOurs = false;
            try { MysqlAccountCert.outside("acct_t_bound"); } catch (IllegalArgumentException e) { notOurs = true; }
            check("  the maker for the panel's accounts alone still refuses it", notOurs);
            Files.delete(pem);
            MysqlAccountCert.saved = () -> null;
            boolean stopped = false;
            try { MysqlBoundAccounts.unbind(c, "acct_t_bound", true); } catch (java.io.IOException e) { stopped = true; } catch (Exception e) { said(e); }
            MysqlAccountCert.saved = () -> new ArrayList<>(KEPT);
            check("its certificates not readable to revoke: giving it back stops before anything changes", stopped
                    && now(c, "acct_t_bound", "localhost").equals(own) && BOUND.containsKey("acct_t_bound"));
            String done = MysqlBoundAccounts.unbind(c, "acct_t_bound", true);
            check("given back (" + done + "): this machine's host NONE again, the open one as the switch says (X509), its row gone",
                    now(c, "acct_t_bound", "localhost").equals("REQUIRE NONE") && now(c, "acct_t_bound", "%").equals("REQUIRE X509")
                            && !BOUND.containsKey("acct_t_bound"));
            check("  both its certificates revoked", MysqlCrl.revoked().contains(MysqlCerts.serial(made.certificate()))
                    && MysqlCrl.revoked().contains(MysqlCerts.serial(second.certificate())));
            boolean notBound = false;
            try { MysqlBoundAccounts.unbind(c, "acct_t_bound", true); } catch (MysqlBoundAccounts.Refused r) { notBound = "notBound".equals(r.reason); } catch (Exception e) { said(e); }
            check("  given back again: refused (notBound)", notBound);
            MysqlAccountCert.Outside third = MysqlBoundAccounts.bind(c, "acct_t_bound");
            st.execute("DROP USER `acct_t_bound`@'localhost'");
            st.execute("DROP USER `acct_t_bound`@'%'");
            MysqlAccounts.applyAll(c, true);
            check("a bound one dropped from MySQL: at the next run its row gone and its certificate revoked", !BOUND.containsKey("acct_t_bound")
                    && MysqlCrl.revoked().contains(MysqlCerts.serial(third.certificate())));
            st.execute("ALTER USER `acct_t_hand`@'%' REQUIRE SSL");
            java.util.function.Supplier<Map<String, String>> keepStore = MysqlBoundAccounts.store;
            MysqlBoundAccounts.store = () -> null;
            boolean listNull, bindStopped = false;
            try {
                MysqlAccounts.applyAll(c, true);
                listNull = MysqlBoundAccounts.list(c) == null;
                try { MysqlBoundAccounts.bind(c, "acct_t_hand"); } catch (java.io.IOException e) { bindStopped = true; } catch (Exception e) { said(e); }
            } finally {
                MysqlBoundAccounts.store = keepStore;
            }
            check("the bound list not read: the accounts made by hand left as they are, none listed, none bound",
                    now(c, "acct_t_hand", "%").equals("REQUIRE SSL") && listNull && bindStopped);
        } finally {
            MysqlAccountCert.saved = keepSaved;
            MysqlBoundAccounts.afterHost = h -> {};
            keepRefused = false;
            BOUND.clear();
            KEPT.clear();
        }
    }

    static org.json.JSONObject find(org.json.JSONArray list, String user) {
        if (list == null) return null;
        for (int i = 0; i < list.length(); i++) if (user.equals(list.getJSONObject(i).optString("user"))) return list.getJSONObject(i);
        return null;
    }

    static String hostState(org.json.JSONObject account, String host) {
        org.json.JSONArray hosts = account.getJSONArray("hosts");
        for (int i = 0; i < hosts.length(); i++) if (host.equals(hosts.getJSONObject(i).optString("host"))) return hosts.getJSONObject(i).optString("state");
        return null;
    }

    /** An exception other than the one a check waits for: said, and the check stays red. */
    static void said(Exception e) {
        System.out.println("    (not the failure expected: " + e.getClass().getSimpleName() + ": " + e.getMessage() + ")");
    }

    static boolean bindRefused(Connection c, String user, String reason) throws Exception {
        try {
            MysqlBoundAccounts.bind(c, user);
            return false;
        } catch (MysqlBoundAccounts.Refused r) {
            return reason.equals(r.reason);
        } catch (java.io.IOException | java.sql.SQLException | RuntimeException e) {
            System.out.println("    (" + user + " not refused as " + reason + ": " + e.getClass().getSimpleName() + ": " + e.getMessage() + ")");
            return false;
        }
    }

    /** The mysql client as for an account the panel did not make: the CA's copy, the given certificate if any. */
    static String[] handLogin(Path base, String user, Path pem) throws Exception {
        Path opt = base.resolve("client-" + user + ".cnf");
        Files.writeString(opt, "[client]\npassword=\"" + PASSWORD + "\"\n");
        Files.setPosixFilePermissions(opt, PosixFilePermissions.fromString("rw-------"));
        List<String> cmd = new ArrayList<>(MysqlClient.connection("--defaults-extra-file=" + opt, user));
        if (pem != null) cmd.addAll(List.of("--ssl-cert=" + pem, "--ssl-key=" + pem));
        cmd.addAll(List.of("-N", "-B", "-e", "SELECT CURRENT_USER()"));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes()).trim();
        int exit = p.waitFor();
        Files.delete(opt);
        return new String[]{out, String.valueOf(exit)};
    }

    static void realMysql(String secrets) throws Exception {
        System.out.println("\n== 3. A real MySQL (MysqlAccounts.applyAll) ==");
        // A folder of the test's own with the real CA (so MySQL takes its certificates), its own CRL database: the
        // real folder and the CRL MySQL reads are never written.
        Path real = Path.of("/home/panel/configurations_files/mysql/ssl");
        Path base = Files.createTempDirectory("mysqlaccounts-real");
        Path ssl = Files.createDirectory(base.resolve("ssl"));
        Files.setPosixFilePermissions(ssl, PosixFilePermissions.fromString("rwxr-x---"));
        Files.copy(real.resolve("ca-cert.pem"), ssl.resolve("ca-cert.pem"));
        Files.copy(real.resolve("ca-key.pem"), ssl.resolve("ca-key.pem"));
        Files.setPosixFilePermissions(ssl.resolve("ca-key.pem"), PosixFilePermissions.fromString("rw-------"));
        MysqlSslDir.dir = ssl;
        try {
            realAccounts(base, secrets);
        } finally {
            delete(base);
        }
    }

    static void realAccounts(Path base, String secrets) throws Exception {
        Path cfg = Path.of("config");
        Files.createDirectories(cfg);
        Files.copy(Path.of(secrets), cfg.resolve("panel-secrets.properties"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        java.util.function.Supplier<Map<String, String>> keepPanel = MysqlAccounts.panel;
        java.util.Set<String> keepUse = MysqlAccounts.connectorsUse;
        java.util.function.Supplier<List<String>> keepSites = MysqlAccounts.sites;
        // The sites' folders and users of the test's own (SiteMysqlTls places the copies there): never /home/panel's.
        Path keepSitesDir = SiteUser.sites, keepPasswd = SiteUser.passwd;
        Path sitesDir = base.resolve("sites");
        StringBuilder passwd = new StringBuilder();
        int gid = 4381;
        for (String s : List.of("site1.example", "site2.example")) {
            Files.createDirectories(sitesDir.resolve(s));
            Files.setPosixFilePermissions(sitesDir.resolve(s), PosixFilePermissions.fromString("rwxr-x--x"));
            passwd.append(s.replace('.', '_')).append(":*:").append(gid).append(':').append(gid++).append(':').append(SiteUser.COMMENT).append(s)
                    .append(':').append(sitesDir.resolve(s)).append(":/usr/sbin/nologin\n");
        }
        Files.writeString(base.resolve("passwd"), passwd);
        SiteUser.sites = sitesDir;
        SiteUser.passwd = base.resolve("passwd");
        String[][] made = {{"acct_t_local", "localhost"}, {"acct_t_open", "%"}, {"acct_t_site", "localhost"}, {"acct_t_hand", "%"},
                {"acct_t_conn", "localhost"}, {"acct_t_bound", "localhost"}, {"acct_t_bound", "%"}, {"acct_t_other", "%"}};
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "mysql");
             Statement st = c.createStatement()) {
            st.execute("DROP USER IF EXISTS `acct_t_open`@'localhost'");   // left by a run stopped after the move
            for (String[] a : made) {
                st.execute("DROP USER IF EXISTS `" + a[0] + "`@'" + a[1] + "'");
                st.execute("CREATE USER `" + a[0] + "`@'" + a[1] + "' IDENTIFIED BY '" + PASSWORD + "' REQUIRE SSL");
            }
            Map<String, String> ours = new LinkedHashMap<>();
            ours.put("acct_t_local", null);
            ours.put("acct_t_open", null);
            ours.put("acct_t_site", "site1.example");
            ours.put("acct_t_conn", null);
            ours.put("acct_t_gone", null);
            MysqlAccounts.panel = () -> ours;
            MysqlAccounts.sites = () -> List.of("site1.example", "site2.example");
            MysqlAccounts.connectorsUse = java.util.Set.of("acct_t_conn");
            String issuer = MysqlAccountCert.caSubject();
            MysqlAccounts.Done d = MysqlAccounts.applyAll(c, true);
            check("written: " + d, d != null && d.written() >= 4);
            check("this machine's account, no site: its own certificate", now(c, "acct_t_local", "localhost")
                    .equals(MysqlAccountRequire.bound(MysqlAccountCert.subject("acct_t_local"), issuer)));
            check("an open one, the switch on: its own certificate", now(c, "acct_t_open", "%")
                    .equals(MysqlAccountRequire.bound(MysqlAccountCert.subject("acct_t_open"), issuer)));
            check("a site's: its own, made for the site", now(c, "acct_t_site", "localhost")
                    .equals(MysqlAccountRequire.bound(MysqlAccountCert.subject("acct_t_site"), issuer))
                    && "site site1.example".equals(Files.readString(MysqlAccountCert.of("acct_t_site").resolve(MysqlAccountCert.FOR)).trim()));
            Path siteCopy = SiteMysqlTls.copy("site1.example", "acct_t_site");
            check("  its copy in its site, root:<the site's group> rw-r-----, the panel's own text, and the CA's beside it",
                    Files.readString(siteCopy).equals(Files.readString(MysqlAccountCert.client("acct_t_site")))
                            && Files.readString(SiteMysqlTls.ca("site1.example")).equals(Files.readString(MysqlAccountCert.ca("acct_t_site")))
                            && PosixFilePermissions.toString(Files.getPosixFilePermissions(siteCopy, java.nio.file.LinkOption.NOFOLLOW_LINKS)).equals("rw-r-----")
                            && Integer.valueOf(4381).equals(Files.getAttribute(siteCopy, "unix:gid", java.nio.file.LinkOption.NOFOLLOW_LINKS)));
            String[] bySite = login(base, "acct_t_site", List.of("--ssl-cert=" + siteCopy, "--ssl-key=" + siteCopy));
            check("  MySQL lets the site in with its copy (" + bySite[0] + ")", bySite[1].equals("0") && bySite[0].equals("acct_t_site@localhost"));
            check("  the other sites hold no copy of it", !Files.exists(SiteMysqlTls.copy("site2.example", "acct_t_site")));
            // A new account for a site, as its creation asks for the clause: its copy there at once, the list not knowing it yet.
            String clause = MysqlAccounts.requireFor("acct_t_new", true, "site2.example", false);
            Path newCopy = SiteMysqlTls.copy("site2.example", "acct_t_new");
            check("a new account for a site (the creation's clause): its own certificate, its copy placed at once, before the list knows it",
                    clause.equals(MysqlAccountRequire.bound(MysqlAccountCert.subject("acct_t_new"), issuer))
                            && Files.isRegularFile(newCopy, LinkOption.NOFOLLOW_LINKS)
                            && Files.readString(newCopy).equals(Files.readString(MysqlAccountCert.client("acct_t_new"))));
            MysqlAccountCert.forget("acct_t_new");
            MysqlAccounts.copies(ours);
            check("  a creation the list never saw: its copy gone at the next change", !Files.exists(newCopy, LinkOption.NOFOLLOW_LINKS));
            check("one made by hand, open, the switch on: X509 as before", now(c, "acct_t_hand", "%").equals("REQUIRE X509"));
            check("one a connector of before logs in with: left as it was, counted", now(c, "acct_t_conn", "localhost").equals("REQUIRE SSL")
                    && d.left() >= 1 && !Files.exists(MysqlAccountCert.of("acct_t_conn")));
            check("the connectors' own and MySQL's own never touched", now(c, "root", "localhost").startsWith("REQUIRE"));
            String[] in = login(base, "acct_t_local", null);
            check("the SQL import's client opens it with its own certificate: " + in[0], in[1].equals("0") && in[0].equals("acct_t_local@localhost"));
            Path openCert = MysqlAccountCert.client("acct_t_open");
            String[] swapped = login(base, "acct_t_local", List.of("--ssl-cert=" + openCert, "--ssl-key=" + openCert));
            check("  another account's certificate of the same CA, with the right password: refused (" + swapped[0].replaceAll("\\s+", " ") + ")",
                    !swapped[1].equals("0") && swapped[0].contains("1045"));
            String[] none = login(base, "acct_t_local", List.of("--ssl-mode=VERIFY_CA", "--ssl-mode=VERIFY_CA"));
            check("  no certificate, with the right password: refused", !none[1].equals("0") && none[0].contains("1045"));
            // A certificate for a client outside (the SSL page's, MYSQL-ACCOUNT-CERTS.md 3.7): MySQL takes it as the account's.
            MysqlAccountCert.Outside outside = MysqlAccountCert.outside("acct_t_local");
            Path outsidePem = base.resolve("outside-acct_t_local.pem");
            Files.writeString(outsidePem, outside.certPem() + outside.keyPem());
            Files.setPosixFilePermissions(outsidePem, PosixFilePermissions.fromString("rw-------"));
            String[] fromOutside = login(base, "acct_t_local", List.of("--ssl-cert=" + outsidePem, "--ssl-key=" + outsidePem));
            check("  a certificate for outside, made by the SSL page's maker: MySQL takes it as the account's (" + fromOutside[0] + ")",
                    fromOutside[1].equals("0") && fromOutside[0].equals("acct_t_local@localhost"));
            check("  the panel's own copy still opens it beside it", login(base, "acct_t_local", null)[1].equals("0"));
            Files.delete(outsidePem);
            String outsideSerial = MysqlCerts.serial(outside.certificate());
            java.util.function.Supplier<List<String[]>> keepSaved = MysqlAccountCert.saved;
            MysqlAccountCert.saved = () -> List.<String[]>of(new String[]{"acct_t_local", outside.certPem()});
            check("  the client checks MySQL against the CA's copy beside the account's certificate",
                    MysqlClient.connection("--x", "acct_t_local").containsAll(List.of("--ssl-mode=VERIFY_CA", "--ssl-ca=" + MysqlAccountCert.ca("acct_t_local"))));
            MysqlAccounts.Done again = MysqlAccounts.applyAll(c, true);
            check("the second time: nothing written (" + again + ")", again != null && again.written() == 0 && again.forgotten() == 0);
            String openOn = MysqlCerts.serial(cert("acct_t_open"));
            MysqlAccounts.Done off = MysqlAccounts.applyAll(c, false);
            check("  the open one's certificate, no longer wanted, revoked and removed", !Files.exists(MysqlAccountCert.of("acct_t_open"))
                    && MysqlCrl.revoked().contains(openOn));
            check("the switch off: the open one TLS only, the open ones made by hand NONE, the others kept (" + off + ")",
                    now(c, "acct_t_open", "%").equals("REQUIRE SSL") && now(c, "acct_t_hand", "%").equals("REQUIRE NONE")
                            && now(c, "acct_t_bound", "%").equals("REQUIRE NONE") && now(c, "acct_t_other", "%").equals("REQUIRE NONE")
                            && now(c, "acct_t_bound", "localhost").equals("REQUIRE SSL")
                            && now(c, "acct_t_local", "localhost").startsWith("REQUIRE SUBJECT") && off.written() == 4);
            boolean keptUntil = !MysqlCrl.revoked().contains(outsideSerial);
            ours.remove("acct_t_local");
            String localSerial = MysqlCerts.serial(cert("acct_t_local"));
            MysqlAccounts.Done forgot = MysqlAccounts.applyAll(c, false);
            check("an account no longer the panel's: its certificate revoked and removed (" + forgot + ")", forgot.forgotten() == 1
                    && !Files.exists(MysqlAccountCert.of("acct_t_local")) && MysqlCrl.revoked().contains(localSerial));
            check("  its certificate for outside revoked too, kept until then (the runs before, the switch off included)",
                    MysqlCrl.revoked().contains(outsideSerial) && keptUntil);
            MysqlAccountCert.saved = keepSaved;
            // A site given and taken back (MYSQL-ACCOUNT-CERTS.md stage 2).
            check("given to a site (switch off): its own certificate now, made for the site, its copy there",
                    MysqlAccounts.moveToSite(c, "acct_t_open", "site2.example", false)
                            && now(c, "acct_t_open", "%").equals(MysqlAccountRequire.bound(MysqlAccountCert.subject("acct_t_open"), issuer))
                            && "site site2.example".equals(Files.readString(MysqlAccountCert.of("acct_t_open").resolve(MysqlAccountCert.FOR)).trim())
                            && Files.readString(SiteMysqlTls.copy("site2.example", "acct_t_open")).equals(Files.readString(MysqlAccountCert.client("acct_t_open"))));
            String siteSerial = MysqlCerts.serial(cert("acct_t_open"));
            check("  taken back (no site, open, switch off): TLS alone, the site's certificate revoked and removed",
                    MysqlAccounts.moveToSite(c, "acct_t_open", null, false) && now(c, "acct_t_open", "%").equals("REQUIRE SSL")
                            && !Files.exists(MysqlAccountCert.of("acct_t_open")) && MysqlCrl.revoked().contains(siteSerial)
                            && !Files.exists(SiteMysqlTls.copy("site2.example", "acct_t_open")));
            boolean unknown = false;
            try { MysqlAccounts.moveToSite(c, "acct_t_open", "other.example", false); } catch (MysqlAccounts.UnknownSite e) { unknown = true; }
            check("  a site the panel does not have: refused, nothing changed", unknown && now(c, "acct_t_open", "%").equals("REQUIRE SSL"));
            check("  one a connector of before uses, or one not the panel's: not moved", !MysqlAccounts.moveToSite(c, "acct_t_conn", "site2.example", false)
                    && !MysqlAccounts.moveToSite(c, "acct_t_hand", "site2.example", false));
            Map<String, String> withGone = new LinkedHashMap<>();
            withGone.put("acct_t_open", "gone.example");
            withGone.put("acct_t_site", "site1.example");
            Map<String, String> read = MysqlAccounts.withKnownSites(withGone, List.of("site1.example"));
            check("a site the panel no longer has read as none; the sites unreadable: the list as it is",
                    read.get("acct_t_open") == null && read.containsKey("acct_t_open") && "site1.example".equals(read.get("acct_t_site"))
                            && MysqlAccounts.withKnownSites(withGone, null) == withGone);
            // The site deleted (its nginx file gone, as SiteOps.deleted leaves it before MysqlAccounts.siteGone).
            String siteOne = MysqlCerts.serial(cert("acct_t_site"));
            MysqlAccounts.sites = () -> List.of("site2.example");
            MysqlAccounts.Done gone = MysqlAccounts.applyAll(c, false);
            check("its site deleted: the account's certificate made again for no site, the site's revoked (" + gone + ")",
                    now(c, "acct_t_site", "localhost").equals(MysqlAccountRequire.bound(MysqlAccountCert.subject("acct_t_site"), issuer))
                            && "outside".equals(Files.readString(MysqlAccountCert.of("acct_t_site").resolve(MysqlAccountCert.FOR)).trim())
                            && MysqlCrl.revoked().contains(siteOne) && !siteOne.equals(MysqlCerts.serial(cert("acct_t_site"))));
            MysqlAccounts.sites = () -> List.of("site1.example", "site2.example");
            MysqlAccounts.panel = () -> null;
            check("the panel's list unreadable: nothing done", MysqlAccounts.applyAll(c, true) == null && now(c, "acct_t_open", "%").equals("REQUIRE SSL"));
            MysqlAccounts.panel = () -> ours;
            MysqlAccounts.connectorsUse = java.util.Set.of();
            check("SiteMysqlHost moves with the clause it is given", SiteMysqlHost.set(c, "acct_t_open", false, o -> "REQUIRE SSL")
                    .optBoolean("changed") && now(c, "acct_t_open", "localhost").equals("REQUIRE SSL"));
            realBound(c, st, base, issuer);
            // MysqlAccounts.siteGone as SiteOps.deleted calls it, with the panel's real list (a database of the test's own,
            // where the only account is the site's: the others' certificates go, which is why this is the last check).
            org.daemoxcp.web.db.DatabaseManager mainBefore = org.daemoxcp.web.Main.dbManager;
            org.daemoxcp.web.db.DatabaseManager db = new org.daemoxcp.web.db.DatabaseManager("jdbc:sqlite:" + base.resolve("panel-of-the-test.db"));
            org.daemoxcp.web.Main.dbManager = db;
            try {
                db.ensureMysqlUsersTable();
                db.insertMysqlUser("acct_t_site", PASSWORD, "db_t_site", "", "site2.example");
                MysqlAccounts.panel = MysqlAccounts::panelAccounts;
                MysqlAccounts.applyAll(c, false);
                String ofSite = MysqlCerts.serial(cert("acct_t_site"));
                boolean madeForIt = "site site2.example".equals(Files.readString(MysqlAccountCert.of("acct_t_site").resolve(MysqlAccountCert.FOR)).trim());
                MysqlAccounts.sites = () -> List.of("site1.example");
                int cleared = MysqlAccounts.siteGone("site2.example");
                check("a site deleted (siteGone): its account's row loses it, its certificate made again for no site, the site's revoked ("
                        + cleared + ")", madeForIt && cleared == 1 && db.mysqlUserRows().get(0).getString("site").isEmpty()
                        && "outside".equals(Files.readString(MysqlAccountCert.of("acct_t_site").resolve(MysqlAccountCert.FOR)).trim())
                        && MysqlCrl.revoked().contains(ofSite)
                        && now(c, "acct_t_site", "localhost").equals(MysqlAccountRequire.bound(MysqlAccountCert.subject("acct_t_site"), issuer)));
                check("  the same site again: nothing to do; a name not of a site's form: refused", MysqlAccounts.siteGone("site2.example") == 0
                        && MysqlAccounts.siteGone("../etc") == -1);
            } finally {
                org.daemoxcp.web.Main.dbManager = mainBefore;
            }
        } finally {
            SiteUser.sites = keepSitesDir;
            SiteUser.passwd = keepPasswd;
            MysqlAccounts.sites = keepSites;
            MysqlAccounts.panel = keepPanel;
            MysqlAccounts.connectorsUse = keepUse;
            try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "mysql");
                 Statement st = c.createStatement()) {
                for (String[] a : made) st.execute("DROP USER IF EXISTS `" + a[0] + "`@'" + a[1] + "'");
                st.execute("DROP USER IF EXISTS `acct_t_open`@'localhost'");
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM mysql.user WHERE User LIKE 'acct\\_t\\_%'")) {
                    rs.next();
                    check("the test's accounts dropped", rs.getInt(1) == 0);
                }
            } finally {
                Files.deleteIfExists(cfg.resolve("panel-secrets.properties"));
            }
        }
    }
}
