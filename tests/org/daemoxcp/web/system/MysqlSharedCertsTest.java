package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * MysqlSharedCerts: the client certificates others could read, revoked and removed at every start (MYSQL-ACCOUNT-CERTS.md
 * 3.5, 19/12/2026). client/ held a copy of a user's certificate and key readable by every user until 30/11/2026 (FreeBSD
 * Web Panel's sites read it from there), then the panel's own, which nothing uses any more.
 *
 * Every certificate of the CA in use in client/ revoked (one alone, one with its key in the same file, one in a folder
 * inside), and the marked ones; the CA's own copy, a certificate of another CA and a file behind a link never revoked;
 * the folder removed, never through a link; the CRL handed to MySQL once; one that cannot be revoked kept marked and done
 * at the next start, the folder kept when not even its mark can be written; nothing without the panel's own CA; a link or
 * a file in place of the folder removed alone; the second time nothing to do; at the start, after MySQL's own certificate
 * is put back and before the CRL is applied, and said. Debezium's stores of before (readable by every user, their
 * password in the source): the certificate beside Debezium's key revoked and the stores removed, a link among them as a
 * link; one revoked already, or none there, the stores removed all the same; nothing without the panel's own CA; one
 * that cannot be revoked marked and the stores removed, the stores kept when not even its mark can be written.
 *
 * Run as root on the FreeBSD machine (the folder's rights are set as MysqlSslDir sets them); it never touches MySQL nor the
 * real folder.
 */
public class MysqlSharedCertsTest {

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

    /** A CA in the folder: ca-key.pem and ca-cert.pem (basic constraints CA:TRUE, as OpenSSL's req -x509 makes it). */
    static void ca(Path dir, String cn) throws Exception {
        openssl("genrsa", "-out", dir.resolve("ca-key.pem").toString(), "2048");
        openssl("req", "-new", "-x509", "-key", dir.resolve("ca-key.pem").toString(), "-days", "7300", "-subj", "/CN=" + cn,
                "-out", dir.resolve("ca-cert.pem").toString());
    }

    /** A client certificate of the CA in caDir, in out: name-cert.pem and name-key.pem; its serial. */
    static String cert(Path caDir, Path out, String cn) throws Exception {
        Path key = out.resolve(cn + "-key.pem"), req = out.resolve(cn + "-req.pem"), cert = out.resolve(cn + "-cert.pem");
        openssl("genrsa", "-out", key.toString(), "2048");
        openssl("req", "-new", "-key", key.toString(), "-out", req.toString(), "-subj", "/CN=" + cn + "/O=Panel/C=IT");
        openssl("x509", "-req", "-in", req.toString(), "-days", "365", "-CA", caDir.resolve("ca-cert.pem").toString(),
                "-CAkey", caDir.resolve("ca-key.pem").toString(), "-set_serial", MysqlCerts.newSerial(), "-out", cert.toString());
        Files.delete(req);
        return MysqlCerts.serial(MysqlCerts.read(cert));
    }

    /** What MySQL does with a client certificate and the panel's CRL: openssl verify with the CRL checked. */
    static boolean taken(Path ssl, Path cert) throws Exception {
        return openssl("verify", "-crl_check", "-CRLfile", ssl.resolve("ca-crl.pem").toString(), "-CAfile",
                ssl.resolve("ca-cert.pem").toString(), cert.toString()) == 0;
    }

    /** Owner, group and rights of one entry, without following a link. */
    static String describe(Path p) throws Exception {
        java.nio.file.attribute.PosixFileAttributes a = Files.readAttributes(p, java.nio.file.attribute.PosixFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }

    static void delete(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
        }
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("mysqlsharedcerts");
        Path keep = MysqlSslDir.dir;
        MysqlSharedCerts.CrlApply keepApply = MysqlSharedCerts.crlApply;
        AtomicInteger applied = new AtomicInteger();
        MysqlSharedCerts.crlApply = () -> {
            applied.incrementAndGet();
            return null;
        };
        try {
            Path ssl = Files.createDirectory(base.resolve("ssl"));
            Files.setPosixFilePermissions(ssl, PosixFilePermissions.fromString("rwxr-x---"));
            MysqlSslDir.dir = ssl;
            Path client = ssl.resolve(MysqlSharedCerts.FOLDER);
            Path made = Files.createDirectory(base.resolve("made"));

            System.out.println("== 1. Nothing to do ==");
            check("no client/, nothing marked: nothing", MysqlSharedCerts.remove() == null && applied.get() == 0);

            System.out.println("\n== 2. One file read ==");
            ca(ssl, "Panel CA");
            Path files = Files.createDirectory(base.resolve("files"));
            cert(ssl, files, "user_file");
            Path both = files.resolve("both.pem");
            Files.writeString(both, Files.readString(files.resolve("user_file-key.pem")) + Files.readString(files.resolve("user_file-cert.pem")));
            Path link = files.resolve("link.pem");
            Files.createSymbolicLink(link, files.resolve("user_file-cert.pem"));
            Path big = files.resolve("big.pem");
            Files.writeString(big, Files.readString(files.resolve("user_file-cert.pem"))
                    + "#".repeat((int) org.daemoxcp.web.security.PemTls.MAX_FILE));
            check("a certificate: read; with its key in the same file: the certificate alone",
                    MysqlSharedCerts.certificatesOf(files.resolve("user_file-cert.pem")).size() == 1
                    && MysqlSharedCerts.certificatesOf(both).size() == 1 && MysqlSharedCerts.certificatesOf(files.resolve("user_file-key.pem")).isEmpty());
            check("a link to a certificate: never followed (MysqlSslDir removes links first; this holds without it)",
                    MysqlSharedCerts.certificatesOf(link).isEmpty());
            check("larger than a PEM file, a folder, nothing there: none read", MysqlSharedCerts.certificatesOf(big).isEmpty()
                    && MysqlSharedCerts.certificatesOf(files).isEmpty() && MysqlSharedCerts.certificatesOf(files.resolve("none.pem")).isEmpty());
            delete(files);

            System.out.println("\n== 3. Without the panel's own CA ==");
            Files.createDirectory(client);
            String lone = cert(ssl, client, "user_lone");
            Files.move(ssl.resolve("ca-key.pem"), base.resolve("ca-key.aside"));
            String r = MysqlSharedCerts.remove();
            check("the CA's key missing: nothing revoked, client/ kept, said (" + r + ")", r != null && r.startsWith("NOT done")
                    && Files.isRegularFile(client.resolve("user_lone-cert.pem"), LinkOption.NOFOLLOW_LINKS) && applied.get() == 0);
            Files.move(base.resolve("ca-key.aside"), ssl.resolve("ca-key.pem"));
            delete(client);

            System.out.println("\n== 4. client/ as the panel of before left it, and the marks ==");
            Path old = Files.createDirectory(base.resolve("old-ca"));
            ca(old, "Old CA");
            Files.createDirectory(client);
            // The old panel's shared one (as FreeBSD Web Panel's sites read it), its key beside it, the CA's copy.
            String shared = cert(ssl, client, "user_shared");
            Files.move(client.resolve("user_shared-cert.pem"), client.resolve("client-cert.pem"));
            Files.move(client.resolve("user_shared-key.pem"), client.resolve("client-key.pem"));
            Files.copy(ssl.resolve("ca-cert.pem"), client.resolve("ca-cert.pem"));
            // The panel's own, its key in the same file.
            String panel = cert(ssl, made, "daemoxcp-panel");
            Files.writeString(client.resolve("panel.pem"), Files.readString(made.resolve("daemoxcp-panel-cert.pem"))
                    + Files.readString(made.resolve("daemoxcp-panel-key.pem")));
            // One in a folder inside, one of another CA, and a link to a certificate outside.
            Path inside = Files.createDirectory(client.resolve("inside"));
            String deep = cert(ssl, inside, "user_deep");
            String ofOld = cert(old, client, "user_old_ca");
            String outside = cert(ssl, made, "user_outside");
            Files.createSymbolicLink(client.resolve("outside.pem"), made.resolve("user_outside-cert.pem"));
            // Marked on 30/11/2026: one of the CA in use, one of another CA.
            MysqlCrl.prepare();
            String dave = cert(ssl, made, "user_dave");
            MysqlCrl.markExposed(Files.readString(made.resolve("user_dave-cert.pem")));
            String oldMark = cert(old, made, "user_old_mark");
            Files.copy(made.resolve("user_old_mark-cert.pem"), ssl.resolve("crl").resolve("exposed-" + oldMark + ".pem"));
            String caSerial = MysqlCerts.serial(MysqlCerts.read(ssl.resolve("ca-cert.pem")));
            check("(made: " + MysqlCrl.exposed().size() + " marked, nothing revoked)", MysqlCrl.exposed().size() == 2 && MysqlCrl.revoked().isEmpty());

            r = MysqlSharedCerts.remove();
            System.out.println("    (" + r + ")");
            java.util.Set<String> revoked = MysqlCrl.revoked();
            check("the shared one, the panel's own (its key in the same file), the one inside and the marked one revoked",
                    revoked.containsAll(List.of(shared, panel, deep, dave)) && revoked.size() == 4);
            check("  refused with the CRL MySQL reads", !taken(ssl, made.resolve("daemoxcp-panel-cert.pem"))
                    && !taken(ssl, made.resolve("user_dave-cert.pem")) && taken(ssl, made.resolve("user_outside-cert.pem")));
            check("  the CA's copy, the other CA's and the one behind the link not revoked",
                    !revoked.contains(caSerial) && !revoked.contains(ofOld) && !revoked.contains(oldMark) && !revoked.contains(outside));
            check("client/ removed, the file behind the link untouched", !Files.exists(client, LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(made.resolve("user_outside-cert.pem")) && MysqlCerts.read(made.resolve("user_outside-cert.pem")) != null);
            check("no mark left (the other CA's removed: MySQL refuses it already)", MysqlCrl.exposed().isEmpty());
            check("the CRL handed to MySQL once", applied.get() == 1);
            check("said: what was revoked, what was not and why, never a key", r != null && !r.startsWith("NOT")
                    && r.contains("CN=user_shared, serial " + shared + " revoked") && r.contains("CN=daemoxcp-panel, serial " + panel + " revoked")
                    && r.contains("CN=user_old_ca, serial " + ofOld + " of another CA") && r.contains("CN=user_dave, serial " + dave + " revoked")
                    && r.contains("marked exposed before") && !r.contains("PRIVATE") && !r.contains("BEGIN"));
            check("the second time: nothing to do", MysqlSharedCerts.remove() == null && applied.get() == 1);

            System.out.println("\n== 5. A revocation that fails ==");
            Files.createDirectory(client);
            String fails = cert(ssl, client, "user_fails");
            Files.copy(client.resolve("user_fails-cert.pem"), made.resolve("user_fails-cert.pem"));
            // OpenSSL's file for the certificate to revoke taken by a folder: MysqlCrl.revoke cannot write it.
            Path blocker = Files.createDirectory(ssl.resolve("crl").resolve("revoke.pem"));
            r = MysqlSharedCerts.remove();
            check("not revoked: said, client/ removed, the certificate kept marked (" + r + ")", r != null && r.startsWith("NOT all revoked")
                    && !Files.exists(client, LinkOption.NOFOLLOW_LINKS) && !MysqlCrl.revoked().contains(fails)
                    && MysqlCrl.exposed().size() == 1 && MysqlCrl.exposed().get(0).getFileName().toString().equals("exposed-" + fails + ".pem"));
            check("  nothing handed to MySQL", applied.get() == 1);
            Files.delete(blocker);
            r = MysqlSharedCerts.remove();
            check("  the next start: revoked from its mark, the mark gone (" + r + ")", r != null && !r.startsWith("NOT")
                    && MysqlCrl.revoked().contains(fails) && MysqlCrl.exposed().isEmpty() && applied.get() == 2);
            Files.createDirectory(client);
            Files.copy(made.resolve("user_fails-cert.pem"), client.resolve("again.pem"));
            int listed = MysqlCrl.revoked().size();
            r = MysqlSharedCerts.remove();
            check("one revoked already: said, client/ removed, nothing revoked twice nor handed to MySQL (" + r + ")", r != null
                    && !r.startsWith("NOT") && r.contains("serial " + fails + " revoked already") && !Files.exists(client, LinkOption.NOFOLLOW_LINKS)
                    && MysqlCrl.revoked().size() == listed && applied.get() == 2);

            Files.createDirectory(client);
            String stays = cert(ssl, client, "user_stays");
            Files.createDirectory(blocker);
            Path markBlocker = Files.createDirectory(ssl.resolve("crl").resolve("exposed.tmp"));
            r = MysqlSharedCerts.remove();
            check("neither revoked nor marked: client/ kept with its certificate, said (" + r + ")", r != null && r.startsWith("NOT all revoked")
                    && r.contains("kept") && Files.isRegularFile(client.resolve("user_stays-cert.pem"), LinkOption.NOFOLLOW_LINKS)
                    && !MysqlCrl.revoked().contains(stays));
            Files.delete(blocker);
            Files.delete(markBlocker);
            r = MysqlSharedCerts.remove();
            check("  the next start: revoked, client/ removed", r != null && !r.startsWith("NOT") && MysqlCrl.revoked().contains(stays)
                    && !Files.exists(client, LinkOption.NOFOLLOW_LINKS));

            System.out.println("\n== 6. Not a folder ==");
            Path elsewhere = Files.createDirectory(base.resolve("elsewhere"));
            String behind = cert(ssl, elsewhere, "user_behind");
            Files.createSymbolicLink(client, elsewhere);
            r = MysqlSharedCerts.remove();
            check("a link in place of client/: the link removed, never followed (" + r + ")", !Files.exists(client, LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(elsewhere.resolve("user_behind-cert.pem")) && !MysqlCrl.revoked().contains(behind));
            Files.writeString(client, "a file");
            r = MysqlSharedCerts.remove();
            check("a file in place of client/: removed (" + r + ")", !Files.exists(client, LinkOption.NOFOLLOW_LINKS) && r != null);

            System.out.println("\n== 7. A new CA, of the same name (the panel always names its CA alike) ==");
            Files.createDirectory(client);
            String before = cert(ssl, client, "user_before");
            String marked = cert(ssl, made, "user_marked");
            MysqlCrl.markExposed(Files.readString(made.resolve("user_marked-cert.pem")));
            delete(ssl.resolve("ca-key.pem"));
            delete(ssl.resolve("ca-cert.pem"));
            ca(ssl, "Panel CA");
            r = MysqlSharedCerts.remove();
            check("client/ of the old CA: removed, its certificate (the issuer's name the same, the signature not) and the marked one"
                    + " not revoked (MySQL refuses them already) (" + r + ")", r != null && !r.startsWith("NOT") && !Files.exists(client, LinkOption.NOFOLLOW_LINKS)
                    && !MysqlCrl.revoked().contains(before) && !MysqlCrl.revoked().contains(marked) && MysqlCrl.exposed().isEmpty()
                    && r.contains("CN=user_before, serial " + before + " of another CA"));

            System.out.println("\n== 8. Debezium's stores of before ==");
            Path debezium = Files.createDirectories(ssl.resolve("clients/debezium"));
            String deb = cert(ssl, debezium, "debezium");
            Path ks = ssl.resolve("debezium-keystore.jks"), ts = ssl.resolve("debezium-truststore.jks"), p12 = ssl.resolve("debezium-client.p12");
            Files.writeString(ks, "a keystore");
            Path someoneElse = made.resolve("someone-else.jks");
            Files.writeString(someoneElse, "someone else's");
            Files.createSymbolicLink(ts, someoneElse);
            int appliedBefore = applied.get();
            r = MysqlSharedCerts.remove();
            check("Debezium's certificate revoked, the stores removed, the link as a link (" + r + ")", r != null && !r.startsWith("NOT")
                    && MysqlCrl.revoked().contains(deb) && !taken(ssl, debezium.resolve("debezium-cert.pem"))
                    && !Files.exists(ks, LinkOption.NOFOLLOW_LINKS) && !Files.exists(ts, LinkOption.NOFOLLOW_LINKS)
                    && Files.readString(someoneElse).equals("someone else's"));
            check("  said, never a key", r != null && r.contains("Debezium's stores of before") && r.contains("CN=debezium, serial " + deb + " revoked")
                    && !r.contains("PRIVATE") && !r.contains("BEGIN"));
            check("  its certificate and key left where they are, for DebeziumTls to make again",
                    Files.isRegularFile(debezium.resolve("debezium-cert.pem")) && Files.isRegularFile(debezium.resolve("debezium-key.pem")));
            check("  the CRL handed to MySQL", applied.get() == appliedBefore + 1);
            check("  the second time: nothing to do", MysqlSharedCerts.remove() == null);
            Files.writeString(ks, "a keystore");
            r = MysqlSharedCerts.remove();
            check("its certificate revoked already (a start stopped half way): the stores removed, nothing revoked twice (" + r + ")",
                    r != null && !r.startsWith("NOT") && !Files.exists(ks, LinkOption.NOFOLLOW_LINKS) && r.contains("serial " + deb + " revoked already"));
            delete(debezium);
            Files.writeString(ks, "a keystore");
            Files.writeString(p12, "a p12");
            r = MysqlSharedCerts.remove();
            check("no certificate beside Debezium's key: the stores removed all the same, said (" + r + ")", r != null && !r.startsWith("NOT")
                    && !Files.exists(ks, LinkOption.NOFOLLOW_LINKS) && !Files.exists(p12, LinkOption.NOFOLLOW_LINKS)
                    && r.contains("no certificate of Debezium's beside its key"));
            Files.createDirectories(debezium);
            String deb2 = cert(ssl, debezium, "debezium");
            Files.writeString(ks, "a keystore");
            Files.move(ssl.resolve("ca-key.pem"), base.resolve("ca-key.aside"));
            r = MysqlSharedCerts.remove();
            check("the CA's key missing: nothing revoked, the stores kept, said (" + r + ")", r != null && r.startsWith("NOT done")
                    && r.contains("Debezium's stores of before kept") && Files.isRegularFile(ks, LinkOption.NOFOLLOW_LINKS)
                    && !MysqlCrl.revoked().contains(deb2));
            Files.move(base.resolve("ca-key.aside"), ssl.resolve("ca-key.pem"));
            Files.createDirectory(blocker);
            r = MysqlSharedCerts.remove();
            check("not revoked: kept marked for the next start, the stores removed (" + r + ")", r != null && r.startsWith("NOT all revoked")
                    && !Files.exists(ks, LinkOption.NOFOLLOW_LINKS) && !MysqlCrl.revoked().contains(deb2)
                    && MysqlCrl.exposed().size() == 1 && MysqlCrl.exposed().get(0).getFileName().toString().equals("exposed-" + deb2 + ".pem"));
            Files.delete(blocker);
            r = MysqlSharedCerts.remove();
            check("  the next start: revoked from its mark (" + r + ")", MysqlCrl.revoked().contains(deb2) && MysqlCrl.exposed().isEmpty());
            delete(debezium);
            Files.createDirectories(debezium);
            String deb3 = cert(ssl, debezium, "debezium");
            Files.writeString(ks, "a keystore");
            Files.createDirectory(blocker);
            Files.createDirectory(markBlocker);
            r = MysqlSharedCerts.remove();
            check("neither revoked nor marked: the stores kept, said (" + r + ")", r != null && r.startsWith("NOT all revoked")
                    && r.contains("Debezium's stores of before kept") && Files.isRegularFile(ks, LinkOption.NOFOLLOW_LINKS)
                    && !MysqlCrl.revoked().contains(deb3));
            Files.delete(blocker);
            Files.delete(markBlocker);
            r = MysqlSharedCerts.remove();
            check("  the next start: revoked, the stores removed (" + r + ")", r != null && !r.startsWith("NOT") && MysqlCrl.revoked().contains(deb3)
                    && !Files.exists(ks, LinkOption.NOFOLLOW_LINKS));
            delete(ssl.resolve("clients"));

            System.out.println("\n== 9. At the start ==");
            List<LogRecord> lines = new ArrayList<>();
            Handler h = new Handler() {
                @Override public void publish(LogRecord rec) { lines.add(rec); }
                @Override public void flush() {}
                @Override public void close() {}
            };
            Logger logger = Logger.getLogger(MysqlSharedCerts.class.getName());
            logger.addHandler(h);
            try {
                MysqlSharedCerts.afterAccountsAtBoot();
                MysqlSharedCerts.storesAtBoot();
                check("nothing to do: silent", lines.isEmpty());
                Files.createDirectory(client);
                Files.setPosixFilePermissions(client, PosixFilePermissions.fromString("rwxr-xr-x"));
                String bootSerial = cert(ssl, client, "user_boot");
                Files.setPosixFilePermissions(client.resolve("user_boot-cert.pem"), PosixFilePermissions.fromString("rw-r--r--"));
                MysqlSharedCerts.storesAtBoot();
                check("the root part's start: client/ left as it is, not revoked, silent (a site of before still reads it until"
                        + " its own certificate is there)", lines.isEmpty() && Files.isDirectory(client) && !MysqlCrl.revoked().contains(bootSerial));
                String markSerial = cert(ssl, made, "user_boot_mark");
                MysqlCrl.markExposed(Files.readString(made.resolve("user_boot_mark-cert.pem")));
                Path bootStore = Files.writeString(ssl.resolve("debezium-keystore.jks"), "store");
                MysqlSharedCerts.storesAtBoot();
                check("  with Debezium's stores of before: they go, client/ stays, root's and read as before (rwxr-xr-x, rw-r--r--): "
                        + describe(client) + ", " + describe(client.resolve("user_boot-cert.pem")),
                        lines.size() == 1 && !Files.exists(bootStore, LinkOption.NOFOLLOW_LINKS) && describe(client).equals("root:wheel rwxr-xr-x")
                        && describe(client.resolve("user_boot-cert.pem")).equals("root:wheel rw-r--r--") && !MysqlCrl.revoked().contains(bootSerial));
                check("  a certificate marked exposed: left marked, not revoked (a site may hold a copy of it)",
                        !MysqlCrl.revoked().contains(markSerial) && MysqlCrl.exposed().size() == 1);
                lines.clear();
                MysqlSharedCerts.afterAccountsAtBoot();
                check("after the accounts: done, one line, INFO, DONE:, client/ revoked and gone, the marked one revoked", lines.size() == 1
                        && lines.get(0).getLevel() == Level.INFO && lines.get(0).getMessage().startsWith("[MysqlSharedCerts] DONE: ")
                        && MysqlCrl.revoked().contains(bootSerial) && !Files.exists(client, LinkOption.NOFOLLOW_LINKS)
                        && MysqlCrl.revoked().contains(markSerial) && MysqlCrl.exposed().isEmpty());
                Files.createDirectory(client);
                Files.setPosixFilePermissions(client, PosixFilePermissions.fromString("rwxr-xr-x"));
                cert(ssl, client, "user_boot2");
                Files.setPosixFilePermissions(client.resolve("user_boot2-key.pem"), PosixFilePermissions.fromString("rw-r--r--"));
                Files.move(ssl.resolve("ca-key.pem"), base.resolve("ca-key.aside"));
                MysqlSharedCerts.afterAccountsAtBoot();
                check("not done: a warning", lines.size() == 2 && lines.get(1).getLevel() == Level.WARNING
                        && lines.get(1).getMessage().startsWith("[MysqlSharedCerts] NOT done"));
                check("  client/ kept, but root's alone now: rwx------, its key rw-------: " + describe(client) + ", "
                        + describe(client.resolve("user_boot2-key.pem")), describe(client).equals("root:wheel rwx------")
                        && describe(client.resolve("user_boot2-key.pem")).equals("root:wheel rw-------"));
                Files.move(base.resolve("ca-key.aside"), ssl.resolve("ca-key.pem"));
                MysqlSharedCerts.afterAccountsAtBoot();
                check("  the next start: revoked and removed", lines.size() == 3 && !Files.exists(client, LinkOption.NOFOLLOW_LINKS));
            } finally {
                logger.removeHandler(h);
            }
            String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
            int move = start.indexOf("MysqlServerCertMove.ensureAtBoot();"), shared2 = start.indexOf("MysqlSharedCerts.storesAtBoot();"),
                    crl = start.indexOf("MysqlCrl.ensureAtBoot();"), dir = start.indexOf("MysqlSslDir.ensureAtBoot();");
            check("at every start: Debezium's stores after the folder made root's and MySQL's own certificate put back, before the CRL"
                    + " is applied; client/ never there", dir >= 0 && move > dir && shared2 > move && crl > shared2
                    && !start.contains("MysqlSharedCerts.remove") && !start.contains("afterAccountsAtBoot();"));
            String grants = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteUserGrants.java"));
            String thread = grants.substring(grants.indexOf("public static void startAtBoot(boolean awaitWorkPart)"));
            thread = thread.substring(0, thread.indexOf("\n    }\n"));
            String work = grants.substring(grants.indexOf("private static void grantsAndAccounts(boolean awaitWorkPart)"));
            work = work.substring(0, work.indexOf("\n    }\n"));
            check("client/ at the end of SiteUserGrants' thread, after MySQL's accounts, in a finally: at the same start whatever"
                    + " happened to them", thread.indexOf("grantsAndAccounts(awaitWorkPart);") > 0
                    && thread.indexOf("} finally {") > thread.indexOf("grantsAndAccounts(awaitWorkPart);")
                    && thread.indexOf("MysqlSharedCerts.afterAccountsAtBoot();") > thread.indexOf("} finally {")
                    && work.contains("MysqlAccounts.atBoot(used);") && !work.contains("afterAccountsAtBoot"));
            boolean writes = false;
            try (Stream<Path> s = Files.walk(Path.of("src/main/java"))) {
                for (Path p : s.filter(q -> q.toString().endsWith(".java")).toList()) {
                    String t = Files.readString(p);
                    if (!p.getFileName().toString().equals("MysqlSharedCerts.java")
                            && (t.contains("resolve(\"client\")") || t.contains("\"/client/\"") || t.contains("+ \"/client\"")))
                        writes = true;
                }
            }
            check("  nothing else in the panel names client/ any more", !writes);
        } finally {
            MysqlSslDir.dir = keep;
            MysqlSharedCerts.crlApply = keepApply;
            delete(base);
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
