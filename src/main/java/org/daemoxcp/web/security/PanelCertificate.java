package org.daemoxcp.web.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

/**
 * The certificate the panel presents itself with, generated if there is none.
 *
 * <p>The panel speaks only TLS, and without a certificate it does not start: it exited with
 * "ERROR: SSL Certificate is empty! Please configure your SSL certificate in 'Modify Data'
 * menu" and code 1. That is: a fresh installation did not open, and the first thing asked
 * of the administrator was to obtain a certificate and paste it into a text form inside
 * a terminal, before even having seen the sign-in page.
 *
 * <p>The machine can make a self-signed certificate in two seconds. It is not a security
 * <em>choice</em>: it is the minimum for the traffic to be encrypted and the panel to be
 * reachable. The browser will warn that it does not know it — rightly so, because no
 * authority signed it — and whoever puts the panel in production will give it a real
 * certificate (Let's Encrypt, or the Cloudflare origin certificate) from the "Modify Data"
 * item. The difference from before is that now there is a panel to open to do it.
 *
 * <p>It uses {@code openssl}, which on FreeBSD is in base: writing it in Java would mean
 * {@code sun.security.x509}, which is not exported since JDK 17, or one more library in the jar
 * for something the system already has.
 *
 * <p>The subject alternative name (SAN) is always there: without it, a modern browser rejects
 * the certificate regardless of the CN, and we would be back to an unreachable panel for another
 * reason. If the configured name is an IP address the SAN is {@code IP:}, otherwise {@code DNS:},
 * plus {@code localhost} and {@code 127.0.0.1}, because that is how one connects from the machine
 * itself.
 */
public final class PanelCertificate {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(PanelCertificate.class.getName());

    private PanelCertificate() {}

    /** How long it is valid: ten years. It is a patch to get started, not the production certificate. */
    public static final int DAYS = 3650;

    /** The certificate and its private key, in PEM. */
    public record Pair(String certificate, String key) {}

    /** The folder for temporary files (700, next to the secrets). The tests move it. */
    static Path dir = Paths.get("config");

    /**
     * Generates a self-signed certificate for {@code host}.
     *
     * @return the pair, or null if it could not be generated (openssl missing or failed):
     *         the caller says so and stops, because starting without TLS is not an option
     */
    public static Pair generate(String host) {
        String name = host == null || host.isBlank() ? "localhost" : host.trim();
        // The panel's name, saved in its database, goes into -subj /CN= and subjectAltName=: a "/" would add fields to
        // the subject, a "," other names. Only a host field (a name, an IPv4 or IPv6 address); otherwise localhost
        // (SafeNames, stage 3 of the privilege separation).
        String field = org.daemoxcp.web.util.HostLiteral.field(name);
        if (field == null || field.startsWith("-") || field.startsWith(".") || field.endsWith(".")) {
            LOGGER.warning("The panel's saved name is not a host name or an address: the certificate is made for localhost.");
            field = "localhost";
        }
        name = field;
        Path key = null, cert = null;
        try {
            Files.createDirectories(dir);
            try { org.daemoxcp.web.system.PanelSeparation.keepPrivate(dir, "rwxr-x---"); } catch (UnsupportedOperationException ignored) { }
            // A generation stopped before its end (a kill, a power cut) left its key in clear beside the secrets file:
            // removed here, the next time one is made, once older than a generation can take.
            org.daemoxcp.web.system.AtomicReplace.removeLeftovers(dir, java.util.regex.Pattern.compile("panel-tls-[0-9]{1,20}\\.(key|crt)"),
                    java.time.Instant.now());
            key = Files.createTempFile(dir, "panel-tls-", ".key");
            cert = Files.createTempFile(dir, "panel-tls-", ".crt");
            setPermissions(key, "rw-------");
            setPermissions(cert, "rw-------");

            List<String> command = List.of(
                    "openssl", "req", "-x509", "-newkey", "rsa:2048", "-sha256", "-nodes",
                    "-days", String.valueOf(DAYS),
                    "-keyout", key.toString(), "-out", cert.toString(),
                    "-subj", "/CN=" + name,
                    "-addext", "subjectAltName=" + san(name),
                    "-addext", "basicConstraints=critical,CA:FALSE",
                    "-addext", "keyUsage=critical,digitalSignature,keyEncipherment",
                    "-addext", "extendedKeyUsage=serverAuth");
            // Shell: the panel's full PATH (started by rc.d it may lack /usr/local), the output read beside the wait.
            // Until 18/12/2026 it was read to its end first, and an openssl that hung was never stopped.
            org.daemoxcp.web.util.Shell.Result made = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(60),
                    command.toArray(new String[0]));
            if (made.timedOut()) {
                LOGGER.warning("openssl did not finish in time: " + made.output());
                return null;
            }
            if (made.exitCode() != 0) {
                LOGGER.warning("openssl failed (" + made.exitCode() + "): " + made.output());
                return null;
            }

            String pemCert = Files.readString(cert, StandardCharsets.UTF_8);
            String pemKey = Files.readString(key, StandardCharsets.UTF_8);
            // What the panel checks before starting is checked here too: an empty
            // or half-written file must give "not generated", not a startup that fails
            // later with a message about something else.
            if (!pemCert.contains("-----BEGIN CERTIFICATE-----")
                    || !(pemKey.contains("-----BEGIN PRIVATE KEY-----")
                         || pemKey.contains("-----BEGIN RSA PRIVATE KEY-----")
                         || pemKey.contains("-----BEGIN EC PRIVATE KEY-----"))) {
                LOGGER.warning("openssl wrote something that is not a certificate and a key");
                return null;
            }
            return new Pair(pemCert, pemKey);
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("Cannot generate the panel certificate: " + e);
            return null;
        } finally {
            // The private key does not stay on disk in clear text outside the secrets file.
            delete(key);
            delete(cert);
        }
    }

    /** The alternative name: IP or DNS depending on what the name looks like, plus the machine itself. */
    static String san(String host) {
        StringBuilder b = new StringBuilder();
        boolean ip = host.matches("^[0-9.]+$") || host.contains(":");
        b.append(ip ? "IP:" : "DNS:").append(host);
        if (!"localhost".equals(host)) b.append(",DNS:localhost");
        if (!"127.0.0.1".equals(host)) b.append(",IP:127.0.0.1");
        // https://[::1]:2096 from the machine itself, as 127.0.0.1 over IPv4.
        if (!host.equals("::1") && !host.equals("0:0:0:0:0:0:0:1")) b.append(",IP:::1");
        return b.toString();
    }

    private static void delete(Path p) {
        if (p == null) return;
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // It stays a 600 file in a 700 folder: nothing better can be done from here.
        }
    }

    private static void setPermissions(Path p, String perms) {
        try {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms));
        } catch (Exception ignored) {
            // File system without POSIX permissions: what is there stays.
        }
    }
}
