package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * The SSL page's client certificates of before, revoked at the first start and their keys removed (MYSQL-ACCOUNT-CERTS.md
 * 3.7, 19/12/2026).
 *
 * <p>Until 19/12/2026 the SSL page made a certificate for any MySQL user's name (RSA 4096, twenty years), kept its key in
 * {@code ssl/clients/<user>/} and, in clear, in the panel's database ({@code mysql_client_certs.key_pem}), from where
 * «Download latest certificate» gave it again to whoever asked. A copy of the database, a backup included, held every
 * key. Since stage 1 none of them opens an account the panel made (each requires its own subject), but every account
 * that requires only X509 takes them. Each one still valid of the CA in use is revoked (MysqlSharedCerts' step: one that
 * cannot be revoked now stays marked and is done at the next start), the keys are emptied from the database with
 * SQLite's secure_delete and the file rebuilt (DatabaseManager.clearClientCertKeys), and the users' folders in
 * {@code clients/} are removed, never through a link; Debezium's own ({@code clients/debezium/}) stays. An ended
 * certificate or one of another CA is refused by MySQL already: only its key goes. If a certificate can be neither
 * revoked nor marked, nothing is removed, and the next start tries again. If the file could not be rebuilt or its log
 * written back whole (another connection reading), a mark in OpenSSL's folder makes the next start do it again.
 *
 * <p>The page now makes a certificate only for an account the panel made, and gives its key once
 * (MysqlAccountCert.outside): there is no key to keep.
 */
public final class MysqlOldClientCerts {

    private static final Logger LOGGER = Logger.getLogger(MysqlOldClientCerts.class.getName());

    private MysqlOldClientCerts() {}

    /** The folder of the users' certificates of before, in the folder of MySQL's certificates; Debezium's stays in it. */
    public static final String FOLDER = "clients";
    static final String DEBEZIUM = "debezium";

    static Path ssl() { return MysqlSslDir.dir; }

    /** In OpenSSL's folder (root's alone): the database's file still to be rebuilt, the keys already emptied. */
    static final String PENDING = "old-keys-rebuild.pending";

    static Path pending() { return MysqlCrl.db().resolve(PENDING); }

    /** The saved certificates whose key the database holds, and the emptying of those keys (DatabaseManager). */
    interface Store {
        /** {id, cert_pem} each; null when the database did not answer. */
        List<String[]> withKeys();
        /** Null when done, otherwise what was not (DatabaseManager.clearClientCertKeys). */
        String clear();
    }

    /** The panel's database; a test's is its own. */
    static volatile Store store = new Store() {
        @Override public List<String[]> withKeys() {
            return org.daemoxcp.web.Main.dbManager == null ? null : org.daemoxcp.web.Main.dbManager.clientCertsWithKeys();
        }
        @Override public String clear() {
            return org.daemoxcp.web.Main.dbManager == null ? "NOT emptied (no database)" : org.daemoxcp.web.Main.dbManager.clearClientCertKeys();
        }
    };

    /** The running MySQL's CRL handed over (MysqlCrl.applyNow); a test's never touches it. */
    static volatile MysqlSharedCerts.CrlApply crlApply = MysqlCrl::applyNow;

