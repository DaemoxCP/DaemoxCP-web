package org.daemoxcp.web.system;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The client certificates others could read, revoked and removed at every start (MYSQL-ACCOUNT-CERTS.md 3.5,
 * 19/12/2026): the folder {@code ssl/client/}, and the certificates marked exposed, once every MySQL account has a
 * certificate of its own and each site its copy ({@link #afterAccountsAtBoot}); Debezium's stores of before at once
 * ({@link #storesAtBoot}).
 *
 * <p>Why after the accounts (20/12/2026): FreeBSD Web Panel's sites connect with client/'s certificate, or with a copy of
 * it or of the SSL page's ones in their own folders. Revoked at the start, as until then, they stopped reaching MySQL
 * until their own certificates came, minutes later in SiteUserGrants' thread: measured on the rehearsal of the real
 * server's move, three minutes without MySQL for every site. Until then client/ stays root's, read as before (MysqlSslDir),
 * and it is revoked and removed at the same start whatever happened to the accounts, so no start leaves it valid.
 *
 * <p>Until 30/11/2026 client/ held a copy of the last certificate made on the SSL page for a MySQL user, with its key,
 * readable by every user of the machine: FreeBSD Web Panel's sites read it from there (most of them, on a real server),
 * so a site taken over held a certificate MySQL took for every account that required only X509. From 30/11/2026 it held
 * the panel's own (CN=daemoxcp-panel) for the SQL import, which now connects with each account's own certificate
 * (MysqlAccountCert): nothing uses client/ any more.
 *
 * <p>Every certificate in it of the CA in use is revoked (the CRL names its serial, so a copy taken before is worth
 * nothing), then the folder is removed, never through a link; so is each certificate marked exposed (MysqlCrl.markExposed:
 * the ones client/ held on 30/11/2026). One that cannot be revoked now stays marked, and is tried again at the next start;
 * one of another CA is refused by MySQL already, and is only removed. A CA's certificate (the copy client/ kept) is never
 * revoked. Without the panel's own CA (its key missing) nothing can be revoked: client/ is left, root's alone
 * (MysqlSslDir), and said.
 *
 * <p>A serial shared with another certificate (until 30/11/2026 serials were five digits from the clock) is revoked all
 * the same: the CRL cannot tell them apart. Debezium's certificate and an account's are then made again by themselves
 * (DebeziumTls.staleCa, MysqlAccountCert.why: "revoked").
 *
 * <p>Debezium's stores of before, in the folder itself ({@link #OLD_STORES}): FreeBSD Web Panel, and this panel until
 * 26/11/2026, made them there rw-r--r--, in a folder every user could cross (rwxr-x--x on the real server, 19/12/2026),
 * with a password written in the source: every user of the machine could take Debezium's key from them. Their
 * certificate is the one beside Debezium's key ({@link #DEBEZIUM_CERT}): both panels make the stores from it, and since
 * 26/11/2026 this one removes these as soon as it has made its own. It is revoked like the others, then the stores go;
 * DebeziumTls makes a new certificate and new stores (its certificate revoked: DebeziumTls.staleCa) and moves the
 * connectors of before to them (DebeziumTls.migrateTls), in the same start when Kafka Connect runs. A certificate made
 * again there after them (a start stopped half way) is revoked all the same: it costs one more, made at once.
 */
public final class MysqlSharedCerts {

    private static final Logger LOGGER = Logger.getLogger(MysqlSharedCerts.class.getName());

    private MysqlSharedCerts() {}

    /** The folder of before, in the folder of MySQL's certificates. */
    public static final String FOLDER = "client";
    /** Debezium's stores of before, in the folder of MySQL's certificates. */
    static final List<String> OLD_STORES = List.of("debezium-keystore.jks", "debezium-truststore.jks", "debezium-client.p12");
    /** Debezium's certificate, beside its key (DebeziumTls.ensureDebeziumJks). */
    static final String DEBEZIUM_CERT = "clients/debezium/debezium-cert.pem";

    private static final Pattern BLOCK = Pattern.compile("-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\\s]{1,16384}?-----END CERTIFICATE-----");

    static Path ssl() { return MysqlSslDir.dir; }

    /** Puts a new CRL in use in the running MySQL (MysqlCrl.applyNow): null when taken, otherwise why not. */
    @FunctionalInterface
    interface CrlApply { String run() throws IOException; }

    /** The running MySQL's; a test's never touches it. */
    static volatile CrlApply crlApply = MysqlCrl::applyNow;

    /** What happened to one certificate: UNMARKED is FAILED with no mark kept either (its file then must stay). */
    enum Outcome { REVOKED, ALREADY, OTHER_CA, FAILED, UNMARKED }

    /** The certificate blocks of a PEM text, each with its parsed certificate; the unreadable ones left out. Pure. */
    static List<Object[]> blocks(String text) {
        List<Object[]> out = new ArrayList<>();
        if (text == null) return out;
        Matcher m = BLOCK.matcher(text);
        while (m.find()) {
            String pem = m.group() + "\n";
            try {
                X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
                out.add(new Object[]{pem, c});
            } catch (Exception e) {
                // not a certificate: nothing to revoke
            }
        }
        return out;
    }

    /**
     * The certificates of one file: none when it is not a regular file (a link is never followed, even when MysqlSslDir
     * has not removed it yet) or is larger than a PEM file.
     */
    static List<Object[]> certificatesOf(Path p) throws IOException {
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || Files.size(p) > org.daemoxcp.web.security.PemTls.MAX_FILE)
            return List.of();
        return blocks(Files.readString(p, StandardCharsets.ISO_8859_1));
    }

    /** A CA's certificate (basic constraints, or signed by itself): never revoked. */
    static boolean isCa(X509Certificate c) {
        return c.getBasicConstraints() >= 0 || c.getSubjectX500Principal().equals(c.getIssuerX500Principal());
    }

    /** Whether the CA in the folder signed it (Java's check of the signature, the issuer's name first). */
    static boolean ofCa(X509Certificate c, X509Certificate ca) {
        if (ca == null || !c.getIssuerX500Principal().equals(ca.getSubjectX500Principal())) return false;
        try {
            c.verify(ca.getPublicKey());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** One certificate revoked when it is of the CA in use and not revoked yet; kept marked when that fails. */
    static Outcome revoke(String pem, X509Certificate c, X509Certificate ca, List<String> said) {
        String who = "CN=" + MysqlCerts.cn(c) + ", serial " + MysqlCerts.serial(c);
        if (!ofCa(c, ca)) {
            said.add(who + " of another CA (MySQL refuses it already)");
            return Outcome.OTHER_CA;
        }
        if (MysqlCrl.revoked().contains(MysqlCerts.serial(c))) {
            said.add(who + " revoked already");
            return Outcome.ALREADY;
        }
        try {
            MysqlCrl.revoke(pem);
            said.add(who + " revoked");
            return Outcome.REVOKED;
        } catch (IOException e) {
            try {
                MysqlCrl.markExposed(pem);
            } catch (IOException e2) {
                said.add(who + " NOT revoked (" + e.getMessage() + ") nor marked (" + e2.getMessage() + "): its file kept");
                return Outcome.UNMARKED;
            }
            said.add(who + " NOT revoked (" + e.getMessage() + "), tried again at the next start");
            return Outcome.FAILED;
        }
    }

    /**
     * client/ and the marks done with: what was done, or null when there was nothing. A text starting with "NOT" when
     * something is left (said why). IOException when the folder of MySQL's certificates could not be made root's first.
     */
    public static synchronized String remove() throws IOException {
        return remove(true);
    }

    /** Debezium's stores of before alone, as {@link #remove()} does them: client/ and the marks left as they are. */
    static synchronized String removeStores() throws IOException {
        return remove(false);
    }

    private static String remove(boolean shared) throws IOException {
        Path client = ssl().resolve(FOLDER);
        List<Path> marked = shared ? MysqlCrl.exposed() : List.of();
        boolean there = shared && Files.exists(client, LinkOption.NOFOLLOW_LINKS);
        List<Path> stores = oldStores();
        if (!there && marked.isEmpty() && stores.isEmpty()) return null;
        List<String> said = new ArrayList<>();
        if (there && (Files.isSymbolicLink(client) || !Files.isDirectory(client, LinkOption.NOFOLLOW_LINKS))) {
            Files.delete(client);   // a link removed as a link, never followed
            said.add("something not a folder in place of " + client + " removed");
            there = false;
        }
        // client/ root's alone before anything else: without the panel's CA, below, it stays so.
        if (there && !MysqlSslDir.secureQuietly(true)) throw new IOException("the folder of MySQL's certificates could not be made root's");
        if (!MysqlCrl.ourCa()) {
            if (!there && stores.isEmpty()) return String.join("; ", said);
            List<String> kept = new ArrayList<>();
            if (there) kept.add(client + " kept, root's alone");
            if (!stores.isEmpty()) kept.add("Debezium's stores of before kept");
            return "NOT done: " + String.join(", ", kept) + ": the CA's key is not the panel's, its certificates cannot be revoked";
        }
        if (!MysqlSslDir.secureQuietly(shared)) throw new IOException("the folder of MySQL's certificates could not be made root's");
        MysqlCrl.prepare();   // OpenSSL's database, where the revocations are written
        // read again: a new CA's database starts without them (its old certificates are no good)
        marked = shared ? MysqlCrl.exposed() : List.of();
        stores = oldStores();   // read again: MysqlSslDir has just made the folder root's, and removed every link in it
        X509Certificate ca = MysqlCerts.read(ssl().resolve("ca-cert.pem"));
        boolean revoked = false, failed = false, keep = false;
        if (!stores.isEmpty()) {
            List<String> debezium = new ArrayList<>();
            boolean keepStores = false;
            for (Object[] b : certificatesOf(ssl().resolve(DEBEZIUM_CERT))) {
                X509Certificate c = (X509Certificate) b[1];
                if (isCa(c)) continue;
                Outcome o = revoke((String) b[0], c, ca, debezium);
                revoked |= o == Outcome.REVOKED;
                failed |= o == Outcome.FAILED || o == Outcome.UNMARKED;
                keepStores |= o == Outcome.UNMARKED;
            }
            if (keepStores) {
                said.add("Debezium's stores of before kept, to be tried again at the next start: " + String.join(", ", debezium));
            } else {
                for (Path p : stores) Files.delete(p);   // a link removed as a link, never followed
                said.add("Debezium's stores of before (every user could read them, their password in the source) removed"
                        + (debezium.isEmpty() ? " (no certificate of Debezium's beside its key)" : ": " + String.join(", ", debezium)));
            }
        }
        if (there) {
            List<String> inFolder = new ArrayList<>();
            List<Path> all;
            try (Stream<Path> s = Files.walk(client)) {   // links are not followed
                all = s.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path p : all) {
                for (Object[] b : certificatesOf(p)) {
                    X509Certificate c = (X509Certificate) b[1];
                    if (isCa(c)) continue;
                    Outcome o = revoke((String) b[0], c, ca, inFolder);
                    revoked |= o == Outcome.REVOKED;
                    failed |= o == Outcome.FAILED || o == Outcome.UNMARKED;
                    keep |= o == Outcome.UNMARKED;
                }
            }
            if (keep) {
                said.add(client + " kept, root's alone, to be tried again at the next start: " + String.join(", ", inFolder));
            } else {
                for (Path p : all) Files.delete(p);
                said.add(client + " removed" + (inFolder.isEmpty() ? " (no certificate in it)" : ": " + String.join(", ", inFolder)));
            }
        }
        List<String> fromMarks = new ArrayList<>();
        for (Path mark : marked) {
            // Gone already: the same certificate was in client/, and its revocation removed its mark.
            if (!Files.isRegularFile(mark, LinkOption.NOFOLLOW_LINKS)) continue;
            List<Object[]> bs = certificatesOf(mark);
            Outcome o = bs.isEmpty() ? Outcome.OTHER_CA : revoke((String) bs.get(0)[0], (X509Certificate) bs.get(0)[1], ca, fromMarks);
            revoked |= o == Outcome.REVOKED;
            failed |= o == Outcome.FAILED || o == Outcome.UNMARKED;
            if (o != Outcome.FAILED && o != Outcome.UNMARKED) Files.deleteIfExists(mark);   // MysqlCrl.revoke removes it when it revokes
        }
        if (!fromMarks.isEmpty()) said.add("marked exposed before: " + String.join(", ", fromMarks));
        if (revoked) {
            String why;
            try {
                why = crlApply.run();
            } catch (IOException e) {
                why = e.getMessage();
            }
            if (why != null) said.add("MySQL reads the new CRL at its next start (" + why + ")");
        }
        String text = String.join("; ", said);
        return failed ? "NOT all revoked: " + text : text;
    }

    /** Debezium's stores of before that are there, a link or anything else in their place included. */
    static List<Path> oldStores() {
        List<Path> out = new ArrayList<>();
        for (String n : OLD_STORES) {
            Path p = ssl().resolve(n);
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) out.add(p);
        }
        return out;
    }

    /**
     * At every start (RootPartStart.bootRepairs), after MysqlServerCertMove and before MysqlCrl, as root: Debezium's stores
     * of before (DebeziumTls makes new ones later at the same start, its certificate revoked). Silent when nothing.
     */
    public static void storesAtBoot() {
        said(() -> removeStores());
    }

    /**
     * At every start, at the end of SiteUserGrants' thread, once MySQL's accounts have their own certificates and each
     * site its copy (MysqlAccounts.atBoot), and whatever happened there: the SSL page's certificates of before
     * (MysqlOldClientCerts), then client/ and the marks. As root. Silent when nothing.
     */
    public static void afterAccountsAtBoot() {
        MysqlOldClientCerts.retireAtBoot();
        said(MysqlSharedCerts::remove);
    }

    private interface Step {
        String run() throws IOException;
    }

    private static void said(Step step) {
        try {
            String r = step.run();
            if (r == null || r.isEmpty()) return;
            if (r.startsWith("NOT")) LOGGER.warning("[MysqlSharedCerts] " + r);
            else LOGGER.info("[MysqlSharedCerts] DONE: " + r);
        } catch (Throwable t) {
            LOGGER.warning("[MysqlSharedCerts] NOT done at this start: " + t.getMessage());
        }
    }
}
