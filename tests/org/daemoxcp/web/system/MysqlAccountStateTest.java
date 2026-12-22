package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * What the databases page says of each account's certificate (MysqlAccountState, MYSQL-ACCOUNT-CERTS.md 3.6): the
 * state from what MySQL requires against the account's own subject and the panel's CA, the copy's end and the days left
 * (60, when the panel makes it again: one shown under them failed to be made again), every other requirement in its own
 * word; and where a site's account's files are. The certificates are made with openssl in a folder of the test's own.
 *
 * Run on the FreeBSD machine (openssl from the base system). The real list, from a real MySQL and a real site's jail,
 * is checked by the kit's live round (webstep/acct-connect-live.js).
 */
public class MysqlAccountStateTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static void openssl(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("/usr/bin/openssl");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        if (p.waitFor() != 0) throw new IllegalStateException("openssl " + args[0] + " failed");
    }

    /** A self-signed EC certificate: valid for {@code days}, or between the two dates given as openssl reads them. */
    static X509Certificate cert(Path dir, String name, String... validity) throws Exception {
        Path key = dir.resolve(name + ".key"), pem = dir.resolve(name + ".pem");
        List<String> args = new ArrayList<>(List.of("req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                "-keyout", key.toString(), "-out", pem.toString(), "-subj", "/CN=" + name + "/OU=account/O=Panel/C=IT"));
        args.addAll(List.of(validity));
        openssl(args.toArray(new String[0]));
        try (InputStream in = Files.newInputStream(pem)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("mysqlaccountstate");
        try {
            states(dir);
            connect();
        } finally {
            try (Stream<Path> s = Files.walk(dir)) {
                for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
            }
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void states(Path dir) throws Exception {
        System.out.println("== 1. The state of an account's certificate ==");
        String ca = "/CN=MySQL_CA/O=Panel/C=IT";
        String own = "REQUIRE SUBJECT '/CN=acct_a/OU=account/O=Panel/C=IT' AND ISSUER '" + ca + "'";
        X509Certificate year = cert(dir, "year", "-days", "365");
        X509Certificate days60 = cert(dir, "days60", "-days", "61");
        X509Certificate days59 = cert(dir, "days59", "-days", "59");
        X509Certificate ended = cert(dir, "ended", "-not_before", "20250101000000Z", "-not_after", "20250201000000Z");
        // Read after the certificates are made: their dates are whole seconds, so a now read before them was 59 days
        // and a little from the 59 days' end whenever their making crossed a second (20/12/2026, a busy VM).
        Instant now = Instant.now();

        JSONObject o = MysqlAccountState.of("acct_a", own, ca, year, now);
        check("bound to its own subject and the panel's CA, a year left: own, with its end and the days left",
                "own".equals(o.optString("state")) && o.optString("until").matches("20[0-9]{2}-[0-9]{2}-[0-9]{2}")
                        && o.optLong("daysLeft") >= 363 && o.optLong("daysLeft") <= 365);
        check("  the end as the copy says, in UTC", o.optString("until").equals(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd")
                .withZone(java.time.ZoneOffset.UTC).format(year.getNotAfter().toInstant())));
        check("60 days left (and a few hours): still own, as the panel would not make it again yet",
                "own".equals(MysqlAccountState.of("acct_a", own, ca, days60, now).optString("state")));
        JSONObject e = MysqlAccountState.of("acct_a", own, ca, days59, now);
        check("under 60 days: ending (the panel should have made it again), with its days left",
                "ending".equals(e.optString("state")) && e.optLong("daysLeft") == 58);
        JSONObject x = MysqlAccountState.of("acct_a", own, ca, ended, now);
        check("ended: said as ended, its end the date it ended, 0 days left",
                "ended".equals(x.optString("state")) && "2025-02-01".equals(x.optString("until")) && x.optLong("daysLeft") == 0);
        check("bound, but no copy in the panel: missing", "missing".equals(MysqlAccountState.of("acct_a", own, ca, null, now).optString("state")));
        check("MySQL not read: unknown, and nothing else said",
                "unknown".equals(MysqlAccountState.of("acct_a", null, ca, year, now).optString("state")) && MysqlAccountState.of("acct_a", null, ca, year, now).length() == 1);

        System.out.println("\n== 2. Any other requirement: never said as its own ==");
        check("another account's subject: outside", "outside".equals(MysqlAccountState.of("acct_b", own, ca, year, now).optString("state")));
        check("the subject the SSL page gave before (no OU): outside", "outside".equals(MysqlAccountState.of("acct_a",
                "REQUIRE SUBJECT '/CN=acct_a/O=Panel/C=IT' AND ISSUER '" + ca + "'", ca, year, now).optString("state")));
        check("its subject, another CA: outside", "outside".equals(MysqlAccountState.of("acct_a", own, "/CN=Other_CA/O=Elsewhere/C=IT", year, now).optString("state")));
        check("its subject alone, no issuer: outside", "outside".equals(MysqlAccountState.of("acct_a",
                "REQUIRE SUBJECT '/CN=acct_a/OU=account/O=Panel/C=IT'", ca, year, now).optString("state")));
        check("no CA of the panel's: its subject is not said as its own", "outside".equals(MysqlAccountState.of("acct_a", own, null, year, now).optString("state")));
        check("a name the clause cannot quote: outside, no exception", "outside".equals(MysqlAccountState.of("a'b", own, ca, year, now).optString("state")));
        check("REQUIRE SSL: tls", "tls".equals(MysqlAccountState.of("acct_a", MysqlAccountRequire.current("ANY", "", "", ""), ca, year, now).optString("state")));
        check("REQUIRE X509: any", "any".equals(MysqlAccountState.of("acct_a", MysqlAccountRequire.current("X509", "", "", ""), ca, year, now).optString("state")));
        check("REQUIRE NONE: none", "none".equals(MysqlAccountState.of("acct_a", MysqlAccountRequire.current("", "", "", ""), ca, year, now).optString("state")));
        check("a cipher: outside", "outside".equals(MysqlAccountState.of("acct_a", MysqlAccountRequire.current("SPECIFIED", "", "", "AES"), ca, year, now).optString("state")));
        check("its own subject and CA with a cipher too: outside", "outside".equals(MysqlAccountState.of("acct_a",
                MysqlAccountRequire.current("SPECIFIED", "/CN=acct_a/OU=account/O=Panel/C=IT", ca, "AES"), ca, year, now).optString("state")));
        check("only the own state carries an end", !MysqlAccountState.of("acct_a", "REQUIRE SSL", ca, year, now).has("until"));
        check("the 60 days are the panel's own (MysqlAccountCert.RENEW_BEFORE)", MysqlAccountState.SOON_DAYS == 60);
    }

    static void connect() {
        System.out.println("\n== 3. Where a site's account's files are ==");
        JSONObject c = MysqlAccountState.connect("shop.example", "u_shop", 3307);
        check("host 127.0.0.1 and the port given", "127.0.0.1".equals(c.optString("host")) && c.optInt("port") == 3307);
        check("its certificate and key in the site's folder, as its jail sees them",
                "/home/panel/shop.example/mysql_tls/u_shop.pem".equals(c.optString("certFile")));
        check("the CA's copy next to it", "/home/panel/shop.example/mysql_tls/ca.pem".equals(c.optString("caFile")));
        check("the same paths the copies are written to (SiteMysqlTls)", c.optString("certFile").equals(SiteMysqlTls.copy("shop.example", "u_shop").toString())
                && c.optString("caFile").equals(SiteMysqlTls.ca("shop.example").toString()));
    }
}
