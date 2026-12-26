package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.daemoxcp.web.util.Shell;

/**
 * MysqlSslDir: the folder of MySQL's certificates must let mysqld in, or MySQL starts without TLS and every SQL import
 * fails (measured on the VM, 25/11/2026). The rule that decides, the fix on real folders (as root, with the mysql group
 * of the system), and the installer that makes the folder right from the start.
 *
 * Run as root on the FreeBSD machine (it changes the group of folders it makes under /tmp); it never touches MySQL nor
 * the real folder.
 */
public class MysqlSslDirTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static PosixFileAttributes attributes(Path p) throws Exception {
        return Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
    }

    static String describe(Path p) throws Exception {
        PosixFileAttributes a = attributes(p);
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }

    /** A folder made by root with this group and these rights. */
    static Path folder(Path base, String name, String group, String rights) throws Exception {
        Path p = Files.createDirectory(base.resolve(name));
        GroupPrincipal g = p.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(group);
        Files.getFileAttributeView(p, PosixFileAttributeView.class).setGroup(g);
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(rights));
        return p;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== Who can enter ==");
        check("root:wheel rwxr-x---, as the installer made it: mysqld cannot enter",
                !MysqlSslDir.mysqlCanEnter("root", "wheel", PosixFilePermissions.fromString("rwxr-x---")));
        check("root:mysql rwxr-x---, as the installer makes it now: it can",
                MysqlSslDir.mysqlCanEnter("root", "mysql", PosixFilePermissions.fromString("rwxr-x---")));
        check("root:wheel rwxr-x--x, after a client certificate (o+x): it can",
                MysqlSslDir.mysqlCanEnter("root", "wheel", PosixFilePermissions.fromString("rwxr-x--x")));
        check("mysql:mysql rwxr-x---, as the panel's SSL settings leave it: it can",
                MysqlSslDir.mysqlCanEnter("mysql", "mysql", PosixFilePermissions.fromString("rwxr-x---")));
        check("mysql:mysql rw-r-x--x: as the owner only the owner's rights count, and it cannot",
                !MysqlSslDir.mysqlCanEnter("mysql", "mysql", PosixFilePermissions.fromString("rw-r-x--x")));
        check("root:mysql rwxr----x: as a member of the group only the group's rights count, and it cannot",
                !MysqlSslDir.mysqlCanEnter("root", "mysql", PosixFilePermissions.fromString("rwxr----x")));

        System.out.println("\n== The fix, on real folders ==");
        Path base = Files.createTempDirectory("mysql-ssl-dir-test");
        Path saved = MysqlSslDir.dir;
        try {
            Path broken = folder(base, "broken", "wheel", "rwxr-x---");
            Files.writeString(broken.resolve("ca-cert.pem"), "certificate");
            MysqlSslDir.dir = broken;
            check("the installer's folder (" + describe(broken) + "): changed", MysqlSslDir.secure());
            check("now root:mysql rwxr-x---: " + describe(broken), describe(broken).equals("root:mysql rwxr-x---"));
            check("the second start finds nothing to do", !MysqlSslDir.secure());
            check("the certificate inside is untouched, mysqld reads it through its group: " + describe(broken.resolve("ca-cert.pem")),
                    Files.readString(broken.resolve("ca-cert.pem")).equals("certificate")
                            && describe(broken.resolve("ca-cert.pem")).equals("root:mysql rw-r--r--"));

            Path closed = folder(base, "closed", "wheel", "rwx------");
            MysqlSslDir.dir = closed;
            check("a folder only root enters: root:mysql rwxr-x---: " + (MysqlSslDir.secure() ? describe(closed) : "unchanged"),
                    describe(closed).equals("root:mysql rwxr-x---"));

            Path open = folder(base, "open", "wheel", "rwxr-x--x");
            MysqlSslDir.dir = open;
            check("a folder with o+x (one passes through it to accounts/) keeps it: " + (MysqlSslDir.secure() ? describe(open) : "unchanged"),
                    describe(open).equals("root:mysql rwxr-x--x"));

            Path target = folder(base, "target", "wheel", "rwxr-x---");
            Path link = Files.createSymbolicLink(base.resolve("link"), target);
            MysqlSslDir.dir = link;
            check("a link in place of the folder is not followed", !MysqlSslDir.secure() && describe(target).equals("root:wheel rwxr-x---"));

            MysqlSslDir.dir = base.resolve("missing");
            check("no folder: nothing to do", !MysqlSslDir.secure());

            // The folder as every save of MySQL's TLS options left it until 28/11/2026 (chown -R mysql:mysql), with what
            // the mysql user could put in it: measured on the VM, a link made root's chmod open a file of root's to all.
            System.out.println("\n== The folder given to mysql, and what mysql put in it ==");
            Path ssl = folder(base, "ssl", "mysql", "rwxr-x---");
            Path decoy = Files.writeString(base.resolve("root-secret"), "secret");
            Files.setPosixFilePermissions(decoy, PosixFilePermissions.fromString("rw-------"));
            for (String f : List.of("ca-cert.pem", "server-cert.pem", "server-key.pem", "ca-key.pem", "server-ext.cnf"))
                Files.writeString(ssl.resolve(f), f);
            Path client = Files.createDirectory(ssl.resolve("client"));
            Files.setPosixFilePermissions(client, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.writeString(client.resolve("client-cert.pem"), "cert");
            Files.setPosixFilePermissions(client.resolve("client-cert.pem"), PosixFilePermissions.fromString("rw-rw-rw-"));
            Files.createSymbolicLink(client.resolve("client-key.pem"), decoy);
            // Each account's own certificate (MysqlAccountCert, 19/12/2026), with what mysql could put there too.
            Path accounts = Files.createDirectory(ssl.resolve("accounts"));
            Path account = Files.createDirectory(accounts.resolve("acct_abc"));
            for (Path d : List.of(accounts, account)) Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.writeString(account.resolve("client.pem"), "certificate and key");
            Files.setPosixFilePermissions(account.resolve("client.pem"), PosixFilePermissions.fromString("rw-rw-rw-"));
            Files.createSymbolicLink(account.resolve("ca.pem"), decoy);
            Path user = Files.createDirectories(ssl.resolve("clients").resolve("user_abc"));
            Files.writeString(user.resolve("user_abc-key.pem"), "key");
            Files.writeString(user.resolve("user_abc-cert.pem"), "cert");
            // The panel's CRL (30/11/2026): what mysqld reads, and OpenSSL's database with the certificates to revoke.
            Files.writeString(ssl.resolve("ca-crl.pem"), "crl");
            Path crl = Files.createDirectory(ssl.resolve("crl"));
            Files.setPosixFilePermissions(crl, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.writeString(crl.resolve("index.txt"), "R\t...");
            Files.writeString(crl.resolve("exposed-DF33.pem"), "cert");
            Files.setPosixFilePermissions(crl.resolve("exposed-DF33.pem"), PosixFilePermissions.fromString("rw-r--r--"));
            Files.createLink(ssl.resolve("le-chain.pem"), decoy);
            Files.createSymbolicLink(ssl.resolve("server-req.pem"), base.resolve("nowhere"));
            try (Stream<Path> s = Files.walk(ssl)) {
                // Everything mysql's, as chown -R left it; not the hard link: the file behind it stays root's.
                for (Path q : s.filter(q -> !q.getFileName().toString().equals("le-chain.pem")).toList())
                    Files.getFileAttributeView(q, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                        .setOwner(q.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("mysql"));
            }
            MysqlSslDir.dir = ssl;
            check("changed", MysqlSslDir.secure());
            check("the folder root:mysql rwxr-x--x (o+x: the work part passes through to accounts/): " + describe(ssl),
                    describe(ssl).equals("root:mysql rwxr-x--x"));
            check("what mysqld reads: root:mysql, the certificates 0644, its key 0640",
                    describe(ssl.resolve("ca-cert.pem")).equals("root:mysql rw-r--r--") && describe(ssl.resolve("server-cert.pem")).equals("root:mysql rw-r--r--")
                            && describe(ssl.resolve("server-key.pem")).equals("root:mysql rw-r-----"));
            check("the CA's key root:wheel 0600 (mysqld never needs it): " + describe(ssl.resolve("ca-key.pem")),
                    describe(ssl.resolve("ca-key.pem")).equals("root:wheel rw-------"));
            check("anything else root:wheel 0600: " + describe(ssl.resolve("server-ext.cnf")), describe(ssl.resolve("server-ext.cnf")).equals("root:wheel rw-------"));
            check("the link mysql made in client/ removed, never followed: the file of root's untouched (" + describe(decoy) + ")",
                    !Files.exists(client.resolve("client-key.pem"), LinkOption.NOFOLLOW_LINKS) && describe(decoy).equals("root:wheel rw-------")
                            && Files.readString(decoy).equals("secret"));
            check("the hard link to the file of root's: this name removed, the file untouched",
                    !Files.exists(ssl.resolve("le-chain.pem"), LinkOption.NOFOLLOW_LINKS) && Files.readString(decoy).equals("secret")
                            && ((Number) Files.getAttribute(decoy, "unix:nlink")).intValue() == 1);
            check("a dangling link removed", !Files.exists(ssl.resolve("server-req.pem"), LinkOption.NOFOLLOW_LINKS));
            check("client/ root's, read as before, until MysqlSharedCerts takes it after the accounts: nobody else writes, a site still"
                    + " reads (rwxr-xr-x, rw-r--r--): " + describe(client) + ", " + describe(client.resolve("client-cert.pem")),
                    describe(client).equals("root:wheel rwxr-xr-x") && describe(client.resolve("client-cert.pem")).equals("root:wheel rw-r--r--"));
            check("accounts/ and each account's folder the work part's alone: root:daemoxcp_work rwxr-x---, its files rw-r-----: "
                    + describe(accounts) + ", " + describe(account) + ", " + describe(account.resolve("client.pem")),
                    describe(accounts).equals("root:daemoxcp_work rwxr-x---") && describe(account).equals("root:daemoxcp_work rwxr-x---")
                            && describe(account.resolve("client.pem")).equals("root:daemoxcp_work rw-r-----"));
            check("  the link mysql made in an account's folder removed, never followed",
                    !Files.exists(account.resolve("ca.pem"), LinkOption.NOFOLLOW_LINKS) && describe(decoy).equals("root:wheel rw-------"));
            check("clients/ and each user's folder root:wheel 0700, keys 0600, certificates 0644",
                    describe(ssl.resolve("clients")).equals("root:wheel rwx------") && describe(user).equals("root:wheel rwx------")
                            && describe(user.resolve("user_abc-key.pem")).equals("root:wheel rw-------")
                            && describe(user.resolve("user_abc-cert.pem")).equals("root:wheel rw-r--r--"));
            check("the CRL mysqld reads: root:mysql rw-r--r--: " + describe(ssl.resolve("ca-crl.pem")),
                    describe(ssl.resolve("ca-crl.pem")).equals("root:mysql rw-r--r--"));
            check("crl/, OpenSSL's database, root's alone: rwx------, its files rw-------: " + describe(crl) + ", "
                    + describe(crl.resolve("exposed-DF33.pem")), describe(crl).equals("root:wheel rwx------")
                    && describe(crl.resolve("index.txt")).equals("root:wheel rw-------") && describe(crl.resolve("exposed-DF33.pem")).equals("root:wheel rw-------"));
            check("the second time: nothing to do", !MysqlSslDir.secure());
            check("taken (secure(true), MysqlSharedCerts' step): client/ root's alone, rwx------, its files rw-------: "
                    + describe(client) + ", " + describe(client.resolve("client-cert.pem")), MysqlSslDir.secure(true)
                    && describe(client).equals("root:wheel rwx------") && describe(client.resolve("client-cert.pem")).equals("root:wheel rw-------"));
            check("  and nothing opens it again: the next secure() and secure(true) find nothing to do",
                    !MysqlSslDir.secure() && !MysqlSslDir.secure(true) && describe(client).equals("root:wheel rwx------"));

            System.out.println("\n== Without a work part ==");
            String savedGroup = MysqlSslDir.workGroup;
            try {
                MysqlSslDir.workGroup = "no-such-group-x";
                Path alone = folder(base, "alone", "wheel", "rwxr-x---");
                Path aloneClient = Files.createDirectory(alone.resolve("client"));
                Files.setPosixFilePermissions(aloneClient, PosixFilePermissions.fromString("rwxr-xr-x"));
                Files.writeString(aloneClient.resolve("client-key.pem"), "key");
                Files.setPosixFilePermissions(aloneClient.resolve("client-key.pem"), PosixFilePermissions.fromString("rw-r--r--"));
                Path aloneAccount = Files.createDirectories(alone.resolve("accounts").resolve("acct_abc"));
                Files.setPosixFilePermissions(aloneAccount, PosixFilePermissions.fromString("rwxr-xr-x"));
                Files.writeString(aloneAccount.resolve("client.pem"), "certificate and key");
                Files.setPosixFilePermissions(aloneAccount.resolve("client.pem"), PosixFilePermissions.fromString("rw-r--r--"));
                MysqlSslDir.dir = alone;
                MysqlSslDir.secure(true);
                check("client/ and accounts/ root's alone, rwx------ and rw-------, and nobody passes through the folder: "
                        + describe(aloneClient) + ", " + describe(aloneAccount.resolve("client.pem")) + ", " + describe(alone),
                        describe(aloneClient).equals("root:wheel rwx------") && describe(aloneClient.resolve("client-key.pem")).equals("root:wheel rw-------")
                        && describe(aloneAccount).equals("root:wheel rwx------") && describe(aloneAccount.resolve("client.pem")).equals("root:wheel rw-------")
                        && describe(alone).equals("root:mysql rwxr-x---"));
            } finally {
                MysqlSslDir.workGroup = savedGroup;
            }
        } finally {
            MysqlSslDir.dir = saved;
            try (Stream<Path> s = Files.walk(base)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }

        System.out.println("\n== The installer ==");
        String script = new org.daemoxcp.web.scripts.MysqlScript().getScriptContent();
        int made = script.indexOf("mkdir -p $SSL_DIR\n"), group = script.indexOf("chown root:mysql $SSL_DIR\n"),
                mode = script.indexOf("chmod 750 $SSL_DIR\n"), first = script.indexOf("openssl genrsa");
        check("the folder is made root:mysql 750, before the first certificate",
                made >= 0 && made < group && group < mode && mode < first);
        check("the certificates root:mysql, the server's key 0640, the CA's key root:wheel 0600; no file given to mysql",
                script.contains("chown root:mysql $SSL_DIR/ca-cert.pem $SSL_DIR/server-cert.pem $SSL_DIR/server-key.pem\n")
                        && script.contains("chmod 640 $SSL_DIR/server-key.pem\n") && script.contains("chown root:wheel $SSL_DIR/ca-key.pem\n")
                        && script.contains("chmod 600 $SSL_DIR/ca-key.pem\n") && !script.contains("chown mysql:mysql $SSL_DIR"));
        check("no chown of a folder that does not exist (/home/panel/admin/mysql)", !script.contains("/home/panel/admin/mysql"));

        // The CA's key 0600 from the start (18/12/2026): written with "> $SSL_DIR/ca-key.pem" it was 0644 under the
        // umask 022 of the panel's children until the chmod at the end, readable meanwhile by the group mysql, which
        // enters the folder. With it mysqld could sign a client certificate for any MySQL user.
        String remove = "rm -f $SSL_DIR/ca-key.pem\n";
        String make = "(umask 077 && openssl genrsa -out $SSL_DIR/ca-key.pem 2048)\n";
        check("no key written by the shell (> ...key...): each by openssl's -out or -keyout",
                !java.util.regex.Pattern.compile(">\\s*\\S*key[^\\s]*\\.pem").matcher(script).find());
        check("  the CA's key: the old one removed, then made in a umask 077, before the CA's certificate",
                script.contains(remove + make) && script.indexOf(make) < script.indexOf("-key $SSL_DIR/ca-key.pem"));
        Path keyBase = Files.createTempDirectory("mysql-ca-key-test");
        Path keys = folder(keyBase, "keys", "mysql", "rwxr-x---");
        Path old = Files.writeString(keys.resolve("ca-key.pem"), "old");
        Files.setPosixFilePermissions(old, PosixFilePermissions.fromString("rw-r--r--"));
        // The two lines of the script, run as the installer runs them (umask 022), the folder as SSL_DIR
        Shell.Result lines = Shell.run(java.time.Duration.ofSeconds(120), "/bin/sh", "-c",
                "umask 022; SSL_DIR=\"$1\"; " + remove + make, "sh", keys.toString());
        Path caKey = keys.resolve("ca-key.pem");
        check("  run under the umask 022 over an old key 0644: a new key, 0600 at once (" + describe(caKey) + ")",
                lines.success() && Files.readString(caKey).contains("PRIVATE KEY") && describe(caKey).endsWith(" rw-------"));
        // What it was: the shell's redirection under the same umask (the measure that falsifies the check above)
        Files.delete(caKey);
        Shell.run(java.time.Duration.ofSeconds(120), "/bin/sh", "-c", "umask 022; openssl genrsa 2048 > \"$1\"/ca-key.pem",
                "sh", keys.toString());
        check("  the old way under the same umask: 0644, readable by the group mysql (" + describe(caKey) + ")",
                describe(caKey).endsWith(" rw-r--r--"));
        // The certificate's names (27/12/2026): the installation's had none, and a site that follows the databases page's
        // lines (127.0.0.1, the server's certificate checked) was refused by PHP. The script's own lines, run here.
        int from = script.indexOf("# The CA's private key"), to = script.indexOf("# Root's files: mysqld reads");
        check("the script's lines that make the certificates found", from > 0 && to > from);
        Files.delete(caKey);
        Shell.Result all = Shell.run(java.time.Duration.ofSeconds(180), "/bin/sh", "-c", "umask 022; SSL_DIR=\"$1\"; " + script.substring(from, to),
                "sh", keys.toString());
        String ca = keys.resolve("ca-cert.pem").toString(), server = keys.resolve("server-cert.pem").toString();
        check("  run: a CA and a server certificate, the request and its names removed", all.success() && Files.exists(Path.of(server))
                && !Files.exists(keys.resolve("server-req.pem")) && !Files.exists(keys.resolve("server-ext.cnf")));
        for (String[] name : new String[][]{{"-verify_ip", "127.0.0.1"}, {"-verify_ip", "::1"}, {"-verify_hostname", "localhost"}})
            check("  a client that checks " + name[1] + " takes it", Shell.run(java.time.Duration.ofSeconds(20), "/usr/bin/openssl", "verify",
                    "-CAfile", ca, name[0], name[1], server).success());
        check("  one that checks another address does not (the control)", !Shell.run(java.time.Duration.ofSeconds(20), "/usr/bin/openssl", "verify",
                "-CAfile", ca, "-verify_ip", "198.51.100.7", server).success());
        var made0 = MysqlCerts.read(Path.of(server));
        check("  names(): it has all the names asked for", MysqlSslDir.names(made0, ""));
        check("  names(): not a public address set later, IPv4, IPv6 or a name", !MysqlSslDir.names(made0, "198.51.100.7")
                && !MysqlSslDir.names(made0, "2001:db8::10") && !MysqlSslDir.names(made0, "db.bench.test"));
        // As the installation made it until then: the same request, no names
        String noNames = "openssl req -new -key \"$1\"/server-key.pem -out \"$1\"/r.pem -subj /CN=DaemoxCP-Web-Server && openssl x509 -req -in \"$1\"/r.pem"
                + " -days 30 -CA \"$1\"/ca-cert.pem -CAkey \"$1\"/ca-key.pem -set_serial 01 -out \"$1\"/server-cert.pem";
        Shell.run(java.time.Duration.ofSeconds(60), "/bin/sh", "-c", noNames, "sh", keys.toString());
        check("  one without names, as until 27/12/2026: checked by its CA, refused by its name, names() false",
                Shell.run(java.time.Duration.ofSeconds(20), "/usr/bin/openssl", "verify", "-CAfile", ca, server).success()
                        && !Shell.run(java.time.Duration.ofSeconds(20), "/usr/bin/openssl", "verify", "-CAfile", ca, "-verify_ip", "127.0.0.1", server).success()
                        && !MysqlSslDir.names(MysqlCerts.read(Path.of(server)), ""));
        for (String host : List.of("198.51.100.7", "2001:DB8:0:0::10", "db.bench.test", "127.0.0.1", "::1", "")) {
            Files.writeString(keys.resolve("ext.cnf"), MysqlSslDir.subjectAltName(host) + "\n");
            Shell.run(java.time.Duration.ofSeconds(60), "/bin/sh", "-c", noNames + " -extfile \"$1\"/ext.cnf", "sh", keys.toString());
            check("  made for the public address «" + host + "»: names() true, so the next start has nothing to do",
                    MysqlSslDir.names(MysqlCerts.read(Path.of(server)), host));
        }
        check("  names(): no certificate, false", !MysqlSslDir.names(null, ""));
        String connect = Files.readString(Path.of("src/main/resources/assets/pages/databases.js"));
        check("the databases page's lines check the server's certificate, so its names are needed",
                connect.contains("SSL_VERIFY_SERVER_CERT => true") && connect.contains("MYSQLI_OPT_SSL_VERIFY_SERVER_CERT, true"));
        try (Stream<Path> w = Files.walk(keyBase)) {
            for (Path p : w.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        if (failed > 0) System.exit(1);
    }
}
