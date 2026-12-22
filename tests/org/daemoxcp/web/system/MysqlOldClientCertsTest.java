package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * MysqlOldClientCerts: the SSL page's client certificates of before revoked at the first start and their keys removed
 * (MYSQL-ACCOUNT-CERTS.md 3.7, 19/12/2026). Until then the page kept each key in clients/&lt;user&gt;/ and in clear in the
 * panel's database, from where it gave it again.
 *
 * With a database of this run, in WAL mode as the panel's: every certificate of the CA in use, from the database or from a
 * folder, revoked once; an ended one, one of another CA, Debezium's, one behind a link and one the page makes now (no key
 * kept) never revoked; the keys' bytes in neither the database's file nor its log afterwards (and there before, so the
 * check can fail); the users' folders removed, never through a link, Debezium's kept; the CRL handed to MySQL once;
 * one that cannot be revoked kept marked, and the keys removed; one that cannot even be marked: nothing removed, done at
 * the next start; nothing without the panel's own CA; the second time nothing to do; at the start, before
 * MysqlSharedCerts, and said.
 *
 * Run as root on the FreeBSD machine (the folder's rights are set as MysqlSslDir sets them); it never touches MySQL, the
 * real folder nor the panel's database.
 */
public class MysqlOldClientCertsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static int openssl(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("/usr/bin/openssl");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        return p.waitFor();
    }

    static void ca(Path dir, String cn) throws Exception {
        openssl("genrsa", "-out", dir.resolve("ca-key.pem").toString(), "2048");
        openssl("req", "-new", "-x509", "-key", dir.resolve("ca-key.pem").toString(), "-days", "7300", "-subj", "/CN=" + cn,
                "-out", dir.resolve("ca-cert.pem").toString());
    }

    /** A certificate as the page of before made it (RSA, its own folder's names), in out; extra openssl x509 options. */
    static String cert(Path caDir, Path out, String cn, String... extra) throws Exception {
        return cert(2048, caDir, out, cn, extra);
    }

    /** The same with a key of these bits: the page of before made RSA 4096, a row larger than a page of the database. */
    static String cert(int bits, Path caDir, Path out, String cn, String... extra) throws Exception {
        Files.createDirectories(out);
        Path key = out.resolve(cn + "-key.pem"), req = out.resolve(cn + "-req.pem"), cert = out.resolve(cn + "-cert.pem");
        openssl("genrsa", "-out", key.toString(), String.valueOf(bits));
        openssl("req", "-new", "-key", key.toString(), "-out", req.toString(), "-subj", "/CN=" + cn + "/O=Panel/C=IT");
        List<String> x = new ArrayList<>(List.of("x509", "-req", "-in", req.toString(), "-days", "7300", "-CA", caDir.resolve("ca-cert.pem").toString(),
                "-CAkey", caDir.resolve("ca-key.pem").toString(), "-set_serial", MysqlCerts.newSerial(), "-out", cert.toString()));
        x.addAll(List.of(extra));
        openssl(x.toArray(String[]::new));
        Files.delete(req);
        return MysqlCerts.serial(MysqlCerts.read(cert));
    }

    /** The row the page of before saved: its certificate, its key in clear and the paths to them. */
    static void savedBefore(Path dir, String cn) throws Exception {
        Main.dbManager.insertClientCert(cn, dir.toString(), dir.resolve(cn + "-cert.pem").toString(), dir.resolve(cn + "-key.pem").toString(),
                dir.resolve("ca-cert.pem").toString(), "CN=" + cn, "CN=Panel CA", "1", "", "", Files.readString(dir.resolve(cn + "-cert.pem")),
                Files.readString(dir.resolve(cn + "-key.pem")), "");
    }

    /**
     * A line of a key's PEM from its private part, what of it would be found in a file: the last full line (the CRT
     * coefficients). Not one near the start: that is the modulus, public, in the certificate the database keeps too.
     */
    static String keyLine(Path key) throws Exception {
        List<String> lines = Files.readAllLines(key);
        return lines.get(lines.size() - 3);
    }

    /** The database's file and its log, as bytes read as text. */
    static String dbBytes(Path db) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String suffix : new String[]{"", "-wal", "-journal"}) {
            Path p = Path.of(db + suffix);
            if (Files.exists(p)) sb.append(new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1));
        }
        return sb.toString();
    }

    /** Where a key's bytes were found, for a failure: the file, the offset, and what SQLite says of the file. */
    static void where(Path db, String[] keys) throws Exception {
        List<String> needles = new ArrayList<>(List.of(keys));
        needles.add("PRIVATE KEY");
        for (String suffix : new String[]{"", "-wal", "-journal", "-shm"}) {
            Path p = Path.of(db + suffix);
            if (!Files.exists(p)) continue;
            String t = new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
            System.out.println("    " + p.getFileName() + ": " + t.length() + " bytes");
            for (String n : needles) {
                int at = t.indexOf(n);
                if (at >= 0) System.out.println("      " + n.substring(0, Math.min(12, n.length())) + "... at " + at + " (page " + (at / 4096 + 1) + ")");
            }
        }
        try (var st = Main.dbManager.get_connection().createStatement()) {
            for (String q : new String[]{"PRAGMA journal_mode", "PRAGMA page_size", "PRAGMA page_count", "PRAGMA freelist_count", "PRAGMA secure_delete"})
                try (var rs = st.executeQuery(q)) { System.out.println("    " + q + " = " + (rs.next() ? rs.getString(1) : "?")); }
        }
    }

    static int rows() throws Exception {
        try (var st = Main.dbManager.get_connection().createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM mysql_client_certs")) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    static int keysInDb() throws Exception {
        try (var st = Main.dbManager.get_connection().createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM mysql_client_certs WHERE key_pem <> '' OR key_path <> ''")) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    static void delete(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
        }
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("mysqloldclientcerts");
        Path keep = MysqlSslDir.dir;
        DatabaseManager keepDb = Main.dbManager;
        MysqlOldClientCerts.Store keepStore = MysqlOldClientCerts.store;
        MysqlSharedCerts.CrlApply keepApply = MysqlOldClientCerts.crlApply, keepShared = MysqlSharedCerts.crlApply;
        AtomicInteger applied = new AtomicInteger();
        MysqlOldClientCerts.crlApply = () -> {
            applied.incrementAndGet();
            return null;
        };
        MysqlSharedCerts.crlApply = () -> {
            applied.incrementAndGet();
            return null;
        };
        try {
            Path ssl = Files.createDirectory(base.resolve("ssl"));
            Files.setPosixFilePermissions(ssl, PosixFilePermissions.fromString("rwxr-x---"));
            MysqlSslDir.dir = ssl;
            Path db = base.resolve("panel.db");
            Main.dbManager = new DatabaseManager("jdbc:sqlite:" + db);
            Main.dbManager.ensureClientCertTable();
            Path clients = ssl.resolve(MysqlOldClientCerts.FOLDER);
            Path made = Files.createDirectory(base.resolve("made"));

            System.out.println("== 1. Nothing to do ==");
            check("no saved key, no clients/: nothing", MysqlOldClientCerts.retire() == null && applied.get() == 0);
            ca(ssl, "Panel CA");
            Path debezium = clients.resolve("debezium");
            String debeziumSerial = cert(ssl, debezium, "debezium");
            check("Debezium's folder alone: nothing", MysqlOldClientCerts.retire() == null && applied.get() == 0);

            System.out.println("\n== 2. Without the panel's own CA ==");
            cert(ssl, clients.resolve("user_lone"), "user_lone");
            savedBefore(clients.resolve("user_lone"), "user_lone");
            Files.move(ssl.resolve("ca-key.pem"), base.resolve("ca-key.aside"));
            String r = MysqlOldClientCerts.retire();
            check("the CA's key missing: nothing revoked, the key kept in the database and its folder, said (" + r + ")", r != null
                    && r.startsWith("NOT done") && keysInDb() == 1 && Files.isRegularFile(clients.resolve("user_lone/user_lone-key.pem"))
                    && applied.get() == 0);
            Files.move(base.resolve("ca-key.aside"), ssl.resolve("ca-key.pem"));
            delete(clients.resolve("user_lone"));
            try (var st = Main.dbManager.get_connection().createStatement()) { st.execute("DELETE FROM mysql_client_certs"); }

            System.out.println("\n== 3. As the page of before left them ==");
            Path old = Files.createDirectory(base.resolve("old-ca"));
            ca(old, "Old CA");
            // alice: in the database and in her folder; bob: in the database alone (his folder gone); dave: in his folder alone.
            String alice = cert(ssl, clients.resolve("user_alice"), "user_alice");
            Files.copy(ssl.resolve("ca-cert.pem"), clients.resolve("user_alice/ca-cert.pem"));
            savedBefore(clients.resolve("user_alice"), "user_alice");
            String bob = cert(ssl, made.resolve("bob"), "user_bob");
            savedBefore(made.resolve("bob"), "user_bob");
            String dave = cert(ssl, clients.resolve("user_dave"), "user_dave");
            // carol's ended, eve's of another CA: refused by MySQL already, their keys removed all the same.
            String carol = cert(ssl, clients.resolve("user_carol"), "user_carol", "-not_before", "20200101000000Z", "-not_after", "20210101000000Z");
            savedBefore(clients.resolve("user_carol"), "user_carol");
            String eve = cert(old, clients.resolve("user_eve"), "user_eve");
            savedBefore(clients.resolve("user_eve"), "user_eve");
            // A key path alone kept (the key itself not in the database).
            String gus = cert(ssl, clients.resolve("user_gus"), "user_gus");
            Main.dbManager.insertClientCert("user_gus", "", "", clients.resolve("user_gus/user_gus-key.pem").toString(), "", "CN=user_gus", "", "", "", "",
                    Files.readString(clients.resolve("user_gus/user_gus-cert.pem")), "", "");
            // One the page makes now: its key never kept, so never revoked here.
            String now = cert(ssl, made.resolve("now"), "acct_now");
            Main.dbManager.insertClientCert("acct_now", "", "", "", "", "CN=acct_now", "", "", "", "",
                    Files.readString(made.resolve("now/acct_now-cert.pem")), "", Files.readString(ssl.resolve("ca-cert.pem")));
            // A link in place of a user's folder, and a stray certificate file in clients/.
            String behind = cert(ssl, made.resolve("behind"), "user_behind");
            Files.createSymbolicLink(clients.resolve("user_link"), made.resolve("behind"));
            String stray = cert(ssl, made.resolve("stray"), "user_stray");
            Files.copy(made.resolve("stray/user_stray-cert.pem"), clients.resolve("stray.pem"));
            String[] keys = {keyLine(clients.resolve("user_alice/user_alice-key.pem")), keyLine(made.resolve("bob/user_bob-key.pem")),
                keyLine(clients.resolve("user_carol/user_carol-key.pem")), keyLine(clients.resolve("user_eve/user_eve-key.pem"))};
            check("(made: the keys' bytes in the database's files now, so the check below can fail)",
                    Stream.of(keys).allMatch(k -> { try { return dbBytes(db).contains(k); } catch (Exception e) { return false; } }));

            r = MysqlOldClientCerts.retire();
            System.out.println("    (" + r + ")");
            Set<String> revoked = MysqlCrl.revoked();
            check("alice's, bob's, dave's, gus's and the stray one revoked, each once", revoked.equals(Set.of(alice, bob, dave, gus, stray)));
            check("  the ended one, the other CA's, Debezium's, the one behind the link and the one made now not revoked",
                    !revoked.contains(carol) && !revoked.contains(eve) && !revoked.contains(debeziumSerial) && !revoked.contains(behind)
                    && !revoked.contains(now));
            check("  the CRL handed to MySQL once", applied.get() == 1);
            check("no key left in the database, the rows kept (listed as revoked)", keysInDb() == 0 && rows() == 6);
            String bytes = dbBytes(db);
            boolean gone = Stream.of(keys).noneMatch(bytes::contains) && !bytes.contains("PRIVATE KEY");
            check("  the keys' bytes in neither the database's file nor its log", gone);
            if (!gone) where(db, keys);
            check("  the certificates still there (the database rebuilt, not emptied)", bytes.contains("BEGIN CERTIFICATE"));
            check("the users' folders and the stray file removed, Debezium's kept as it was", Files.isDirectory(debezium)
                    && Files.isRegularFile(debezium.resolve("debezium-key.pem")) && Files.list(clients).count() == 1);
            check("  the link removed as a link, the folder behind it untouched", !Files.exists(clients.resolve("user_link"), LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(made.resolve("behind/user_behind-key.pem")));
            check("said: what was revoked and what was not, never a key", r != null && !r.startsWith("NOT")
                    && r.contains("CN=user_alice, serial " + alice + " revoked") && r.contains("CN=user_carol, serial " + carol + " ended")
                    && r.contains("CN=user_eve, serial " + eve + " of another CA") && r.contains("emptied from the panel's database")
                    && !r.contains("revoked already") && !r.contains("PRIVATE") && !r.contains("BEGIN"));
            check("the second time: nothing to do", MysqlOldClientCerts.retire() == null && applied.get() == 1);

            System.out.println("\n== 4. A revocation that fails ==");
            String fails = cert(ssl, clients.resolve("user_fails"), "user_fails");
            savedBefore(clients.resolve("user_fails"), "user_fails");
            String failsKey = keyLine(clients.resolve("user_fails/user_fails-key.pem"));
            // OpenSSL's file for the certificate to revoke, and the mark's, taken by folders: neither can be written.
            Path blocker = Files.createDirectory(ssl.resolve("crl").resolve("revoke.pem"));
            Path markBlocker = Files.createDirectory(ssl.resolve("crl").resolve("exposed.tmp"));
            r = MysqlOldClientCerts.retire();
            check("neither revoked nor marked: the key kept in the database and its folder, said (" + r + ")", r != null
                    && r.startsWith("NOT all revoked") && r.contains("kept") && keysInDb() == 1
                    && Files.isRegularFile(clients.resolve("user_fails/user_fails-key.pem")) && !MysqlCrl.revoked().contains(fails) && applied.get() == 1);
            Files.delete(markBlocker);
            r = MysqlOldClientCerts.retire();
            check("  not revoked but marked: said, the key removed all the same, its mark kept (" + r + ")", r != null
                    && r.startsWith("NOT all revoked") && keysInDb() == 0 && !dbBytes(db).contains(failsKey)
                    && !Files.exists(clients.resolve("user_fails")) && MysqlCrl.exposed().size() == 1
                    && MysqlCrl.exposed().get(0).getFileName().toString().equals("exposed-" + fails + ".pem") && applied.get() == 1);
            Files.delete(blocker);
            r = MysqlSharedCerts.remove();
            check("  then, at the same start, revoked from its mark (MysqlSharedCerts) (" + r + ")", r != null && !r.startsWith("NOT")
                    && MysqlCrl.revoked().contains(fails) && MysqlCrl.exposed().isEmpty() && applied.get() == 2);
            check("  and the next: nothing to do", MysqlOldClientCerts.retire() == null);

            System.out.println("\n== 5. The database ==");
            // A statement another task left open on the panel's shared connection (a list not read to its end): a read
            // all along, so the log cannot be written back whole; on the shared connection VACUUM would not even start.
            cert(ssl, clients.resolve("user_read"), "user_read");
            savedBefore(clients.resolve("user_read"), "user_read");
            String readKey = keyLine(clients.resolve("user_read/user_read-key.pem"));
            try (var st = Main.dbManager.get_connection().createStatement(); var rs = st.executeQuery("SELECT id FROM mysql_client_certs")) {
                rs.next();
                r = MysqlOldClientCerts.retire();
            }
            // Read once the statement is closed: until then the shared connection sees its snapshot of before.
            check("a statement left open on the shared connection: the key emptied, the file rebuilt all the same (a connection of"
                    + " its own), the log not written back said, marked to be done again (" + r + ")", r != null && r.startsWith("NOT all done")
                    && r.contains("emptied") && !r.contains("not rebuilt") && r.contains("not yet written back") && keysInDb() == 0
                    && Files.isRegularFile(ssl.resolve("crl").resolve(MysqlOldClientCerts.PENDING)));
            r = MysqlOldClientCerts.retire();
            check("  the next start: the file rebuilt, no byte of the key left, the mark gone (" + r + ")", r != null && !r.startsWith("NOT")
                    && r.contains("rebuilt") && !dbBytes(db).contains(readKey) && !Files.exists(ssl.resolve("crl").resolve(MysqlOldClientCerts.PENDING)));
            check("  then nothing to do", MysqlOldClientCerts.retire() == null);

            // The file not rebuilt (VACUUM failing, as on a full disk): secure_delete and the log written back alone leave
            // no byte of any key, no part of one; the rebuild is done at the next start. Two rows: an RSA 4096 key as the
            // page of before made them, larger than a page, and an RSA 2048 one, in its row's page. Without secure_delete
            // a part of a key stays in the file (measured: the start of a PEM, where the row written again does not reach).
            cert(4096, ssl, clients.resolve("user_full"), "user_full");
            savedBefore(clients.resolve("user_full"), "user_full");
            cert(ssl, clients.resolve("user_small"), "user_small");
            savedBefore(clients.resolve("user_small"), "user_small");
            String fullKey = keyLine(clients.resolve("user_full/user_full-key.pem"));
            String smallKey = keyLine(clients.resolve("user_small/user_small-key.pem"));
            String keepRebuild = DatabaseManager.rebuild;
            DatabaseManager.rebuild = "VACUUM missing_schema";
            try {
                r = MysqlOldClientCerts.retire();
            } finally {
                DatabaseManager.rebuild = keepRebuild;
            }
            String left = dbBytes(db);
            boolean clean = !left.contains(fullKey) && !left.contains(smallKey) && !left.contains("PRIVATE KEY");
            if (!clean) where(db, new String[]{fullKey, smallKey});
            check("VACUUM failing: said, marked, and no part of either key in the files all the same (" + r + ")", r != null
                    && r.startsWith("NOT all done") && r.contains("not rebuilt") && keysInDb() == 0 && clean
                    && Files.isRegularFile(ssl.resolve("crl").resolve(MysqlOldClientCerts.PENDING)));
            r = MysqlOldClientCerts.retire();
            check("  the next start: rebuilt, the mark gone (" + r + ")", r != null && !r.startsWith("NOT") && r.contains("rebuilt")
                    && !Files.exists(ssl.resolve("crl").resolve(MysqlOldClientCerts.PENDING)));

            String quiet = cert(ssl, clients.resolve("user_quiet"), "user_quiet");
            MysqlOldClientCerts.store = new MysqlOldClientCerts.Store() {
                @Override public List<String[]> withKeys() { return null; }
                @Override public String clear() { throw new AssertionError("nothing read, nothing to empty"); }
            };
            String unread = MysqlOldClientCerts.retire();
            check("not answering: the folders done all the same (" + unread + ")", unread != null && !unread.startsWith("NOT")
                    && MysqlCrl.revoked().contains(quiet) && !Files.exists(clients.resolve("user_quiet")));
            check("  and, with nothing in clients/, said", String.valueOf(MysqlOldClientCerts.retire()).startsWith("NOT read"));
            String row = cert(ssl, made.resolve("row"), "user_row");
            String rowPem = Files.readString(made.resolve("row/user_row-cert.pem"));
            MysqlOldClientCerts.store = new MysqlOldClientCerts.Store() {
                @Override public List<String[]> withKeys() { return List.<String[]>of(new String[]{"1", rowPem}); }
                @Override public String clear() { return "NOT emptied (the test's)"; }
            };
            r = MysqlOldClientCerts.retire();
            check("its keys not emptied: revoked all the same, said (" + r + ")", r != null && r.startsWith("NOT all done")
                    && r.contains("NOT emptied (the test's)") && MysqlCrl.revoked().contains(row));
            MysqlOldClientCerts.store = keepStore;

            System.out.println("\n== 6. At the start ==");
            List<LogRecord> lines = new ArrayList<>();
            Handler h = new Handler() {
                @Override public void publish(LogRecord rec) { lines.add(rec); }
                @Override public void flush() {}
                @Override public void close() {}
            };
            Logger logger = Logger.getLogger(MysqlOldClientCerts.class.getName());
            logger.addHandler(h);
            try {
                MysqlOldClientCerts.retireAtBoot();
                check("nothing to do: silent", lines.isEmpty());
                cert(ssl, clients.resolve("user_boot"), "user_boot");
                savedBefore(clients.resolve("user_boot"), "user_boot");
                MysqlOldClientCerts.retireAtBoot();
                check("done: one line, INFO, DONE:", lines.size() == 1 && lines.get(0).getLevel() == Level.INFO
                        && lines.get(0).getMessage().startsWith("[MysqlOldClientCerts] DONE: "));
                cert(ssl, clients.resolve("user_boot2"), "user_boot2");
                Files.move(ssl.resolve("ca-key.pem"), base.resolve("ca-key.aside"));
                MysqlOldClientCerts.retireAtBoot();
                check("not done: a warning", lines.size() == 2 && lines.get(1).getLevel() == Level.WARNING
                        && lines.get(1).getMessage().startsWith("[MysqlOldClientCerts] NOT done"));
                Files.move(base.resolve("ca-key.aside"), ssl.resolve("ca-key.pem"));
            } finally {
                logger.removeHandler(h);
            }
            String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
            String shared = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/MysqlSharedCerts.java"));
            shared = shared.substring(shared.indexOf("public static void afterAccountsAtBoot()"));
            int retire = shared.indexOf("MysqlOldClientCerts.retireAtBoot();"), client = shared.indexOf("said(MysqlSharedCerts::remove);");
            check("at every start once the accounts have their own certificates (MysqlSharedCerts.afterAccountsAtBoot), before"
                    + " client/ (which revokes the marked); never at the root part's start, where a site's copy would stop at once",
                    retire > 0 && client > retire && client < shared.indexOf("\n    }\n") && !start.contains("MysqlOldClientCerts."));
            int open = start.indexOf("Main.dbManager = new DatabaseManager();"), repairs = start.indexOf("bootRepairs();");
            check("  the panel's database open by then", open >= 0 && repairs > open);
        } finally {
            Main.dbManager = keepDb;
            MysqlSslDir.dir = keep;
            MysqlOldClientCerts.store = keepStore;
            MysqlOldClientCerts.crlApply = keepApply;
            MysqlSharedCerts.crlApply = keepShared;
            delete(base);
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
