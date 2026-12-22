package org.daemoxcp.web.handlers.mysql;

import org.daemoxcp.web.system.MysqlCerts;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * What the SSL page says of each saved MySQL client certificate (MysqlTlsClientCert.state, 30/11/2026), and so whether it
 * offers to revoke it and whether «Download latest certificate» gives it: valid, revoked, of a CA no longer in use, expired,
 * unreadable (the "exposed" state went on 19/12/2026: MysqlSharedCerts revokes those at the start). And the database's
 * serials (decimal) read as the CRL's.
 *
 * Runs anywhere with /usr/bin/openssl 3.4 or later (FreeBSD 15's); it touches nothing outside its own folder.
 */
public class ClientCertStateTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static int openssl(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("/usr/bin/openssl");
        cmd.addAll(List.of(args));
        return new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    }

    static void ca(Path dir) throws Exception {
        openssl("genrsa", "-out", dir.resolve("ca-key.pem").toString(), "2048");
        openssl("req", "-new", "-x509", "-key", dir.resolve("ca-key.pem").toString(), "-days", "7300", "-subj", "/CN=CA " + dir.getFileName(),
                "-out", dir.resolve("ca-cert.pem").toString());
    }

    /** A certificate's PEM signed by the CA in dir; extra are x509's own options (its dates). */
    static String cert(Path dir, String cn, String... extra) throws Exception {
        Path key = dir.resolve(cn + "-key.pem"), req = dir.resolve(cn + "-req.pem"), cert = dir.resolve(cn + "-cert.pem");
        openssl("genrsa", "-out", key.toString(), "2048");
        openssl("req", "-new", "-key", key.toString(), "-out", req.toString(), "-subj", "/CN=" + cn);
        List<String> x = new ArrayList<>(List.of("x509", "-req", "-in", req.toString(), "-CA", dir.resolve("ca-cert.pem").toString(),
                "-CAkey", dir.resolve("ca-key.pem").toString(), "-set_serial", MysqlCerts.newSerial(), "-out", cert.toString()));
        x.addAll(extra.length == 0 ? List.of("-days", "7300") : List.of(extra));
        int rc = openssl(x.toArray(new String[0]));
        return rc == 0 ? Files.readString(cert) : null;
    }

    static String serial(String pem) throws Exception {
        X509Certificate c = (X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(pem.getBytes()));
        return MysqlCerts.serial(c);
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("clientcertstate");
        try {
            Path ours = Files.createDirectory(base.resolve("ours")), old = Files.createDirectory(base.resolve("old"));
            ca(ours);
            ca(old);
            X509Certificate ca = MysqlCerts.read(ours.resolve("ca-cert.pem"));
            String valid = cert(ours, "user_valid"), revoked = cert(ours, "user_revoked");
            String ofOld = cert(old, "user_old");
            String expired = cert(ours, "user_expired", "-not_before", "20200101000000Z", "-not_after", "20200102000000Z");
            check("(the certificates made; an expired one with x509 -not_after, OpenSSL 3.4 or later)",
                    valid != null && revoked != null && ofOld != null && expired != null);
            Set<String> rev = Set.of(serial(revoked));

            System.out.println("== The states ==");
            check("one of the CA in use, not revoked: valid", "valid".equals(MysqlTlsClientCert.state(valid, ca, rev)));
            check("one in the CRL: revoked", "revoked".equals(MysqlTlsClientCert.state(revoked, ca, rev)));
            check("one of another CA: oldCa (MySQL refuses it already)", "oldCa".equals(MysqlTlsClientCert.state(ofOld, ca, rev)));
            check("  any, when no CA can be read", "oldCa".equals(MysqlTlsClientCert.state(valid, null, rev)));
            check("one past its end: expired", "expired".equals(MysqlTlsClientCert.state(expired, ca, rev)));
            check("not a certificate, empty, null: unreadable", "unreadable".equals(MysqlTlsClientCert.state("not a cert", ca, rev))
                    && "unreadable".equals(MysqlTlsClientCert.state("", ca, rev)) && "unreadable".equals(MysqlTlsClientCert.state(null, ca, rev)));

            System.out.println("\n== The database's serials ==");
            check("decimal as the database keeps them, hex as the CRL: 57139 = DF33, 0 = 0",
                    "DF33".equals(MysqlTlsClientCert.hexSerial("57139")) && "0".equals(MysqlTlsClientCert.hexSerial("0")));
            X509Certificate v = (X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificate(new java.io.ByteArrayInputStream(valid.getBytes()));
            check("  a 128-bit one as the page saves it (getSerialNumber().toString()) and as the CRL names it: the same",
                    serial(valid).equals(MysqlTlsClientCert.hexSerial(v.getSerialNumber().toString())));
            check("  not a number, empty, null: none", MysqlTlsClientCert.hexSerial("12ab") == null && MysqlTlsClientCert.hexSerial("") == null
                    && MysqlTlsClientCert.hexSerial(null) == null);
        } finally {
            try (Stream<Path> s = Files.walk(base)) {
                for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
            }
        }
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
