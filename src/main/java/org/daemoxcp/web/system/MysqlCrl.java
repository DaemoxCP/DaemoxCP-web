package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.logging.Logger;

/**
 * One MySQL client certificate revoked without touching the others (30/11/2026, the owner's "yes, go ahead").
 *
 * <p>MySQL's users that need a client certificate are REQUIRE X509: any certificate signed by the panel's CA passes. With
 * no list of revoked certificates the only way to make a key that got out useless was a new CA, and every certificate
 * again. MySQL reads a certificate revocation list (ssl_crl); the panel keeps it, signed by its CA, in
 * {@code ssl/ca-crl.pem}, with OpenSSL's own database of what it revoked in {@code ssl/crl/} (root's alone).
 *
 * <p>Measured on the VM with MySQL 8.4.13 and OpenSSL 3.5 (30/11/2026), and what follows from it:
 * <ul>
 * <li>a CRL revoking a certificate: that one refused, the others in; an empty CRL: everyone in;</li>
 * <li>ALTER INSTANCE RELOAD TLS with a CRL that is missing, of another CA, or expired fails and keeps the TLS it had, but
 *     the variable keeps the bad value; "" is not "none" (it fails too): DEFAULT is;</li>
 * <li>at a restart a missing CRL turns TLS off (the panel's own root connection then fails: "Authentication requires
 *     secure connection"), and an expired one is taken and would refuse every client certificate.</li>
 * </ul>
 * So: the configuration names the CRL only once the file is there and checked (signed by the CA, valid more than a year);
 * it is valid twenty years, as the panel's certificates, and made again at every start when less than a year is left;
 * a new one is written aside, checked, then moved in place; the running server takes it with SET GLOBAL ssl_crl and
 * ALTER INSTANCE RELOAD TLS, and goes back to DEFAULT (and the configuration without the line) if that fails. Only with
 * the panel's own CA, whose key is there: an imported CA's certificates are revoked by its owner, and there is no CRL.
 */
public final class MysqlCrl {

    private static final Logger LOGGER = Logger.getLogger(MysqlCrl.class.getName());

    private MysqlCrl() {}

    /** The CRL mysqld reads, in the folder of the certificates. */
    static final String FILE = "ca-crl.pem";
    /** OpenSSL's database of the revoked certificates, root's alone. */
    static final String DB = "crl";
    /** As the panel's own certificates (MysqlTlsFiles.CERT_VALIDITY_DAYS). */
    static final int DAYS = 7300;
    /** Made again when less than this is left. */
    static final Duration RENEW_BEFORE = Duration.ofDays(365);
    static final Duration OPENSSL = Duration.ofSeconds(60);

    /** Where MySQL's TLS configuration may be, as the SSL page writes it (the first folder that exists). */
    public static final List<String> CONF_PATHS = List.of(
            "/usr/local/etc/mysql/conf.d/panel-ssl.cnf", "/etc/mysql/conf.d/panel-ssl.cnf",
            "/etc/my.cnf.d/panel-ssl.cnf", "/usr/local/etc/mysql/my.cnf.d/panel-ssl.cnf");

    static Path ssl() { return MysqlSslDir.dir; }

    /** The line that names the list, in the panel's file of MySQL's TLS. */
    static HandEdits.Place place(Path conf) {
        return HandEdits.Place.change("mysql-crl", conf, text -> text == null ? null : withCrl(text, ourCa() && regular(crlFile()) ? crlFile() : null), MysqlCrl::ensureAtBoot).since(Redrawn.BEFORE);
    }

    public static Path crlFile() { return ssl().resolve(FILE); }
    static Path db() { return ssl().resolve(DB); }

