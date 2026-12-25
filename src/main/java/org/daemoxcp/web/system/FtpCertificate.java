package org.daemoxcp.web.system;

import org.daemoxcp.web.security.PemTls;
import org.daemoxcp.web.util.HostLiteral;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** The FTP server's certificate: read, or made by the panel when there is no name for Let's Encrypt. */
final class FtpCertificate {

    private FtpCertificate() {}

    /** Days of a certificate the panel makes: whoever connects keeps its fingerprint, so it changes as rarely as it may. */
    static final int OWN_DAYS = 3650;

    /** The one in use. {@code ownMade}: signed by itself. {@code fingerprint}: SHA-256, as the FTP programs show it. */
    record InUse(Instant notAfter, long daysLeft, List<String> names, boolean ownMade, String fingerprint) {
        /** Whether it is the kind that is wanted, for the name that is wanted. */
        boolean fits(FtpServer.State s) {
            return ownMade == (s.certificate() == FtpServer.Certificate.OWN) && (s.name().isEmpty() || PemTls.covers(names, s.name()));
        }
    }

    /** What the file holds, null when there is none or it cannot be read. */
    static InUse inUse(Path pem) {
        try {
            if (!Files.isRegularFile(pem, LinkOption.NOFOLLOW_LINKS)) return null;
            // The key comes first in the file, and a reader of certificates stops at it.
            String text = Files.readString(pem);
            X509Certificate c = PemTls.certificates(text.substring(text.indexOf("-----BEGIN CERTIFICATE-----"))).get(0);
            Instant end = c.getNotAfter().toInstant();
            return new InUse(end, Duration.between(Instant.now(), end).toDays(), PemTls.names(c),
                    c.getIssuerX500Principal().equals(c.getSubjectX500Principal()), fingerprint(c.getEncoded()));
        } catch (Exception e) {
            return null;
        }
    }

    /** SHA-256 as FTP programs write it: pairs, a colon between them, lowercase. Pure. */
    static String fingerprint(byte[] der) throws java.security.NoSuchAlgorithmException {
        return HexFormat.ofDelimiter(":").formatHex(MessageDigest.getInstance("SHA-256").digest(der));
    }

    /** The key, then its certificate, then the issuers': what pure-ftpd reads. Pure. */
    static String together(String key, String leaf, String issuers) {
        return key.strip() + "\n" + leaf.strip() + "\n" + (issuers == null || issuers.isBlank() ? "" : issuers.strip() + "\n");
    }

    /** A key and a certificate signed by itself, for the name and the addresses it is reached at ({@code passive}: the public one, "" if the server has it). */
    static String own(String name, String passive, PhpJails.Log log) throws IOException {
        List<String> san = new ArrayList<>();
        if (!name.isEmpty()) san.add("DNS:" + name);
        if (!passive.isEmpty()) san.add("IP:" + passive);
        ServerAddresses.State now = ServerAddresses.read();
        for (ServerAddresses.Side side : List.of(now.v4(), now.v6()))
            for (String a : side == null ? List.<String>of() : side.addresses()) {
                InetAddress i = TrustedProxy.address(a);
                if (i != null) san.add("IP:" + (i.getAddress().length == 16 ? HostLiteral.shortForm(i.getAddress()) : i.getHostAddress()));
            }
        if (san.isEmpty()) san.add("IP:127.0.0.1");
        AtomicReplace.removeLeftoverFolders(FtpJail.conf, java.util.regex.Pattern.compile("new\\.[0-9]{1,20}"), java.time.Instant.now());
        Path work = Files.createTempDirectory(FtpJail.conf, "new.", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path key = work.resolve("key.pem"), cert = work.resolve("certificate.pem");
        try {
            Shell.Result r = Shell.run(Duration.ofSeconds(60), "/usr/bin/openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256",
                    "-sha256", "-nodes", "-days", String.valueOf(OWN_DAYS), "-keyout", key.toString(), "-out", cert.toString(),
                    "-subj", "/CN=" + (name.isEmpty() || name.length() > 64 ? "FTP" : name), "-addext", "subjectAltName=" + String.join(",", san),
                    "-addext", "basicConstraints=critical,CA:FALSE", "-addext", "keyUsage=critical,digitalSignature", "-addext", "extendedKeyUsage=serverAuth");
            if (!r.success()) throw new IOException("the certificate was not made: " + r.outputTrim());
            log.line("made by the panel for " + String.join(", ", san) + ", " + OWN_DAYS + " days");
            return together(Files.readString(key), Files.readString(cert), "");
        } finally {
            Files.deleteIfExists(key);
            Files.deleteIfExists(cert);
            Files.deleteIfExists(work);
        }
    }

    /** The order's key and request, once the certificate is in the server's file. */
    static void orderDone(String name) throws IOException {
        Files.deleteIfExists(SiteAcme.keys.resolve(name + ".key"));
        Files.deleteIfExists(SiteAcme.requests.resolve(name + ".csr"));
    }
}
