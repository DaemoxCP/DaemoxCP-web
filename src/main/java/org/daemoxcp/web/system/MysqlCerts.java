package org.daemoxcp.web.system;

import java.io.InputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

/**
 * What every maker and reader of the panel's MySQL certificates shares: a serial for a new certificate, a certificate
 * file read, its serial as the CRL writes it, its CN. Until 19/12/2026 these lived in the class of the panel's own client
 * certificate, which is gone (MysqlSharedCerts).
 */
public final class MysqlCerts {

    private MysqlCerts() {}

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * A serial for a certificate of the panel's CA, for -set_serial: 128 random bits ("0x..."), so that no two
     * certificates share one (until 30/11/2026 they were five digits from the clock, and a CRL revokes by serial).
     */
    public static String newSerial() {
        return "0x" + new BigInteger(127, RANDOM).add(BigInteger.ONE).toString(16);
    }

    /** A certificate file read as X.509; null if it is not one. */
    public static X509Certificate read(Path p) {
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return null;
        try (InputStream in = Files.newInputStream(p)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        } catch (Exception e) {
            return null;
        }
    }

    /** A certificate's serial as MysqlCrl writes it (upper-case hex, no leading zeros). */
    public static String serial(X509Certificate c) {
        return MysqlCrl.normal(c.getSerialNumber().toString(16));
    }

    /** The certificate's CN, or "". */
    public static String cn(X509Certificate c) {
        for (String part : c.getSubjectX500Principal().getName().split(","))
            if (part.trim().startsWith("CN=")) return part.trim().substring(3);
        return "";
    }
}