    static boolean regular(Path p) { return Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS); }

    /** True when the CA in the folder is the panel's: its key is there, and is the key of its certificate. */
    public static boolean ourCa() {
        Path cert = ssl().resolve("ca-cert.pem"), key = ssl().resolve("ca-key.pem");
        if (!regular(cert) || !regular(key)) return false;
        Shell.Result c = Shell.run(OPENSSL, "/usr/bin/openssl", "x509", "-noout", "-pubkey", "-in", cert.toString());
        Shell.Result k = Shell.run(OPENSSL, "/usr/bin/openssl", "pkey", "-pubout", "-in", key.toString());
        return c.success() && k.success() && !c.outputTrim().isEmpty() && c.outputTrim().equals(k.outputTrim());
    }

    /** The CA certificate's SHA-256, to tell when it changed. */
    static String caFingerprint() throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(ssl().resolve("ca-cert.pem"))));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    /** OpenSSL's configuration for the database: only what -gencrl and -revoke need. */
    static String config(Path db) {
        return "[ ca ]\ndefault_ca = panel\n[ panel ]\ndatabase = " + db.resolve("index.txt") + "\ncrlnumber = " + db.resolve("crlnumber")
                + "\ndefault_md = sha256\ndefault_crl_days = " + DAYS + "\nunique_subject = no\n";
    }

    /**
     * The CRL right for the CA in the folder: a new database when the CA changed (its old certificates are no good with
     * the new one anyway), the CRL made again when it is missing, not signed by the CA, or near its end. The CRL's path,
     * or null when the CA is not the panel's (no CRL then).
     */
    public static synchronized Path prepare() throws IOException {
        if (!ourCa()) return null;
        Path db = db();
        if (Files.isSymbolicLink(db)) throw new IOException(db + " is a link");
        if (!Files.isDirectory(db, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(db);
        Files.setPosixFilePermissions(db, PosixFilePermissions.fromString("rwx------"));
        String fp = caFingerprint();
        Path fpFile = db.resolve("ca.sha256");
        boolean newCa = !regular(fpFile) || !Files.readString(fpFile).trim().equals(fp);
        if (newCa) {
            for (String old : List.of("index.txt", "index.txt.attr", "index.txt.old", "index.txt.attr.old", "crlnumber.old"))
                Files.deleteIfExists(db.resolve(old));
            try (var exposed = Files.list(db)) {
                for (Path p : exposed.filter(x -> x.getFileName().toString().startsWith("exposed-")).toList()) Files.delete(p);
            }
            write(db.resolve("index.txt"), "");
            write(db.resolve("crlnumber"), "1000\n");
            write(fpFile, fp + "\n");
        }
        write(db.resolve("panel.cnf"), config(db));
        if (newCa || !valid(crlFile())) generate();
        return crlFile();
    }

    /** A root's file, rw-------, written whole. */
    static void write(Path p, String text) throws IOException {
        if (Files.isSymbolicLink(p)) Files.delete(p);
        AtomicReplace.textIfOther(p, text, "rw-------", null);
    }

    /** True if the CRL is there, signed by the CA, and valid for more than RENEW_BEFORE. */
    static boolean valid(Path crl) {
        if (!regular(crl)) return false;
        Shell.Result v = Shell.run(OPENSSL, "/usr/bin/openssl", "crl", "-in", crl.toString(), "-CAfile", ssl().resolve("ca-cert.pem").toString(), "-noout");
        if (!v.success() || !v.output().contains("verify OK")) return false;
        ZonedDateTime next = nextUpdate(Shell.run(OPENSSL, "/usr/bin/openssl", "crl", "-in", crl.toString(), "-noout", "-nextupdate").outputTrim());
        return next != null && next.isAfter(ZonedDateTime.now(ZoneOffset.UTC).plus(RENEW_BEFORE));
    }

    /** "nextUpdate=Nov 25 12:59:25 2046 GMT" as a date; null if it is not one. Pure. */
    static ZonedDateTime nextUpdate(String line) {
        if (line == null || !line.startsWith("nextUpdate=")) return null;
        String d = line.substring("nextUpdate=".length()).trim().replaceAll("\\s+", " ");
        try {
            return ZonedDateTime.parse(d, DateTimeFormatter.ofPattern("MMM d HH:mm:ss yyyy z", Locale.ENGLISH));
        } catch (Exception e) {
            return null;
        }
    }

    /** A new CRL from the database: written aside, checked, then moved in place, root:mysql 0644 (mysqld reads it). */
    static void generate() throws IOException {
        Path db = db(), tmp = db.resolve(FILE + ".new");
        Files.deleteIfExists(tmp);
        Shell.Result r = Shell.run(OPENSSL, "/usr/bin/openssl", "ca", "-batch", "-config", db.resolve("panel.cnf").toString(), "-gencrl",
                "-keyfile", ssl().resolve("ca-key.pem").toString(), "-cert", ssl().resolve("ca-cert.pem").toString(), "-out", tmp.toString());
        if (!r.success() || !valid(tmp)) {
            Files.deleteIfExists(tmp);
            throw new IOException("openssl ca -gencrl did not make a valid CRL: " + firstLine(r.outputTrim()));
        }
        var lookup = tmp.getFileSystem().getUserPrincipalLookupService();
        PosixFileAttributeView view = Files.getFileAttributeView(tmp, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        view.setOwner(lookup.lookupPrincipalByName("root"));
        view.setGroup(lookup.lookupPrincipalByGroupName(MysqlSslDir.MYSQL));
        Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-r--r--"));
        Files.move(tmp, crlFile(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }

    /**
     * Revokes a certificate of the panel's CA, then a new CRL. IOException when the CA is not the panel's, or the
     * certificate is not one of its. Revoking one already revoked is not an error.
     */
    public static synchronized void revoke(String certPem) throws IOException {
        if (prepare() == null) throw new IOException("the CA is not the panel's: its certificates are revoked by its owner");
        Path tmp = db().resolve("revoke.pem");
        write(tmp, certPem == null ? "" : certPem);
        try {
            Shell.Result ours = Shell.run(OPENSSL, "/usr/bin/openssl", "verify", "-CAfile", ssl().resolve("ca-cert.pem").toString(), tmp.toString());
            if (!ours.success()) throw new IOException("not a certificate of the panel's CA");
            Shell.Result r = Shell.run(OPENSSL, "/usr/bin/openssl", "ca", "-batch", "-config", db().resolve("panel.cnf").toString(), "-revoke",
                    tmp.toString(), "-keyfile", ssl().resolve("ca-key.pem").toString(), "-cert", ssl().resolve("ca-cert.pem").toString());
            if (!r.success() && !r.output().contains("Already revoked")) throw new IOException("openssl ca -revoke: " + firstLine(r.outputTrim()));
            String serial = serialOf(tmp);
            if (serial != null) Files.deleteIfExists(db().resolve("exposed-" + serial + ".pem"));
        } finally {
            Files.deleteIfExists(tmp);
        }
        generate();
    }

    /** A certificate file's serial, upper-case hex without leading zeros; null if it cannot be read. */
    public static String serialOf(Path cert) {
        Shell.Result r = Shell.run(OPENSSL, "/usr/bin/openssl", "x509", "-noout", "-serial", "-in", cert.toString());
        return r.success() ? normal(r.outputTrim().replaceFirst("^serial=", "")) : null;
    }

    /** A serial as OpenSSL's database writes it, upper-case hex without leading zeros. Pure. */
    public static String normal(String serial) {
        if (serial == null) return null;
        String s = serial.trim().toUpperCase(Locale.ROOT).replace(":", "");
        if (!s.matches("[0-9A-F]{1,64}")) return null;
        s = s.replaceFirst("^0+(?=.)", "");
        return s;
    }

    /** The serials revoked, from OpenSSL's database ("R" lines); empty without one. */
    public static Set<String> revoked() {
        Set<String> out = new TreeSet<>();
        Path index = db().resolve("index.txt");
        if (!regular(index)) return out;
        try {
            for (String l : FileText.lines(index)) {
                String[] f = l.split("\t");
                if (f.length >= 4 && f[0].equals("R")) {
                    String s = normal(f[3]);
                    if (s != null) out.add(s);
                }
            }
        } catch (IOException e) {
            LOGGER.warning("[MysqlCrl] " + index + " could not be read: " + e.getMessage());
        }
        return out;
    }

    /**
     * A certificate whose key others could read (the panel's client/ until 30/11/2026, the panel's database until
     * 19/12/2026), kept until it is revoked: MysqlSharedCerts revokes it at the next start. Nothing when the CA is not the
     * panel's.
     */
    public static synchronized void markExposed(String certPem) throws IOException {
        if (prepare() == null || certPem == null || certPem.isBlank()) return;
        Path tmp = db().resolve("exposed.tmp");
        write(tmp, certPem);
        try {
            String serial = serialOf(tmp);
            if (serial == null || revoked().contains(serial)) return;
            Files.move(tmp, db().resolve("exposed-" + serial + ".pem"), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** The certificates marked exposed and not revoked yet, as their PEM files. */
    public static List<Path> exposed() {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(db(), LinkOption.NOFOLLOW_LINKS)) return out;
        try (var s = Files.list(db())) {
            for (Path p : s.sorted().toList())
                if (p.getFileName().toString().startsWith("exposed-") && regular(p)) out.add(p);
        } catch (IOException e) {
            LOGGER.warning("[MysqlCrl] " + db() + " could not be listed: " + e.getMessage());
        }
        return out;
    }

    /**
     * MySQL's TLS configuration with the CRL's line in its [mysqld] section (after ssl-key, or after the section's name),
     * or without any ssl-crl line when crl is null. Without a [mysqld] section it is left as it is. Pure.
     */
    public static String withCrl(String conf, Path crl) {
        List<String> lines = new ArrayList<>();
        for (String l : conf.split("\n", -1))
            if (!l.strip().matches("ssl[-_]crl\\s*=.*")) lines.add(l);
        if (crl != null) {
            int header = -1, key = -1;
            String section = "";
            for (int i = 0; i < lines.size(); i++) {
                String l = lines.get(i).strip();
                if (l.startsWith("[")) section = l;
                if (l.equals("[mysqld]") && header < 0) header = i;
                if (section.equals("[mysqld]") && l.matches("ssl[-_]key\\s*=.*")) key = i;
            }
            int at = key >= 0 ? key : header;
            if (at < 0) return conf;   // not MySQL's server section: left as it is
            lines.add(at + 1, "ssl-crl=" + crl);
        }
        return String.join("\n", lines);
    }

    /** The panel's TLS configuration file for MySQL, if it wrote one. */
    public static Path conf() {
        for (String c : CONF_PATHS) {
            Path p = Path.of(c);
            if (regular(p)) return p;
        }
        return null;
    }

    /** The running server: ssl_crl to the file (DEFAULT when null) and RELOAD TLS; on failure DEFAULT again. */
    static boolean apply(Path crl) {
        if (!PackageServices.runsOrStarts("mysql-server")) return true;   // read at its start
        String root = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        org.daemoxcp.web.db.MysqlLocal.ready(root);   // just restarted by the step before: waited for
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.connect("root", root, "mysql", 5000);
             Statement st = c.createStatement()) {
            try {
                if (crl == null) st.execute("SET GLOBAL ssl_crl = DEFAULT");
                else try (PreparedStatement ps = c.prepareStatement("SET GLOBAL ssl_crl = ?")) {
                    ps.setString(1, crl.toString());
                    ps.execute();
                }
                st.execute("ALTER INSTANCE RELOAD TLS");
                return true;
            } catch (Exception e) {
                LOGGER.warning("[MysqlCrl] MySQL did not take the CRL (" + e.getMessage() + "): back to none");
                try {
                    st.execute("SET GLOBAL ssl_crl = DEFAULT");
                    st.execute("ALTER INSTANCE RELOAD TLS");
                } catch (Exception ignored) {
                    // the TLS it had stays: RELOAD TLS keeps it when it fails
                }
                return false;
            }
        } catch (Exception e) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[MysqlCrl] the list of the revoked certificates not given to MySQL now", e);
            return false;
        }
    }

    /**
     * The configuration and the running server with the CRL (or without, when the CA is not the panel's), the
     * configuration put back when the server does not take it. What was done, or null when nothing changed.
     */
    public static synchronized String sync() throws IOException {
        Path conf = conf();
        if (conf == null) return null;   // the panel has not configured MySQL's TLS
        boolean theirs = HandEdits.theirs(place(conf));
        String before = regular(crlFile()) ? HexFormat.of().formatHex(Files.readAllBytes(crlFile())) : "";
        Path crl = prepare();
        // Without the panel's CA a CRL left from before is no one's: only the configuration's line counts then.
        String after = crl == null ? before : regular(crl) ? HexFormat.of().formatHex(Files.readAllBytes(crl)) : "";
        String text = FileText.read(conf);
        // The line changed or taken away by hand stays so: the list is kept up to date all the same, and MySQL reads the one its file names.
        String want = theirs ? text : withCrl(text, crl);
        if (want.equals(text) && before.equals(after)) return null;
        if (theirs && crl != null && !text.contains("=" + crl)) return null;
        if (!want.equals(text)) replace(conf, want);
        HandEdits.settle(List.of(place(conf)));
        if (apply(crl)) {
            return crl == null ? "MySQL without a CRL (the CA is not the panel's)" : !want.equals(text)
                    ? "MySQL checks client certificates against the panel's CRL (" + crl + ")" : "the CRL made again (" + crl + ")";
        }
        if (!want.equals(text)) replace(conf, text);
        return "NOT applied: MySQL refused the CRL, its configuration put back";
    }

    /** The file replaced by the text, at once, its rights kept (AtomicReplace writes lines). */
    static void replace(Path file, String text) throws IOException {
        List<String> lines = new ArrayList<>(List.of(text.split("\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        AtomicReplace.lines(file, lines, PosixFilePermissions.toString(Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)));
    }

    /**
     * After a revocation: the configuration naming the CRL and the running server reading the new one. Null when MySQL
     * took it; otherwise why not (the revocation stays in the database, and is applied at the next start).
     */
    public static synchronized String applyNow() throws IOException {
        Path conf = conf();
        if (conf == null) return "MySQL's TLS is not configured by the panel";
        String r = sync();
        if (r != null) return r.startsWith("NOT") ? r : null;
        return apply(crlFile()) ? null : "MySQL did not take the CRL";   // named already: read again
    }

    /** At every start (RootPartStart.bootRepairs), after MysqlSslDir, as root. */
    public static void ensureAtBoot() {
        try {
            String r = sync();
            if (r == null) return;
            if (r.startsWith("NOT")) LOGGER.warning("[MysqlCrl] " + r);
            else LOGGER.info("[MysqlCrl] DONE: " + r);
        } catch (Throwable t) {
            org.daemoxcp.web.db.MysqlLocal.notDone(LOGGER, "[MysqlCrl] not checked at this start", t);
        }
    }
}
