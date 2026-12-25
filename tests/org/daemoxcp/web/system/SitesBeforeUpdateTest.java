package org.daemoxcp.web.system;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.json.JSONArray;

/**
 * SitesBeforeUpdate: the move from FreeBSD Web Panel, whose sites read its shared client certificate
 * (MYSQL-ACCOUNT-CERTS.md 3.6, 19/12/2026).
 *
 * A site that does not name it: nothing to prepare. One whose file names both its own folder and the shared one, with
 * one of the panel's accounts: ready, its account given. Not ready: a second file naming only the shared one, an account
 * that is not the panel's, no account at all (the CA's copy is not one), an account named by two sites (both not
 * ready). Never read: a link to a file or a folder outside, a binary file, one larger than 1 MiB, the panel's own
 * folders of a site; a site past its limits is not ready. The report says names only, never a line of a file. The
 * accounts read from a copy of the panel's database (its file untouched), none when it has no table, none read when
 * there is no database. The command line: 0 ready with the pairs written, 3 not ready with nothing written, 2 when it
 * cannot be done (a link given as its file included). At the first start: each account of the update's file given its
 * site when it is the panel's, has none and the site is the panel's; the rest said; the file removed once done, kept when
 * the list could not be changed, removed unread when it is a link or someone else's; silent without it. In the sources:
 * Main runs the check before anything else, and the start gives the sites before it writes the accounts.
 *
 * The folders the owner names with --own-cert-after (20/12/2026): one outside the sites that names the shared
 * certificate no longer stops, and is said with what follows after the update; a name that is no such folder (none by
 * it, a folder of copies only, a site) stops, and so does a site not ready whatever is named. On the command line a
 * wrong word, a name that is a path, a hidden or a long one, or too many: 2.
 *
 * The accounts no site names (24/12/2026): each stops, a site that never used a certificate included, until the site that
 * uses it names mysql_tls/<user>.pem or the owner names it with --account-after; a name that is no such account stops.
 *
 * Run as root on the FreeBSD machine (a file of another user's is made with chown); it never touches the panel.
 */
