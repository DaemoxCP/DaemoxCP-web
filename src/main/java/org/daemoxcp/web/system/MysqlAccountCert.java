package org.daemoxcp.web.system;

import org.daemoxcp.web.util.DiskCopy;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * Each MySQL account's own client certificate, in {@code ssl/accounts/<user>/} (MYSQL-ACCOUNT-CERTS.md, 19/12/2026).
 *
 * <p>MySQL binds the account to it ({@code REQUIRE SUBJECT ... AND ISSUER}, {@link MysqlAccountRequire}): another
 * certificate of the same CA, the panel's own or another site's, is refused (measured on the VM, MySQL 8.4.13: 1045).
 * Its subject is {@code /CN=<user>/OU=account/O=Panel/C=IT}: the {@code OU} keeps it apart from the panel's own
 * ({@code /CN=daemoxcp-panel/O=Panel/C=IT}) and from Debezium's ({@code /CN=debezium/O=Panel/C=IT}) by construction, an
 * account named {@code debezium} included.
 *
 * <p>One folder per account, root:daemoxcp_work rwxr-x--- (MysqlSslDir.secure), with:
 * <ul>
 *   <li>{@code client.pem}: the certificate and its key in one file, rw-r-----: one rename replaces both, so a client
 *       never reads a key and a certificate that do not match (measured: mysqli, PDO and the mysql client take one file as
 *       both); the work part reads it for the SQL import, and already holds MySQL's root password (PanelSecrets.FOR_WORK),
 *       so it gains nothing;</li>
 *   <li>{@code ca.pem}: the CA that checks MySQL's server certificate, a copy of the one in the folder;</li>
 *   <li>{@code for}: what the certificate was made for, "outside" or "site &lt;name&gt;": an account given to a site,
 *       or moved to another or to none, gets a new certificate, since the old key is in the other site's folder.</li>
 * </ul>
 * The key is ECDSA P-256: measured on the VM (19/12/2026), 200 connections from a site's PHP in its jail took 5.85 ms
 * each with it, 10.21 ms with RSA 4096; mysqli and PDO take it. Signed by root alone (the CA's key never leaves root),
 * only with the panel's own CA (MysqlCrl.ourCa).
 *
 * <p>This copy never leaves the machine: one year, made again by the panel when less than 60 days remain, whatever the
 * account is for. The certificate replaced is revoked once the new one is in place (MysqlCrl), and so is the one of an
 * account the panel forgets.
 *
 * <p>A client outside gets a certificate of its own, of the same subject ({@link #outside}, the SSL page,
 * MYSQL-ACCOUNT-CERTS.md 3.7): two years, its key made in root's own folder, given once in a ZIP and never kept, so a
 * copy of the panel's files or of its database holds no key of a client outside, and revoking one leaves the site's.
 */
public final class MysqlAccountCert {

    private static final Logger LOGGER = Logger.getLogger(MysqlAccountCert.class.getName());

    private MysqlAccountCert() {}

    /** The folder of the accounts' certificates, in the folder of MySQL's certificates. */
    public static final String FOLDER = "accounts";
    /** The certificate and its key; the CA's copy; what it was made for. */
    public static final String CLIENT = "client.pem", CA = "ca.pem", FOR = "for";
    static final Duration OPENSSL = Duration.ofSeconds(60);

    /** The panel's copy: how long it lives, and how long before its end the panel makes it again. */
    static final int DAYS = 365;
    static final Duration RENEW_BEFORE = Duration.ofDays(60);
    /** A certificate for a client outside (the SSL page): two years, made again only by hand. */
    public static final int OUTSIDE_DAYS = 730;

    static Path ssl() { return MysqlSslDir.dir; }
    public static Path dir() { return ssl().resolve(FOLDER); }

    /** Puts a new CRL in use in the running MySQL (MysqlCrl.applyNow): null when taken, otherwise why not. */
    @FunctionalInterface
    interface CrlApply { String run() throws IOException; }

    /** The client certificates the SSL page saved, {username, certificate} each, null when not read; a test's own. */
    static volatile java.util.function.Supplier<List<String[]>> saved =
            () -> org.daemoxcp.web.Main.dbManager == null ? null : org.daemoxcp.web.Main.dbManager.clientCertPems();

    /** The running MySQL's; a test's never touches it. */
    static volatile CrlApply crlApply = MysqlCrl::applyNow;

    /** An account's folder; IllegalArgumentException for a name the panel never gives. */
    public static Path of(String user) {
        if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user)) throw new IllegalArgumentException("not a MySQL user's name");
        return dir().resolve(user);
    }

    /** The file a client gives as its certificate and as its key. */
    public static Path client(String user) { return of(user).resolve(CLIENT); }

    /** The file a client checks MySQL's server certificate with. */
    public static Path ca(String user) { return of(user).resolve(CA); }

    /** The subject of an account's certificate, as MySQL compares it. Pure. */
    public static String subject(String user) {
        if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user)) throw new IllegalArgumentException("not a MySQL user's name");
        return "/CN=" + user + "/OU=account/O=Panel/C=IT";
    }

    /** What the marker says for a use: "outside", or "site &lt;name&gt;". Pure. */
    static String marker(String site) {
        return site == null ? "outside" : "site " + site;
    }

    /** The subject of the CA in the folder as MySQL compares it (OpenSSL's one-line form); null when it cannot be read or quoted. */
    public static String caSubject() {
        Shell.Result r = Shell.run(OPENSSL, "/usr/bin/openssl", "x509", "-noout", "-subject", "-nameopt", "compat", "-in",
                ssl().resolve("ca-cert.pem").toString());
        if (!r.success()) return null;
        String s = r.outputTrim().replaceFirst("^subject=\\s*", "");
        return MysqlAccountRequire.NAME.matcher(s).matches() ? s : null;
    }

    /**
     * The certificate in an account's file, read without following a link; null if there is none. Its own block only:
     * Java's reader refuses the key block that follows it in the same file (measured: every certificate read as none).
     */
    static X509Certificate certificate(Path file) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > org.daemoxcp.web.security.PemTls.MAX_FILE) return null;
            String block = certificateBlock(Files.readString(file, StandardCharsets.UTF_8));
            if (block == null) return null;
            List<X509Certificate> all = org.daemoxcp.web.security.PemTls.certificates(block);
            return all.isEmpty() ? null : all.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    /** The certificate's own PEM block of an account's file (without its key), for a revocation; null without one. Pure. */
    static String certificateBlock(String text) {
        if (text == null) return null;
        int b = text.indexOf("-----BEGIN CERTIFICATE-----"), e = text.indexOf("-----END CERTIFICATE-----");
        if (b < 0 || e < b) return null;
        return text.substring(b, e + "-----END CERTIFICATE-----".length()) + "\n";
    }

    /** Whether the certificate is signed by the CA in the folder (Java's check of the signature, the issuer's name first). */
    static boolean signedByCa(X509Certificate c) {
        X509Certificate ca = certificate(ssl().resolve("ca-cert.pem"));
        if (c == null || ca == null || !c.getIssuerX500Principal().equals(ca.getSubjectX500Principal())) return false;
        try {
            c.verify(ca.getPublicKey());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** The one-line subject of a certificate file, as OpenSSL (and MySQL) print it; null if unreadable. */
    static String subjectOf(Path file) {
        Shell.Result r = Shell.run(OPENSSL, "/usr/bin/openssl", "x509", "-noout", "-subject", "-nameopt", "compat", "-in", file.toString());
        return r.success() ? r.outputTrim().replaceFirst("^subject=\\s*", "") : null;
    }

    /** Why the account needs a new certificate for this site (null: from outside), or null when the one there is good. */
    static String why(String user, String site) throws IOException {
        Path folder = of(user), file = folder.resolve(CLIENT);
        X509Certificate c = certificate(file);
        if (c == null) return "none";
        if (!subject(user).equals(subjectOf(file))) return "not its subject";
        if (!signedByCa(c)) return "not signed by the CA in " + ssl();
        if (MysqlCrl.revoked().contains(MysqlCerts.serial(c))) return "revoked";
        if (c.getNotAfter().toInstant().isBefore(Instant.now().plus(RENEW_BEFORE))) return "less than 60 days left";
        Shell.Result kc = Shell.run(OPENSSL, "/usr/bin/openssl", "x509", "-noout", "-pubkey", "-in", file.toString());
        Shell.Result kk = Shell.run(OPENSSL, "/usr/bin/openssl", "pkey", "-pubout", "-in", file.toString());
        if (!kc.success() || !kk.success() || kc.outputTrim().isEmpty() || !kc.outputTrim().equals(kk.outputTrim())) return "its key is not its own";
        Path mark = folder.resolve(FOR);
        String made = Files.isRegularFile(mark, LinkOption.NOFOLLOW_LINKS) ? Files.readString(mark, StandardCharsets.UTF_8).trim() : "";
        if (!marker(site).equals(made)) return "made for " + (made.isEmpty() ? "nothing said" : made);
        return null;
    }

    /**
     * The account's certificate good for this site (null: from outside): made when missing or not good, the CA's copy put
     * right. What was done, or null when nothing changed. IOException when it could not be made, the folder then left as it
     * was; IllegalStateException without the panel's own CA (it signs nothing then).
     */
    public static synchronized String ensure(String user, String site) throws IOException {
        if (site != null && !org.daemoxcp.web.security.SafeNames.site(site)) throw new IllegalArgumentException("not a site's name");
        if (!MysqlCrl.ourCa()) throw new IllegalStateException("the CA is not the panel's: it signs no certificate");
        if (!MysqlSslDir.secureQuietly()) throw new IOException("the folder of MySQL's certificates could not be made root's");
        MysqlCrl.prepare();   // OpenSSL's database folder, where the certificate is made
        Path folder = of(user);
        String why = why(user, site);
        if (why == null) {
            Path copy = folder.resolve(CA);
            if (Files.isRegularFile(copy, LinkOption.NOFOLLOW_LINKS) && Files.mismatch(copy, ssl().resolve("ca-cert.pem")) == -1) return null;
            copyCa(folder);
            MysqlSslDir.secureQuietly();
            return user + ": the CA's copy made the CA's again";
        }
        made(dir());
        made(folder);
        Path oldFile = folder.resolve(CLIENT);
        String old = Files.isRegularFile(oldFile, LinkOption.NOFOLLOW_LINKS) ? certificateBlock(Files.readString(oldFile, StandardCharsets.UTF_8)) : null;
        // Made in OpenSSL's database folder (root's alone), then moved in: the account's folder never holds half a file.
        Path work = MysqlCrl.db();
        Path key = work.resolve("account-key.new"), req = work.resolve("account-req.new"), cert = work.resolve("account-cert.new"),
                ext = work.resolve("account-ext.new"), both = work.resolve("account-client.new"), mark = work.resolve("account-for.new");
        try {
            sign(user, DAYS, key, req, cert, ext);
            MysqlCrl.write(both, Files.readString(cert, StandardCharsets.UTF_8) + Files.readString(key, StandardCharsets.UTF_8));
            MysqlCrl.write(mark, marker(site) + "\n");
            copyCa(folder);
            // The certificate first, what it is for after: stopped in between, the next start makes another one.
            Files.move(both, oldFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Files.move(mark, folder.resolve(FOR), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            for (Path p : List.of(key, req, cert, ext, both, mark)) Files.deleteIfExists(p);
        }
        MysqlSslDir.secureQuietly();
        // The one replaced can no longer log in: revoked once the new one is in place. One of another CA is no good anyway.
        String revoked = old == null ? "" : revokeQuietly(user, old);
        return user + ": its own client certificate made (" + why + ", " + marker(site) + ")" + revoked;
    }

    /**
     * A key (ECDSA P-256) and a certificate of the account's subject for {@code days}, signed by the CA in the folder: a
     * client's alone (CA:FALSE, clientAuth), a 128-bit serial. The four files are the caller's to remove.
     */
    private static void sign(String user, int days, Path key, Path req, Path cert, Path ext) throws IOException {
        MysqlCrl.write(ext, "basicConstraints = critical, CA:FALSE\nkeyUsage = critical, digitalSignature\nextendedKeyUsage = clientAuth\n");
        String[][] cmds = {
            {"/usr/bin/openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", key.toString()},
            {"/usr/bin/openssl", "req", "-new", "-key", key.toString(), "-out", req.toString(), "-subj", subject(user)},
            {"/usr/bin/openssl", "x509", "-req", "-in", req.toString(), "-days", String.valueOf(days),
                "-CA", ssl().resolve("ca-cert.pem").toString(), "-CAkey", ssl().resolve("ca-key.pem").toString(),
                "-set_serial", MysqlCerts.newSerial(), "-extfile", ext.toString(), "-out", cert.toString()}
        };
        for (String[] cmd : cmds) {
            Shell.Result r = Shell.run(OPENSSL, cmd);
            if (!r.success()) throw new IOException("openssl " + cmd[1] + ": " + MysqlCrl.firstLine(r.outputTrim()));
        }
    }

    /** A certificate for a client outside: its PEM, its key's, the CA's, and the certificate read. */
    public record Outside(String certPem, String keyPem, String caPem, X509Certificate certificate) {}

    /**
     * A certificate for a client outside (the SSL page, MYSQL-ACCOUNT-CERTS.md 3.7): the account's subject, so MySQL takes
     * it as the account's, for two years. Made in OpenSSL's database folder (root's alone) and read back; its key is in
     * no file once this returns, and the panel keeps no copy: the caller gives it once. IllegalArgumentException for an
     * account the panel did not make (no folder here), IllegalStateException without the panel's own CA, IOException
     * when it could not be made.
     */
    public static synchronized Outside outside(String user) throws IOException {
        return outside(user, false);
    }

    /**
     * The same, for one of the panel's accounts ({@code bound} false: its folder must be there) or for an account made by
     * hand that is bound ({@code bound} true, MysqlBoundAccounts: no folder, the panel keeps nothing of it).
     */
    public static synchronized Outside outside(String user, boolean bound) throws IOException {
        if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user)) throw new IllegalArgumentException("not an account's name");
        if (!bound && !Files.isDirectory(of(user), LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("not an account of the panel");
        if (!MysqlCrl.ourCa()) throw new IllegalStateException("the CA is not the panel's: it signs no certificate");
        if (!MysqlSslDir.secureQuietly()) throw new IOException("the folder of MySQL's certificates could not be made root's");
        MysqlCrl.prepare();
        Path work = MysqlCrl.db();
        Path key = work.resolve("outside-key.new"), req = work.resolve("outside-req.new"), cert = work.resolve("outside-cert.new"),
                ext = work.resolve("outside-ext.new");
        try {
            sign(user, OUTSIDE_DAYS, key, req, cert, ext);
            String certPem = Files.readString(cert, StandardCharsets.UTF_8);
            X509Certificate c = certificate(cert);
            if (c == null) throw new IOException("the certificate made could not be read");
            return new Outside(certPem, Files.readString(key, StandardCharsets.UTF_8),
                    Files.readString(ssl().resolve("ca-cert.pem"), StandardCharsets.UTF_8), c);
        } finally {
            for (Path p : List.of(key, req, cert, ext)) Files.deleteIfExists(p);
        }
    }

    /** The CA's copy into the account's folder, written aside then moved in. */
    private static void copyCa(Path folder) throws IOException {
        Path tmp = MysqlCrl.db().resolve("account-ca.new");
        try {
            DiskCopy.copy(ssl().resolve("ca-cert.pem"), tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, folder.resolve(CA), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** A folder made root's when missing; IOException when a link stands there. */
    private static void made(Path folder) throws IOException {
        if (Files.isSymbolicLink(folder)) throw new IOException(folder + " is a link");
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(folder);
    }

    /** Revokes a replaced certificate and has MySQL read the CRL again; what to add to the log line. */
    private static String revokeQuietly(String user, String certPem) {
        X509Certificate c;
        try {
            List<X509Certificate> all = org.daemoxcp.web.security.PemTls.certificates(certPem);
            c = all.isEmpty() ? null : all.get(0);
        } catch (Exception e) {
            c = null;
        }
        if (c == null || !signedByCa(c) || MysqlCrl.revoked().contains(MysqlCerts.serial(c))) return "";
        try {
            MysqlCrl.revoke(certPem);
            String why = crlApply.run();
            return why == null ? "; the one before revoked" : "; the one before revoked, MySQL reads it at its next start (" + why + ")";
        } catch (IOException e) {
            LOGGER.warning("[MysqlAccountCert] " + user + ": the certificate replaced NOT revoked: " + e.getMessage());
            return "; the one before NOT revoked";
        }
    }

    /**
     * An account the panel no longer has: its certificate revoked, its folder removed. What was done, or null when there
     * was nothing. Never through a link.
     */
    public static synchronized String forget(String user) throws IOException {
        Path folder = of(user);
        if (Files.isSymbolicLink(folder)) {
            Files.delete(folder);
            return user + ": a link in place of its folder removed";
        }
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return null;
        Path file = folder.resolve(CLIENT);
        String pem = Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? certificateBlock(Files.readString(file, StandardCharsets.UTF_8)) : null;
        String revoked = pem == null || !MysqlCrl.ourCa() ? "" : revokeQuietly(user, pem);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(folder)) {
            for (Path p : ds) Files.delete(p);   // a link is removed as a link, never followed
        }
        Files.delete(folder);
        return user + ": its client certificate removed" + revoked;
    }

    /**
     * The certificates for outside (the SSL page's, MYSQL-ACCOUNT-CERTS.md 3.7) of the accounts the panel no longer has,
     * revoked: they carry the account's subject, so an account made again with its name would take them. One account's
     * stays while the panel has it, even when the account no longer wants a certificate of its own: it is still its own.
     * Only the saved ones can be found (a certificate made but not saved was said so when made). What was done, or null
     * when nothing; starting with "NOT" when one could not be revoked or the list not read.
     */
    public static synchronized String revokeOutside(java.util.function.Predicate<String> gone) {
        List<String[]> rows = saved.get();
        if (rows == null) return "NOT read: the SSL page's saved certificates; those of the accounts gone are revoked at the next change";
        List<String> done = new ArrayList<>(), failed = new ArrayList<>();
        for (String[] row : rows) {
            String user = row[0];
            if (user == null || !org.daemoxcp.web.security.SafeNames.mysqlUser(user) || !gone.test(user)) continue;
            X509Certificate c;
            try {
                List<X509Certificate> all = org.daemoxcp.web.security.PemTls.certificates(row[1] == null ? "" : row[1]);
                c = all.isEmpty() ? null : all.get(0);
            } catch (Exception e) {
                c = null;
            }
            // An account's own subject alone: the SSL page's certificates of before (no OU) are MysqlOldClientCerts'.
            if (c == null || !c.getSubjectX500Principal().equals(new javax.security.auth.x500.X500Principal("C=IT,O=Panel,OU=account,CN=" + user))) continue;
            // Of another CA, or ended: MySQL refuses it already.
            if (!signedByCa(c) || c.getNotAfter().before(new java.util.Date())) continue;
            String serial = MysqlCerts.serial(c);
            if (MysqlCrl.revoked().contains(serial)) continue;   // read again each time: one revoked above is not again
            try {
                // Refused when the CA's key is not the panel's (a CRL signed with another key would not be taken).
                MysqlCrl.revoke(row[1]);
                done.add(user + " serial " + serial);
            } catch (IOException e) {
                failed.add(user + " serial " + serial + " (" + e.getMessage() + ")");
            }
        }
        if (done.isEmpty() && failed.isEmpty()) return null;
        String applied = "";
        if (!done.isEmpty()) {
            try {
                String why = crlApply.run();
                if (why != null) applied = "; MySQL reads them at its next start (" + why + ")";
            } catch (IOException e) {
                applied = "; MySQL reads them at its next start (" + e.getMessage() + ")";
            }
        }
        String said = done.isEmpty() ? "" : "the certificates for outside of the accounts gone revoked: " + String.join(", ", done) + applied;
        if (failed.isEmpty()) return said;
        return "NOT revoked: the certificates for outside of the accounts gone " + String.join(", ", failed) + (said.isEmpty() ? "" : "; " + said);
    }

    /** The accounts that have a folder here. */
    public static List<String> stored() {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(dir(), LinkOption.NOFOLLOW_LINKS)) return out;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir())) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                if (org.daemoxcp.web.security.SafeNames.mysqlUser(n)) out.add(n);
            }
        } catch (IOException e) {
            LOGGER.warning("[MysqlAccountCert] " + dir() + " could not be listed: " + e.getMessage());
        }
        out.sort(String::compareTo);
        return out;
    }
}