    /** The users' folders of before in clients/ (Debezium's left out), links and files in their place included. */
    static List<Path> oldFolders() throws IOException {
        Path clients = ssl().resolve(FOLDER);
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(clients, LinkOption.NOFOLLOW_LINKS)) return out;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(clients)) {
            for (Path p : ds) if (!DEBEZIUM.equals(p.getFileName().toString())) out.add(p);
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    /**
     * The certificates of before done with: what was done, or null when there was nothing. A text starting with "NOT"
     * when something is left (said why). IOException when the folder of MySQL's certificates could not be made root's.
     */
    public static synchronized String retire() throws IOException {
        List<String[]> rows = store.withKeys();
        List<Path> folders = oldFolders();
        if (rows == null && folders.isEmpty()) return "NOT read: the panel's database did not answer; its keys of before, if any, stay";
        if (rows == null) rows = List.of();
        if (rows.isEmpty() && folders.isEmpty()) {
            if (!Files.isRegularFile(pending(), LinkOption.NOFOLLOW_LINKS)) return null;
            String again = store.clear();
            if (again != null) return "NOT all done: the keys of before emptied, the panel's database: " + again;
            Files.delete(pending());
            return "the panel's database rebuilt, no key of before left in its files";
        }
        if (!MysqlCrl.ourCa())
            return "NOT done: the CA's key is not the panel's, no certificate can be revoked; the keys of before stay where they are";
        if (!MysqlSslDir.secureQuietly()) throw new IOException("the folder of MySQL's certificates could not be made root's");
        MysqlCrl.prepare();   // OpenSSL's database, where the revocations are written
        folders = oldFolders();   // read again: MysqlSslDir has just removed any link in clients/
        X509Certificate ca = MysqlCerts.read(ssl().resolve("ca-cert.pem"));
        List<String> said = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        boolean[] state = new boolean[3];   // revoked, failed, keep
        for (String[] row : rows)
            for (Object[] b : MysqlSharedCerts.blocks(row[1])) one((String) b[0], (X509Certificate) b[1], ca, seen, said, state);
        for (Path folder : folders) {
            // A folder or a file. MysqlSslDir has removed any link; walk follows none, and certificatesOf reads none.
            try (Stream<Path> s = Files.walk(folder)) {
                for (Path p : s.sorted().toList())
                    for (Object[] b : MysqlSharedCerts.certificatesOf(p)) one((String) b[0], (X509Certificate) b[1], ca, seen, said, state);
            }
        }
        if (state[0]) {
            String why;
            try {
                why = crlApply.run();
            } catch (IOException e) {
                why = e.getMessage();
            }
            if (why != null) said.add("MySQL reads the new CRL at its next start (" + why + ")");
        }
        String found = said.isEmpty() ? "no certificate in them" : String.join(", ", said);
        if (state[2]) return "NOT all revoked: " + found + "; the keys of before kept, to be tried again at the next start";
        List<String> done = new ArrayList<>();
        String db = null;
        if (!rows.isEmpty()) {
            db = store.clear();
            done.add(db == null ? "the keys of " + rows.size() + " saved certificates emptied from the panel's database"
                    : "the keys in the panel's database: " + db);
            // Emptied but the file not rebuilt: the next start rebuilds it (the rows no longer say so).
            if (db != null && !db.startsWith("NOT")) MysqlCrl.write(pending(), "the keys emptied, the file to rebuild\n");
        }
        for (Path folder : folders) {
            if (Files.isSymbolicLink(folder) || !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(folder);   // a link removed as a link, never followed
            } else {
                List<Path> all;
                try (Stream<Path> s = Files.walk(folder)) {
                    all = s.sorted(Comparator.reverseOrder()).toList();
                }
                for (Path p : all) Files.delete(p);
            }
            done.add(folder + " removed");
        }
        String text = found + "; " + String.join("; ", done);
        return state[1] ? "NOT all revoked: " + text : db != null ? "NOT all done: " + text : text;
    }

    /** One certificate of before: its CA's and the ended ones left, each one revoked once (state: revoked, failed, keep). */
    private static void one(String pem, X509Certificate c, X509Certificate ca, Set<String> seen, List<String> said, boolean[] state) {
        if (MysqlSharedCerts.isCa(c) || !seen.add(MysqlCerts.serial(c))) return;
        if (c.getNotAfter().before(new Date())) {
            said.add("CN=" + MysqlCerts.cn(c) + ", serial " + MysqlCerts.serial(c) + " ended (MySQL refuses it already)");
            return;
        }
        MysqlSharedCerts.Outcome o = MysqlSharedCerts.revoke(pem, c, ca, said);
        state[0] |= o == MysqlSharedCerts.Outcome.REVOKED;
        state[1] |= o == MysqlSharedCerts.Outcome.FAILED || o == MysqlSharedCerts.Outcome.UNMARKED;
        state[2] |= o == MysqlSharedCerts.Outcome.UNMARKED;
    }

    /**
     * At every start, from MysqlSharedCerts.afterAccountsAtBoot, before client/, as root: once every account has its own
     * certificate and each site its copy (a site may hold a copy of one of these). Silent when nothing.
     */
    public static void retireAtBoot() {
        try {
            String r = retire();
            if (r == null || r.isEmpty()) return;
            if (r.startsWith("NOT")) LOGGER.warning("[MysqlOldClientCerts] " + r);
            else LOGGER.info("[MysqlOldClientCerts] DONE: " + r);
        } catch (Throwable t) {
            LOGGER.warning("[MysqlOldClientCerts] NOT done at this start: " + t.getMessage());
        }
    }
}