public class SitesBeforeUpdateTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String OLD = "/home/panel/configurations_files/mysql/ssl/client/client-cert.pem";
    static final String SECRET = "a-password-nobody-may-read";

    static Path write(Path p, String text) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        return p;
    }

    /** A site's configuration: the shared certificate, and its own copy when it names one. */
    static String config(String own) {
        return "<?php\n$pass = '" + SECRET + "';\n$old = '" + OLD + "';\n"
                + (own == null ? "" : "$own = __DIR__ . '/../mysql_tls/" + own + ".pem';\n");
    }

    static void delete(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
        }
    }

    static void db(Path file, List<String> users, boolean table) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement st = c.createStatement()) {
            if (!table) {
                st.executeUpdate("CREATE TABLE impostazioni (id INTEGER)");
                return;
            }
            st.executeUpdate("CREATE TABLE mysql_users (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL, password TEXT NOT NULL,"
                    + " database_name TEXT NOT NULL, description TEXT, created_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
            for (String u : users) st.executeUpdate("INSERT INTO mysql_users (username, password, database_name) VALUES ('" + u + "', 'x', 'db_" + u + "')");
            st.executeUpdate("INSERT INTO mysql_users (username, password, database_name) VALUES ('bad name', 'x', 'db')");
        }
    }

    /** openssl, in a folder of the test's: a CA, and certificates it signs or another CA signs. */
    static void openssl(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("/usr/bin/openssl"));
        cmd.addAll(List.of(args));
        Process pr = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(pr.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (pr.waitFor() != 0) throw new IllegalStateException("openssl " + args[0] + ": " + out);
    }

    static void ca(Path dir, String name) throws Exception {
        openssl(dir, "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", name + ".key", "-out", name + ".pem",
                "-subj", "/CN=" + name, "-days", "2", "-addext", "basicConstraints=critical,CA:TRUE");
    }

    static void client(Path dir, String ca, String name) throws Exception {
        openssl(dir, "req", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", name + ".key", "-out", name + ".csr",
                "-subj", "/CN=" + name + "/O=Panel/C=IT");
        openssl(dir, "x509", "-req", "-in", name + ".csr", "-CA", ca + ".pem", "-CAkey", ca + ".key", "-CAcreateserial", "-out", name + ".pem", "-days", "2");
    }

    static String sha(Path p) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("sitesbefore");
        Path keepData = SitesBeforeUpdate.dataDir;
        SitesBeforeUpdate.Setter keepSetter = SitesBeforeUpdate.setter;
        SitesBeforeUpdate.Placer keepPlacer = SitesBeforeUpdate.placer;
        var keepPanel = MysqlAccounts.panel;
        var keepSites = MysqlAccounts.sites;
        int keepEntries = SitesBeforeUpdate.maxEntries;
        try {
            Path panel = Files.createDirectory(base.resolve("panel"));
            Path vhosts = Files.createDirectories(panel.resolve(VirtualHost.VHOSTS_IN_PANEL));
            Path outside = Files.createDirectory(base.resolve("outside"));
            write(outside.resolve("config.php"), config(null));
            Set<String> accounts = Set.of("u_ready", "u_half", "u_twice", "u_deep", "u_mixed", "ca_user");
            for (String s : List.of("plain.example", "ready.example", "half.example", "nouser.example", "unknown.example", "mixed.example",
                    "twice1.example", "twice2.example", "hidden.example", "deep.example"))
                write(vhosts.resolve(s + ".conf"), "server { server_name " + s + "; }\n");
            write(vhosts.resolve("ready.example.conf.backup-1"), "old");
            write(panel.resolve("plain.example/public_html/index.php"), "<?php echo 'hello';\n");
            write(panel.resolve("ready.example/public_html/config.php"), config("u_ready") + "$ca = '/mysql_tls/ca.pem';\n");
            write(panel.resolve("half.example/public_html/config.php"), config("u_half"));
            write(panel.resolve("half.example/public_html/config.php.bak"), config(null));
            write(panel.resolve("nouser.example/public_html/config.php"), config("ca"));
            write(panel.resolve("unknown.example/public_html/config.php"), config("u_unknown"));
            write(panel.resolve("mixed.example/public_html/config.php"), config("u_mixed") + "$other = 'mysql_tls/u_stranger.pem';\n");
            write(panel.resolve("twice1.example/public_html/config.php"), config("u_twice"));
            write(panel.resolve("twice2.example/app/db.php"), config("u_twice"));
            // Not read: a link to a file and one to a folder outside, a binary file, a larger one, the panel's own folders.
            Path hidden = Files.createDirectories(panel.resolve("hidden.example/public_html"));
            Files.createSymbolicLink(hidden.resolve("config.php"), outside.resolve("config.php"));
            Files.createSymbolicLink(hidden.resolve("linked"), outside);
            Files.write(hidden.resolve("image.png"), ("\0PNG" + config(null)).getBytes(StandardCharsets.ISO_8859_1));
            write(hidden.resolve("big.sql"), config(null) + "#".repeat((int) SitesBeforeUpdate.MAX_FILE));
            for (String f : List.of("logs", "site_logs", "tmp", "filemanager_backups", "mysql_tls"))
                write(panel.resolve("hidden.example/" + f + "/old.txt"), config(null));
            // Deep inside, both in one file and the account in another.
            write(panel.resolve("deep.example/a/b/c/d/settings.ini"), "cert=" + OLD + "\nown=mysql_tls/\n");
            write(panel.resolve("deep.example/a/b/user.php"), "$u = 'mysql_tls/u_deep.pem';\n");

            System.out.println("== 1. The sites read ==");
            SitesBeforeUpdate.Result r = SitesBeforeUpdate.check(panel, VirtualHost.inventoryRead(vhosts), accounts);
            Map<String, SitesBeforeUpdate.Site> by = new LinkedHashMap<>();
            for (SitesBeforeUpdate.Site s : r.sites()) by.put(s.name(), s);
            check("every site of the virtual hosts read, the backup copy of a configuration not one", by.size() == 10 && !by.containsKey("ready.example.conf"));
            check("a site that does not name it: nothing to prepare", !by.get("plain.example").uses() && r.ready(by.get("plain.example")));
            SitesBeforeUpdate.Site ready = by.get("ready.example");
            check("both in one file, one of the panel's accounts: ready, its account (the CA's copy not one)", ready.uses() && r.ready(ready)
                    && ready.accounts().equals(Set.of("u_ready")) && ready.unknown().isEmpty() && ready.naming().equals(List.of("public_html/config.php")));
            SitesBeforeUpdate.Site half = by.get("half.example");
            check("a second file naming only the shared one: not ready, that file said", !r.ready(half)
                    && half.notOwn().equals(List.of("public_html/config.php.bak")) && half.naming().size() == 2);
            check("only the CA's copy named: no account, not ready", !r.ready(by.get("nouser.example")) && by.get("nouser.example").accounts().isEmpty());
            check("an account that is not the panel's: not ready", !r.ready(by.get("unknown.example"))
                    && by.get("unknown.example").unknown().equals(Set.of("u_unknown")));
            check("one of the panel's accounts and one that is not: not ready", !r.ready(by.get("mixed.example"))
                    && by.get("mixed.example").accounts().equals(Set.of("u_mixed")) && by.get("mixed.example").unknown().equals(Set.of("u_stranger")));
            check("an account named by two sites: both not ready", !r.ready(by.get("twice1.example")) && !r.ready(by.get("twice2.example"))
                    && r.twice().get("u_twice").equals(List.of("twice1.example", "twice2.example")));
            check("links to a file and to a folder outside, a binary file, a larger one, the panel's own folders: never read",
                    !by.get("hidden.example").uses());
            SitesBeforeUpdate.Site deep = by.get("deep.example");
            check("deep inside, both in one file and the account in another: ready", r.ready(deep) && deep.accounts().equals(Set.of("u_deep")));
            check("not ready as a whole", !r.ready());
            check("the pairs: only the accounts of the ready sites", r.pairs().equals(Map.of("u_ready", "ready.example", "u_deep", "deep.example")));

            System.out.println("\n== 2. What is said ==");
            String said = String.join("\n", SitesBeforeUpdate.report(r));
            System.out.println(said.replaceAll("(?m)^", "    | "));
            check("each site that uses it, ready or NOT READY", said.contains("  ready.example: ready, its account u_ready")
                    && said.contains("  half.example: NOT READY") && said.contains("public_html/config.php.bak: names the shared certificate, and not mysql_tls/")
                    && said.contains("u_unknown is not one of the panel's MySQL accounts") && said.contains("names no mysql_tls/<user>.pem")
                    && said.contains("u_twice is named by twice1.example and twice2.example too"));
            check("  the sites that do not use it not named", !said.contains("plain.example") && !said.contains("hidden.example"));
            check("  never a line of a file: no password, no assignment", !said.contains(SECRET) && !said.contains("$pass") && !said.contains("<?php"));
            check("  what to do, and where it is written", said.contains("NOT READY: change each site above") && said.contains("tools/upgrade/README.md"));
            check("nothing uses it: said so", String.join("\n", SitesBeforeUpdate.report(new SitesBeforeUpdate.Result(List.of(by.get("plain.example")), Map.of(), List.of())))
                    .startsWith("No site names"));

            System.out.println("\n== 2b. Copies of a client certificate, and the folders outside the sites ==");
            Path certs = Files.createDirectory(base.resolve("certs"));
            ca(certs, "MySQL_CA");
            ca(certs, "Other_CA");
            client(certs, "MySQL_CA", "alpha_user");
            client(certs, "Other_CA", "stranger");
            String clientPem = Files.readString(certs.resolve("alpha_user.pem")), caPem = Files.readString(certs.resolve("MySQL_CA.pem"));
            Path panel2 = Files.createDirectory(base.resolve("panel2"));
            Path vhosts2 = Files.createDirectories(panel2.resolve(VirtualHost.VHOSTS_IN_PANEL));
            write(panel2.resolve(SitesBeforeUpdate.CA_FILE), caPem);
            for (String s : List.of("copy.example", "copyready.example", "otherca.example", "caonly.example", "embedded.example"))
                write(vhosts2.resolve(s + ".conf"), "server { server_name " + s + "; }\n");
            String php = "<?php\n$d = dirname(__DIR__) . '/dbcert';\n$m->ssl_set(\"$d/key.pem\", \"$d/cert.pem\", \"$d/ca.pem\", null, null);\n";
            write(panel2.resolve("copy.example/dbcert/cert.pem"), clientPem);
            write(panel2.resolve("copy.example/dbcert/ca.pem"), caPem);
            write(panel2.resolve("copy.example/public_html/db.php"), php);
            write(panel2.resolve("copyready.example/dbcert/cert.pem"), clientPem);
            write(panel2.resolve("copyready.example/public_html/db.php"), php + "$own = '/home/panel/copyready.example/mysql_tls/u_copy.pem';\n");
            write(panel2.resolve("otherca.example/dbcert/cert.pem"), Files.readString(certs.resolve("stranger.pem")));
            write(panel2.resolve("caonly.example/dbcert/ca.pem"), caPem);
            write(panel2.resolve("embedded.example/public_html/config.php"), "<?php\n$cert = \"" + clientPem + "\";\n");
            write(panel2.resolve("program/serverbuild/appsettings.json"), "{ \"MySql\": { \"SslCert\": \"" + OLD + "\" } }\n");
            write(panel2.resolve("certbackup/client-cert.pem"), clientPem);
            write(panel2.resolve("install_scripts/setup.sh"), "cp " + OLD + " /tmp\n");
            write(panel2.resolve(Product.SLUG + ".old/x.txt"), OLD);
            write(panel2.resolve("quiet/readme.txt"), "nothing here\n");
            Files.createSymbolicLink(panel2.resolve("linked"), panel.resolve("half.example"));
            Set<String> accounts2 = Set.of("u_copy");
            SitesBeforeUpdate.Result r2 = SitesBeforeUpdate.check(panel2, VirtualHost.inventoryRead(vhosts2), accounts2);
            Map<String, SitesBeforeUpdate.Site> by2 = new LinkedHashMap<>();
            for (SitesBeforeUpdate.Site s : r2.sites()) by2.put(s.name(), s);
            SitesBeforeUpdate.Site copy = by2.get("copy.example");
            check("a copy of a client certificate of MySQL's CA, no account named: it uses one, not ready (" + copy.copies() + ")", copy.uses()
                    && copy.copies().equals(List.of("dbcert/cert.pem")) && copy.naming().isEmpty() && copy.accounts().isEmpty() && !r2.ready(copy));
            check("a copy, and the code naming mysql_tls/<user>.pem: ready, its account", r2.ready(by2.get("copyready.example"))
                    && by2.get("copyready.example").uses() && by2.get("copyready.example").accounts().equals(Set.of("u_copy")));
            check("a certificate of another CA, a copy of the CA alone: nothing to prepare", !by2.get("otherca.example").uses()
                    && !by2.get("caonly.example").uses());
            check("a certificate written inside a file of code: a copy", by2.get("embedded.example").copies().equals(List.of("public_html/config.php")));
            List<String> outsideNames = r2.outside().stream().map(SitesBeforeUpdate.Site::name).toList();
            check("outside the sites: the folders that name it or hold a copy, not the panel's own, not one of the new jar's, not a link, not one"
                    + " without either (" + outsideNames + ")", outsideNames.equals(List.of("certbackup", "program")));
            SitesBeforeUpdate.Site program = r2.outside().get(1), backup = r2.outside().get(0);
            check("  a folder whose file names the shared certificate stops the update; one that holds a copy is only said",
                    r2.stops(program) && program.naming().equals(List.of("serverbuild/appsettings.json"))
                    && !r2.stops(backup) && backup.copies().equals(List.of("client-cert.pem")));
            SitesBeforeUpdate.Result r2a = SitesBeforeUpdate.check(panel2, VirtualHost.inventoryRead(vhosts2), accounts2, Set.of("program"));
            check("  named with --own-cert-after while a site is not ready: the folder no longer stops, the whole still not ready",
                    !r2a.stops(r2a.outside().get(1)) && r2a.later().equals(List.of("program")) && r2a.wrongAfter().isEmpty() && !r2a.ready());
            String said2 = String.join("\n", SitesBeforeUpdate.report(r2));
            System.out.println(said2.replaceAll("(?m)^", "    | "));
            check("said: the copies, the folders outside, what to do for each; never a certificate's text",
                    said2.contains("dbcert/cert.pem: a client certificate of MySQL's CA, revoked at the first start")
                    && said2.contains("Outside the panel's sites") && said2.contains("  program: NOT READY")
                    && said2.contains("serverbuild/appsettings.json: names the shared certificate: no account opens with it after the update")
                    && said2.contains("  certbackup: said only") && said2.contains("certificate of its own from the SSL page")
                    && !said2.contains("BEGIN CERTIFICATE") && !said2.contains("copyready.example: NOT"));
            check("not ready as a whole", !r2.ready());
            delete(panel2.resolve("program"));
            for (String s : List.of("copy", "embedded")) {
                delete(panel2.resolve(s + ".example"));
                Files.delete(vhosts2.resolve(s + ".example.conf"));
            }
            SitesBeforeUpdate.Result r3 = SitesBeforeUpdate.check(panel2, VirtualHost.inventoryRead(vhosts2), accounts2);
            check("the program's line and the sites not ready gone: ready, the folder of copies still said, the pairs of the ready site",
                    r3.ready() && r3.outside().size() == 1 && r3.pairs().equals(Map.of("u_copy", "copyready.example"))
                    && String.join("\n", SitesBeforeUpdate.report(r3)).contains("Every site that uses it names its own certificate as well: ready."));
            write(panel2.resolve("program/serverbuild/appsettings.json"), "{ \"MySql\": { \"SslCert\": \"" + OLD + "\" } }\n");
            SitesBeforeUpdate.Result r4 = SitesBeforeUpdate.check(panel2, VirtualHost.inventoryRead(vhosts2), accounts2);
            String said4 = String.join("\n", SitesBeforeUpdate.report(r4));
            check("every site ready, the program's line back: not ready, for it alone", !r4.ready() && r4.sites().stream().allMatch(r4::ready)
                    && said4.contains("NOT READY: what reads the shared certificate outside the sites") && !said4.contains("NOT READY: change each site"));

            System.out.println("\n== 2c. A folder outside the sites the owner gives a certificate of its own after the update ==");
            SitesBeforeUpdate.Result r5 = SitesBeforeUpdate.check(panel2, VirtualHost.inventoryRead(vhosts2), accounts2, Set.of("program"));
            String said5 = String.join("\n", SitesBeforeUpdate.report(r5));
            System.out.println(said5.replaceAll("(?m)^", "    | "));
            check("every site ready, the program named with --own-cert-after: ready, the same pairs", r5.ready()
                    && r5.later().equals(List.of("program")) && r5.pairs().equals(Map.of("u_copy", "copyready.example")));
            check("  said: the folder as chosen, its file, what follows after the update, where to read; not NOT READY",
                    said5.contains("  program: after the update, as you chose (--own-cert-after)")
                    && said5.contains("serverbuild/appsettings.json: names the shared certificate: stops reaching MySQL at the update, until it"
                            + " uses a certificate of its own")
                    && said5.contains("After the update, program stops reaching MySQL until it uses a certificate of its own for its MySQL"
                            + " account, from the SSL page") && said5.contains("Every site that uses it names its own certificate as well: ready.")
                    && !said5.contains("NOT READY") && said5.contains("  certbackup: said only"));
            for (Set<String> wrong : List.of(Set.of("program", "prgram"), Set.of("program", "certbackup"), Set.of("program", "copyready.example"))) {
                SitesBeforeUpdate.Result rw = SitesBeforeUpdate.check(panel2, VirtualHost.inventoryRead(vhosts2), accounts2, wrong);
                String n = wrong.stream().filter(x -> !x.equals("program")).findFirst().orElseThrow();
                String saidW = String.join("\n", SitesBeforeUpdate.report(rw));
                check("  a second name that is " + (n.equals("prgram") ? "no folder" : n.equals("certbackup") ? "a folder of copies only" : "a site")
                        + " (" + n + "): not ready, said why", !rw.ready() && rw.wrongAfter().equals(List.of(n))
                        && saidW.contains("NOT READY: --own-cert-after " + n + ": no folder by that name outside the panel's sites names the shared"
                                + " certificate") && (!n.contains(".") || saidW.contains(n + " is one of the panel's sites: change its files instead")));
            }
            delete(panel2.resolve("program"));
            SitesBeforeUpdate.Result r6 = SitesBeforeUpdate.check(panel2, VirtualHost.inventoryRead(vhosts2), accounts2, Set.of("program"));
            check("  the folder named, its line gone: not ready, a name that names nothing", !r6.ready() && r6.wrongAfter().equals(List.of("program"))
                    && String.join("\n", SitesBeforeUpdate.report(r6)).contains("NOT READY: --own-cert-after program"));
            Path lone = Files.createDirectory(base.resolve("lone"));
            Files.createDirectories(lone.resolve(VirtualHost.VHOSTS_IN_PANEL));
            write(lone.resolve("tool/settings.ini"), "cert=" + OLD + "\n");
            SitesBeforeUpdate.Result r7 = SitesBeforeUpdate.check(lone, VirtualHost.inventoryRead(lone.resolve(VirtualHost.VHOSTS_IN_PANEL)),
                    Set.of(), Set.of("tool"));
            String said7 = String.join("\n", SitesBeforeUpdate.report(r7));
            check("  no site at all, only a folder named: ready, said so (not \"nothing would stop\")", r7.ready() && said7.endsWith("No site to prepare: ready.")
                    && !said7.contains("Nothing that would stop"));
            check("without MySQL's CA no copy is seen", !SitesBeforeUpdate.scan(panel2.resolve("otherca.example"), "otherca.example", accounts2,
                    null, Instant.now().plusSeconds(60)).uses() && SitesBeforeUpdate.scan(panel2.resolve("copyready.example"), "copyready.example",
                    accounts2, null, Instant.now().plusSeconds(60)).copies().isEmpty());
            check("text that only looks like a certificate: none", !SitesBeforeUpdate.clientOf(MysqlCerts.read(certs.resolve("MySQL_CA.pem")),
                    "-----BEGIN CERTIFICATE-----\nnot base64 at all\n-----END CERTIFICATE-----\n"));

            System.out.println("\n== 2d. The panel's accounts no site names, and sites that never used a certificate ==");
            Path panel3 = Files.createDirectory(base.resolve("panel3"));
            Path vhosts3 = Files.createDirectories(panel3.resolve(VirtualHost.VHOSTS_IN_PANEL));
            for (String s : List.of("socket.example", "static.example")) write(vhosts3.resolve(s + ".conf"), "server { server_name " + s + "; }\n");
            String socketCode = "<?php\n$m = new mysqli('localhost', 'u_socket', '" + SECRET + "', 'db');\n";
            Path socketFile = write(panel3.resolve("socket.example/public_html/db.php"), socketCode);
            write(panel3.resolve("static.example/public_html/index.html"), "hello\n");
            java.util.function.BiFunction<Set<String>, Set<String>, SitesBeforeUpdate.Result> ask = (all, later) ->
                    SitesBeforeUpdate.check(panel3, VirtualHost.inventoryRead(vhosts3), all, Set.of(), later);
            SitesBeforeUpdate.Result s1 = ask.apply(Set.of("u_socket"), Set.of());
            String saidS1 = String.join("\n", SitesBeforeUpdate.report(s1));
            System.out.println(saidS1.replaceAll("(?m)^", "    | "));
            check("a site that connects without encryption, its account named by nobody: not ready, the account said, what to do",
                    !s1.ready() && s1.unnamed().equals(List.of("u_socket")) && s1.pairs().isEmpty() && saidS1.contains("  u_socket: NOT READY")
                    && saidS1.contains("NOT READY: for each account above") && saidS1.contains("--account-after")
                    && !saidS1.contains(": ready") && !saidS1.contains(SECRET));
            Files.writeString(socketFile, socketCode + "$own = '/home/panel/socket.example/mysql_tls/u_socket.pem';\n");
            SitesBeforeUpdate.Result s2 = ask.apply(Set.of("u_socket"), Set.of());
            String saidS2 = String.join("\n", SitesBeforeUpdate.report(s2));
            check("  its code naming mysql_tls/<user>.pem: ready, its account given to the site", s2.ready()
                    && s2.pairs().equals(Map.of("u_socket", "socket.example")) && saidS2.contains("  socket.example: ready, its account u_socket")
                    && !saidS2.contains("NOT READY"));
            SitesBeforeUpdate.Result s3 = ask.apply(Set.of("u_socket", "u_program"), Set.of());
            check("  another account no site names: not ready, for it alone", !s3.ready() && s3.unnamed().equals(List.of("u_program")));
            SitesBeforeUpdate.Result s4 = ask.apply(Set.of("u_socket", "u_program"), Set.of("u_program"));
            String saidS4 = String.join("\n", SitesBeforeUpdate.report(s4));
            check("  the owner naming it with --account-after: ready, said as chosen, no pair for it", s4.ready()
                    && s4.pairs().equals(Map.of("u_socket", "socket.example")) && !saidS4.contains("NOT READY")
                    && saidS4.contains("  u_program: no site names it: after the update, as you chose (--account-after)"));
            for (String n : List.of("u_socket", "u_nobody")) {
                SitesBeforeUpdate.Result w = ask.apply(Set.of("u_socket"), Set.of(n));
                check("  --account-after " + (n.equals("u_socket") ? "an account a site names" : "no account of the panel's") + ": not ready, said why",
                        !w.ready() && w.wrongAccounts().equals(List.of(n)) && String.join("\n", SitesBeforeUpdate.report(w)).contains("NOT READY: --account-after " + n
                                + ": " + (n.equals("u_socket") ? "a site names that account already" : "no MySQL account of the panel's by that name")));
            }
            write(panel3.resolve("static.example/app/db.php"), "$own = 'mysql_tls/u_socket.pem';\n");
            SitesBeforeUpdate.Result s5 = ask.apply(Set.of("u_socket"), Set.of());
            check("  the same account named by a second site: neither ready, no pair", !s5.ready() && s5.pairs().isEmpty()
                    && String.join("\n", SitesBeforeUpdate.report(s5)).contains("u_socket is named by socket.example and static.example too"));
            Files.writeString(panel3.resolve("static.example/app/db.php"), "$own = 'mysql_tls/u_elsewhere.pem';\n");
            check("  a name that is no account of the panel's, in a site without a certificate of before: takes nothing away",
                    ask.apply(Set.of("u_socket"), Set.of()).ready());
            check("  no account at all: ready", ask.apply(Set.of(), Set.of()).ready());

            System.out.println("\n== 3. Limits ==");
            SitesBeforeUpdate.maxEntries = 3;
            SitesBeforeUpdate.Site many = SitesBeforeUpdate.scan(panel.resolve("deep.example"), "deep.example", accounts, Instant.now().plusSeconds(60));
            check("past its files: not read whole, not ready", many.uses() && many.unread() != null && many.unread().contains("more than 3")
                    && !new SitesBeforeUpdate.Result(List.of(many), Map.of(), List.of()).ready());
            SitesBeforeUpdate.maxEntries = keepEntries;
            SitesBeforeUpdate.Site late = SitesBeforeUpdate.scan(panel.resolve("deep.example"), "deep.example", accounts, Instant.now().minusSeconds(1));
            check("past its time: not read whole, not ready", late.unread() != null && late.unread().startsWith("not read within"));
            Path grown = write(base.resolve("grown.php"), config("u_ready") + "#".repeat((int) SitesBeforeUpdate.MAX_FILE));
            Path binary = base.resolve("binary.php");
            Files.write(binary, ("x\0" + config("u_ready")).getBytes(StandardCharsets.ISO_8859_1));
            check("a file larger than 1 MiB when read, a binary one: no text", SitesBeforeUpdate.text(grown) == null && SitesBeforeUpdate.text(binary) == null
                    && SitesBeforeUpdate.text(panel.resolve("ready.example/public_html/config.php")) != null);
            check("no folder: nothing", !SitesBeforeUpdate.scan(panel.resolve("none.example"), "none.example", accounts, Instant.now().plusSeconds(60)).uses());
            Path linkedSite = panel.resolve("linked.example");
            Files.createSymbolicLink(linkedSite, panel.resolve("half.example"));
            check("a link in place of a site's folder: not followed", !SitesBeforeUpdate.scan(linkedSite, "linked.example", accounts, Instant.now().plusSeconds(60)).uses());
            Files.delete(linkedSite);

            System.out.println("\n== 4. The panel's accounts ==");
            Path database = Files.createDirectory(panel.resolve("database"));
            check("no database: none read", SitesBeforeUpdate.accountsOf(database) == null);
            Path old = database.resolve("web_panel.db");
            db(old, List.of("u_ready", "u_half", "u_twice", "u_deep"), true);
            String before = sha(old);
            Set<String> read = SitesBeforeUpdate.accountsOf(database);
            check("the panel of before's: its accounts, a name the panel does not take left out (" + read + ")",
                    read != null && read.equals(Set.of("u_ready", "u_half", "u_twice", "u_deep")));
            check("  read from a copy: its file untouched, nothing left beside it", sha(old).equals(before)
                    && Files.list(database).count() == 1);
            Path other = Files.createDirectory(base.resolve("other-db"));
            db(other.resolve(Product.SLUG + ".db"), List.of(), false);
            check("a database without the table: no account", SitesBeforeUpdate.accountsOf(other) != null && SitesBeforeUpdate.accountsOf(other).isEmpty());

            System.out.println("\n== 5. The command line ==");
            Path file = Files.createFile(base.resolve("pairs.txt"));
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            int code = SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG, panel.toString(), file.toString()}, new PrintStream(o, true));
            check("not ready: 3, said, nothing written", code == 3 && o.toString().contains("NOT READY") && Files.size(file) == 0);
            for (String s : List.of("half", "nouser", "unknown", "mixed", "twice1", "twice2")) {
                delete(panel.resolve(s + ".example"));
                Files.delete(vhosts.resolve(s + ".example.conf"));
            }
            o.reset();
            code = SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG, panel.toString(), file.toString()}, new PrintStream(o, true));
            check("the sites ready, two accounts left without one: 3, both said, nothing written", code == 3 && Files.size(file) == 0
                    && o.toString().contains("  u_half: NOT READY") && o.toString().contains("  u_twice: NOT READY") && !o.toString().contains("u_deep: NOT"));
            Files.delete(old);
            db(old, List.of("u_ready", "u_deep", "u_alone"), true);
            o.reset();
            code = SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG, panel.toString(), file.toString(), SitesBeforeUpdate.ACCOUNT_AFTER, "u_alone"},
                    new PrintStream(o, true));
            check("  an account named with --account-after: 0, said as chosen", code == 0 && o.toString().contains("  u_alone: no site names it"));
            Files.delete(old);
            db(old, List.of("u_ready", "u_deep"), true);
            o.reset();
            code = SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG, panel.toString(), file.toString()}, new PrintStream(o, true));
            check("ready: 0, said, the pairs written (" + Files.readString(file).strip().replace("\n", "; ") + ")", code == 0
                    && o.toString().contains(": ready.") && Files.readString(file).equals("u_deep deep.example\nu_ready ready.example\n"));
            String pairsBefore = Files.readString(file);
            o.reset();
            code = SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG, panel.toString(), file.toString(), SitesBeforeUpdate.AFTER, "nothere"},
                    new PrintStream(o, true));
            check("--own-cert-after a folder that names nothing: 3, said why, nothing written", code == 3
                    && o.toString().contains("NOT READY: --own-cert-after nothere: no folder by that name") && Files.readString(file).equals(pairsBefore));
            write(panel.resolve("tool/app.json"), "{ \"cert\": \"" + OLD + "\" }\n");
            o.reset();
            code = SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG, panel.toString(), file.toString()}, new PrintStream(o, true));
            check("a program's folder naming it: 3", code == 3 && o.toString().contains("  tool: NOT READY") && Files.readString(file).equals(pairsBefore));
            Files.writeString(file, "");
            o.reset();
            code = SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG, panel.toString(), file.toString(), SitesBeforeUpdate.AFTER, "tool"},
                    new PrintStream(o, true));
            check("  the same, named with --own-cert-after: 0, the pairs written, the folder said as chosen", code == 0
                    && Files.readString(file).equals(pairsBefore) && o.toString().contains("  tool: after the update, as you chose")
                    && o.toString().contains("After the update, tool stops reaching MySQL"));
            delete(panel.resolve("tool"));
            List<String[]> wrongWords = new ArrayList<>(List.of(new String[]{SitesBeforeUpdate.AFTER}, new String[]{SitesBeforeUpdate.AFTER, "../x"},
                    new String[]{SitesBeforeUpdate.AFTER, ".hidden"}, new String[]{SitesBeforeUpdate.AFTER, "a/b"}, new String[]{SitesBeforeUpdate.AFTER, ""},
                    new String[]{SitesBeforeUpdate.AFTER, "a b"}, new String[]{SitesBeforeUpdate.AFTER, "x*"}, new String[]{"--other", "x"},
                    new String[]{SitesBeforeUpdate.AFTER, "x".repeat(129)}));
            List<String> tooMany = new ArrayList<>();
            for (int i = 0; i <= SitesBeforeUpdate.AFTERS; i++) tooMany.addAll(List.of(SitesBeforeUpdate.AFTER, "f" + i));
            wrongWords.add(tooMany.toArray(new String[0]));
            for (String w : List.of("", "a b", "a/b", "-x", ".x", "x'y", "x".repeat(33))) wrongWords.add(new String[]{SitesBeforeUpdate.ACCOUNT_AFTER, w});
            wrongWords.add(new String[]{SitesBeforeUpdate.ACCOUNT_AFTER});
            List<String> tooManyAccounts = new ArrayList<>();
            for (int i = 0; i <= SitesBeforeUpdate.ACCOUNTS_AFTER; i++) tooManyAccounts.addAll(List.of(SitesBeforeUpdate.ACCOUNT_AFTER, "u" + i));
            wrongWords.add(tooManyAccounts.toArray(new String[0]));
            boolean allTwo = true;
            for (String[] w : wrongWords) {
                List<String> a = new ArrayList<>(List.of(SitesBeforeUpdate.FLAG, panel.toString(), file.toString()));
                a.addAll(List.of(w));
                ByteArrayOutputStream ow = new ByteArrayOutputStream();
                if (SitesBeforeUpdate.cli(a.toArray(new String[0]), new PrintStream(ow, true)) != 2 || !ow.toString().startsWith("usage:")) {
                    allTwo = false;
                    System.out.println("    not refused: " + String.join(" ", w).replaceAll("x{20,}", "x..."));
                }
            }
            check("--own-cert-after alone, a path, a hidden name, a space, a star, another word, 129 characters, "
                    + (SitesBeforeUpdate.AFTERS + 1) + " names, --account-after with words that are no account's, or too many: 2, the usage", allTwo);
            String[] longest = {SitesBeforeUpdate.FLAG, panel.toString(), file.toString(), SitesBeforeUpdate.AFTER, "x".repeat(128)};
            check("  128 characters taken (then not there: 3)", SitesBeforeUpdate.cli(longest, new PrintStream(new ByteArrayOutputStream())) == 3);
            Path link = base.resolve("pairs-link.txt");
            Files.createSymbolicLink(link, file);
            o.reset();
            check("its file a link: 2, not followed", SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG, panel.toString(), link.toString()},
                    new PrintStream(o, true)) == 2 && Files.readString(file).startsWith("u_deep"));
            check("no such folder, a wrong count of arguments: 2", SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG, base.resolve("none").toString(),
                    file.toString()}, new PrintStream(new ByteArrayOutputStream())) == 2
                    && SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG}, new PrintStream(new ByteArrayOutputStream())) == 2);
            Files.delete(old);
            check("no database: 2", SitesBeforeUpdate.cli(new String[]{SitesBeforeUpdate.FLAG, panel.toString(), file.toString()},
                    new PrintStream(new ByteArrayOutputStream())) == 2);

            System.out.println("\n== 6. At the first start ==");
            Path data = Files.createDirectory(base.resolve("data"));
            SitesBeforeUpdate.dataDir = data;
            List<JSONArray> asked = new ArrayList<>();
            SitesBeforeUpdate.setter = pairs -> {
                asked.add(pairs);
                List<String> out = new ArrayList<>();
                for (int i = 0; i < pairs.length(); i++) out.add(pairs.getJSONObject(i).getString("user"));
                return out;
            };
            Map<String, String> list = new LinkedHashMap<>();
            list.put("u_ready", null);
            list.put("u_deep", null);
            list.put("u_taken", "other.example");
            MysqlAccounts.panel = () -> list;
            MysqlAccounts.sites = () -> List.of("ready.example", "deep.example", "other.example");
            List<LogRecord> lines = new ArrayList<>();
            Handler h = new Handler() {
                @Override public void publish(LogRecord rec) { lines.add(rec); }
                @Override public void flush() {}
                @Override public void close() {}
            };
            Logger logger = Logger.getLogger(SitesBeforeUpdate.class.getName());
            logger.addHandler(h);
            try {
                SitesBeforeUpdate.giveSites();
                check("no file: nothing done, nothing said", asked.isEmpty() && lines.isEmpty());
                Path handoff = write(data.resolve(SitesBeforeUpdate.HANDOFF), "u_ready ready.example\nu_deep deep.example\n");
                SitesBeforeUpdate.giveSites();
                check("each given its site, the file removed, said as DONE", asked.size() == 1 && asked.get(0).length() == 2
                        && !Files.exists(handoff, LinkOption.NOFOLLOW_LINKS) && lines.size() == 1 && lines.get(0).getLevel() == Level.INFO
                        && lines.get(0).getMessage().contains("u_ready to ready.example") && lines.get(0).getMessage().contains("u_deep to deep.example"));
                write(handoff, "u_taken ready.example\nu_none ready.example\nu_deep gone.example\nnot a line at all\nca ready.example\nu_ready ready.example\n");
                SitesBeforeUpdate.giveSites();
                check("one with a site already, one not the panel's, a site not the panel's: not asked, said; a line that is not a pair left out",
                        asked.size() == 2 && asked.get(1).length() == 1 && asked.get(1).getJSONObject(0).getString("user").equals("u_ready")
                        && lines.size() == 2 && lines.get(1).getLevel() == Level.WARNING && lines.get(1).getMessage().contains("u_taken (its site is other.example already)")
                        && lines.get(1).getMessage().contains("u_none (not one of the panel's accounts)")
                        && lines.get(1).getMessage().contains("u_deep (gone.example is not one of the panel's sites)") && !lines.get(1).getMessage().contains("ca "));
                SitesBeforeUpdate.setter = pairs -> List.of();
                write(handoff, "u_ready ready.example\n");
                SitesBeforeUpdate.giveSites();
                check("the list did not take it: said", lines.size() == 3 && lines.get(2).getLevel() == Level.WARNING
                        && lines.get(2).getMessage().contains("u_ready (not changed in the panel's list)"));
                SitesBeforeUpdate.setter = pairs -> { throw new java.io.IOException("the work part did not answer"); };
                write(handoff, "u_ready ready.example\n");
                SitesBeforeUpdate.giveSites();
                check("the list could not be changed: the file kept for the next start, said", Files.isRegularFile(handoff, LinkOption.NOFOLLOW_LINKS)
                        && lines.size() == 4 && lines.get(3).getLevel() == Level.WARNING && lines.get(3).getMessage().contains("tried again at the next start"));
                MysqlAccounts.panel = () -> null;
                SitesBeforeUpdate.giveSites();
                check("the panel's list not read: the file kept, said", Files.isRegularFile(handoff, LinkOption.NOFOLLOW_LINKS) && lines.size() == 5
                        && lines.get(4).getMessage().contains("at the next start"));
                MysqlAccounts.panel = () -> list;
                Files.delete(handoff);
                Path target = write(base.resolve("target.txt"), "u_ready ready.example\n");
                Files.createSymbolicLink(handoff, target);
                int before6 = asked.size();
                SitesBeforeUpdate.giveSites();
                check("a link in its place: removed unread, the file behind it untouched", !Files.exists(handoff, LinkOption.NOFOLLOW_LINKS)
                        && Files.readString(target).equals("u_ready ready.example\n") && asked.size() == before6 && lines.get(5).getLevel() == Level.WARNING);
                write(handoff, "u_ready ready.example\n");
                Files.setOwner(handoff, java.nio.file.FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName("nobody"));
                SitesBeforeUpdate.giveSites();
                check("someone else's: removed unread", !Files.exists(handoff, LinkOption.NOFOLLOW_LINKS) && asked.size() == before6);

                // At each site's isolation (20/12/2026): its accounts' own certificates placed before its own PHP runs.
                List<String> placedPairs = new ArrayList<>();
                SitesBeforeUpdate.placer = (u, site) -> { placedPairs.add(u + " " + site); return null; };
                int seen = lines.size();
                check("no file at the isolation: nothing placed, nothing said", SitesBeforeUpdate.copiesAtIsolation("ready.example").isEmpty()
                        && placedPairs.isEmpty() && lines.size() == seen);
                list.put("u_two", null);
                write(handoff, "u_ready ready.example\nu_deep deep.example\nu_two ready.example\nu_taken ready.example\nu_none ready.example\n");
                List<String> got = SitesBeforeUpdate.copiesAtIsolation("ready.example");
                check("the site's accounts of before placed; another site's, one with another site, one not the panel's not; the file kept"
                                + " for giveSites; said as DONE (" + placedPairs + ")",
                        got.equals(List.of("u_ready", "u_two")) && placedPairs.equals(List.of("u_ready ready.example", "u_two ready.example"))
                                && Files.isRegularFile(handoff, LinkOption.NOFOLLOW_LINKS) && lines.size() == seen + 1
                                && lines.get(seen).getLevel() == Level.INFO && lines.get(seen).getMessage().contains("u_ready, u_two"));
                SitesBeforeUpdate.placer = (u, site) -> {
                    if (u.equals("u_ready")) throw new java.io.IOException("the site's folder is not root's alone");
                    placedPairs.add(u + " " + site);
                    return null;
                };
                placedPairs.clear();
                got = SitesBeforeUpdate.copiesAtIsolation("ready.example");
                check("  one that cannot be placed: said, left to the end of the start, never a warning; the others placed",
                        got.equals(List.of("u_two")) && placedPairs.equals(List.of("u_two ready.example")) && lines.size() == seen + 3
                                && lines.get(seen + 1).getLevel() == Level.INFO && lines.get(seen + 1).getMessage().contains("u_ready's own certificate not placed")
                                && lines.get(seen + 2).getLevel() == Level.INFO);
                MysqlAccounts.panel = () -> null;
                placedPairs.clear();
                SitesBeforeUpdate.placer = (u, site) -> { placedPairs.add(u + " " + site); return null; };
                check("  the panel's list not read: nothing placed, said as left", SitesBeforeUpdate.copiesAtIsolation("ready.example").isEmpty()
                        && placedPairs.isEmpty() && lines.get(lines.size() - 1).getMessage().contains("the panel's accounts not read"));
                MysqlAccounts.panel = () -> list;
                SitesBeforeUpdate.placer = (u, site) -> { throw new IllegalStateException("the CA is not the panel's: it signs no certificate"); };
                check("  the CA not the panel's: nothing placed, said as left", SitesBeforeUpdate.copiesAtIsolation("ready.example").isEmpty()
                        && lines.get(lines.size() - 1).getLevel() == Level.INFO && lines.get(lines.size() - 1).getMessage().contains("signs no certificate"));
                Files.delete(handoff);
                Files.createSymbolicLink(handoff, target);
                placedPairs.clear();
                SitesBeforeUpdate.placer = (u, site) -> { placedPairs.add(u + " " + site); return null; };
                check("  a link in the file's place: removed unread, nothing placed, the file behind it untouched",
                        SitesBeforeUpdate.copiesAtIsolation("ready.example").isEmpty() && placedPairs.isEmpty()
                                && !Files.exists(handoff, LinkOption.NOFOLLOW_LINKS) && Files.readString(target).equals("u_ready ready.example\n"));
            } finally {
                logger.removeHandler(h);
            }
            check("a pair whose names the panel does not take: refused where the list is", refused("[{\"user\":\"a b\",\"site\":\"x.example\"}]")
                    && refused("[{\"user\":\"u\",\"site\":\"../x\"}]") && refused(null));

            System.out.println("\n== 7. In the sources ==");
            String main = Files.readString(Path.of("src/main/java/org/daemoxcp/web/Main.java"));
            int flag = main.indexOf("SitesBeforeUpdate.FLAG.equals(args[0])");
            check("Main: the check before anything else (no folder, no database, no rename)", flag > 0
                    && flag < main.indexOf("createDirectoryIfNotExists(directoryPath)") && flag < main.indexOf("ProductRename.configDatabase()")
                    && flag < main.indexOf("new WebSessions()"));
            String accts = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/MysqlAccounts.java"));
            String boot = accts.substring(accts.indexOf("static void atBoot("));
            check("the start: the sites given before the accounts are written", boot.indexOf("SitesBeforeUpdate.giveSites();") > 0
                    && boot.indexOf("SitesBeforeUpdate.giveSites();") < boot.indexOf("applyAll("));
            String user = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteUser.java"));
            int step4 = user.indexOf("List<String> errors = systemFiles(name, homeDir, !confChanged);");
            int at = user.indexOf("SitesBeforeUpdate.copiesAtIsolation(domain);");
            check("the isolation on the server's PHP: the copies placed once the site's folder is root's, before nginx's reload",
                    step4 > 0 && at > step4 && at < user.indexOf("VirtualHost.Outcome rn = VirtualHost.nginx.reload();", step4)
                            && user.split("copiesAtIsolation\\(", -1).length - 1 == 1);
            String work = Files.readString(Path.of("src/main/java/org/daemoxcp/web/WorkPartMain.java"));
            check("the work part answers root's call", work.contains("SitesBeforeUpdate.CALL, org.daemoxcp.web.system.SitesBeforeUpdate::serve"));
            String dbm = Files.readString(Path.of("src/main/java/org/daemoxcp/web/db/DatabaseManager.java"));
            check("the list: a site given only to an account that has none", dbm.contains("WHERE username = ? AND (site IS NULL OR site = '')"));
        } finally {
            SitesBeforeUpdate.dataDir = keepData;
            SitesBeforeUpdate.setter = keepSetter;
            SitesBeforeUpdate.placer = keepPlacer;
            SitesBeforeUpdate.maxEntries = keepEntries;
            MysqlAccounts.panel = keepPanel;
            MysqlAccounts.sites = keepSites;
            delete(base);
        }
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    static boolean refused(String pairs) {
        try {
            SitesBeforeUpdate.setHere(pairs == null ? null : new JSONArray(pairs));
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }
}
