package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.PanelCertificate;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.util.Shell;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;
import org.daemoxcp.web.handlers.mysql.MysqlConfigApi;
import org.daemoxcp.web.handlers.sql.SqlImportCancel;
import org.daemoxcp.web.handlers.sql.SqlImportStart;
import org.daemoxcp.web.handlers.ssl.FixAllSslPermissionsApi;

/**
 * The root part trusts no stored name (stage 3 of the privilege separation, 27/11/2026). Each check plants a name the
 * way it could have been written before the separation, or by hand, where the root part reads it, and looks at what the
 * root part does with it:
 *
 * <ol>
 *   <li>The virtual hosts' folder: a file named with a character of the shell, a leading "-", a link.</li>
 *   <li>/etc/passwd: a user with the comment of a site and a name that is a path.</li>
 *   <li>The panel's saved name, put into openssl's subject and alternative names.</li>
 *   <li>A site's server_name, put back into nginx's configuration when it is regenerated.</li>
 *   <li>The SQL import: a MySQL user saved as "x;touch ...", a file outside the imports' folder, no CSRF token.</li>
 *   <li>The SSL permissions' fix and the import's cancel without the CSRF token.</li>
 *   <li>MySQL's slow log, in /var/db/mysql (mysql's folder), made a link to a file of root's.</li>
 * </ol>
 *
 * Run as root on the VM, from an empty folder with database/:
 *   (D=$(mktemp -d) && mkdir $D/database && ln -s $PWD/src $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.StoredNamesTest)
 */
public class StoredNamesTest {

    static int failed = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        vhosts();
        siteUsers();
        certificate();
        aliases();
        handlers();
        slowLog();
        Main.dbManager.closeAll();
        OUT.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void vhosts() throws Exception {
        OUT.println("== 1. The virtual hosts' folder ==");
        Path dir = Files.createTempDirectory("stored-vhosts");
        Path saved = VirtualHost.vhosts;
        try {
            Path good = Files.writeString(dir.resolve("site.example.net.conf"), "server { server_name site.example.net; }\n");
            for (String bad : List.of("x;touch -.conf", "-x.conf", "a b.conf", "$(id).conf", "a'b.conf"))
                Files.writeString(dir.resolve(bad), "server { }\n");
            Files.writeString(dir.resolve("site.example.net.conf.backup.1795700000"), "old\n");
            Files.createSymbolicLink(dir.resolve("link.example.net.conf"), good);
            VirtualHost.vhosts = dir;
            List<String> names = VirtualHost.inventory();
            check("only the names the panel gives, a link to somebody's own file too, never a backup (" + names + ")", names.equals(List.of("link.example.net", "site.example.net")));
            check("  exists() agrees: a name with a quote is not a virtual host", VirtualHost.exists("site.example.net")
                    && VirtualHost.exists("link.example.net") && !VirtualHost.exists("a'b"));
        } finally {
            VirtualHost.vhosts = saved;
            deleteTree(dir);
        }
    }

    static void siteUsers() throws Exception {
        OUT.println("\n== 2. A site's user from /etc/passwd ==");
        Path root = Files.createTempDirectory("stored-users");
        Path savedPasswd = SiteUser.passwd, savedPool = SiteUser.pool;
        try {
            Path pool = Files.createDirectory(root.resolve("pool"));
            Path archive = Files.createDirectory(root.resolve("archive"));
            // What "../evil" as a user's name would reach: pool/../evil.conf, outside the pool's folder.
            Path outside = Files.writeString(root.resolve("evil.conf"), "not a pool\n");
            Files.writeString(pool.resolve("site1_example_net.conf"), "[site1_example_net]\n");
            SiteUser.pool = pool;
            SiteUser.passwd = Files.writeString(root.resolve("passwd"),
                    "site1_example_net:*:2001:2001:Panel site example.net:/home/panel/example.net:/usr/sbin/nologin\n"
                    + "../evil:*:2002:2002:Panel site evil.example.net:/nonexistent:/usr/sbin/nologin\n"
                    + "Bad;Name:*:2003:2003:Panel site bad.example.net:/nonexistent:/usr/sbin/nologin\n");
            check("the site's user, with a name the panel gives", SiteUser.siteUserOf("example.net").map(SiteUser.User::name)
                    .orElse("").equals("site1_example_net"));
            check("  a user with the site's comment and a name that is a path, or has ';': not the site's",
                    SiteUser.siteUserOf("evil.example.net").isEmpty() && SiteUser.siteUserOf("bad.example.net").isEmpty());
            String r = SiteUser.removePool("evil.example.net", archive);
            check("  removing that site's pool touches nothing outside the pool's folder (" + r + ")",
                    Files.exists(outside) && Files.list(archive).findAny().isEmpty());
        } finally {
            SiteUser.passwd = savedPasswd;
            SiteUser.pool = savedPool;
            deleteTree(root);
        }
    }

    static void certificate() throws Exception {
        OUT.println("\n== 3. The panel's saved name, put into openssl ==");
        X509Certificate evil = cert(PanelCertificate.generate("evil.example/CN=x,DNS:attacker.example"));
        X509Certificate good = cert(PanelCertificate.generate("panel.example.com"));
        check("a name with / and , : the certificate is made for localhost, no other name added (" + subject(evil) + ")",
                evil != null && "CN=localhost".equals(subject(evil)) && !String.valueOf(evil.getSubjectAlternativeNames()).contains("attacker"));
        check("  a host name: the certificate is made for it (the check's other side)", good != null && "CN=panel.example.com".equals(subject(good))
                && String.valueOf(good.getSubjectAlternativeNames()).contains("panel.example.com"));
        X509Certificate v6 = cert(PanelCertificate.generate("2001:db8::10"));
        check("  an IPv6 address: kept, as an address", v6 != null && String.valueOf(v6.getSubjectAlternativeNames()).contains("2001:db8"));
    }

    static X509Certificate cert(PanelCertificate.Pair p) {
        if (p == null) return null;
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(p.certificate().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return null;
        }
    }

    static String subject(X509Certificate c) {
        return c == null ? "" : c.getSubjectX500Principal().getName();
    }

    static void aliases() {
        OUT.println("\n== 4. A site's server_name, put back into nginx's configuration ==");
        // server_name ends at the first ";", as nginx reads it: the names that are not host names go before it.
        String conf = "server {\n    server_name a.com www.a.com a.com.au *.b.com $(id) a'b {x} a.com;\n}\n";
        String got = new SiteConfig.Settings(SiteConfig.aliasesIn(conf, "a.com"), 0, null, null).aliases();
        check("every other host name, as it was; never the domain itself, nor what is not a host name (" + got + ")",
                got.equals("www.a.com a.com.au *.b.com"));
        check("  no server_name: none", SiteConfig.aliasesIn("server { }", "a.com").isEmpty());
    }

    static void handlers() throws Exception {
        OUT.println("\n== 5. The SQL import ==");
        PrintStream quiet = new PrintStream(OutputStream.nullOutputStream());
        System.setOut(quiet);
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(OUT);
        FakeExchange.cookie = prefix + "=" + sid;
        String csrf = Main.sessionsManager.getCsrfToken(sid);
        // Planted as a page of before could have saved it, or by hand: the panel's own insert does not check.
        Path marker = Path.of("/tmp/stored-name-planted-" + ProcessHandle.current().pid());
        Files.deleteIfExists(marker);
        try (var st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("INSERT INTO mysql_users (username, password, database_name, description) VALUES "
                    + "('x;touch " + marker + ";', 'pw', 'shopdb', ''), ('good_user', 'pw', 'gooddb', '')");
        }
        Path imports = Path.of(new java.io.File(SSLWebServer.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent(), "sql_imports");
        Files.createDirectories(imports);
        Path sql = Files.writeString(imports.resolve("stored-names-test.sql"), "SELECT 1;\n");
        try {
            JSONObject r = start(sql.getFileName().toString(), "shopdb", csrf);
            check("a MySQL user saved as \"x;touch ...\": refused before any command (" + r.optString("error") + ")",
                    r.optInt("status") == 400 && said(r, "server.sqlImport.storedName", java.util.Map.of("database", "shopdb")));
            check("  and nothing ran: no " + marker, !Files.exists(marker));
            r = start("/etc/passwd", "gooddb", csrf);
            check("a file given by a path, outside the imports' folder: refused as no file's name (" + r.optString("error") + ")",
                    r.optInt("status") == 400 && said(r, "server.sqlImport.badName", java.util.Map.of()));
            r = start(sql.toString(), "gooddb", csrf);
            check("  the folder's own file by its whole path (as the list gave it until 06/12/2026): refused the same",
                    r.optInt("status") == 400 && said(r, "server.sqlImport.badName", java.util.Map.of()));
            r = start("../" + imports.getFileName() + "/" + sql.getFileName(), "gooddb", csrf);
            check("  a path with .. out of it: refused", r.optInt("status") == 400);
            r = start("passwd", "gooddb", csrf);
            check("  a name the folder does not have: 404, said by that name (" + r.optString("error") + ")", r.optInt("status") == 404
                    && said(r, "server.sqlImport.fileNotFound", java.util.Map.of("file", "passwd")));
            r = start(sql.getFileName().toString(), "gooddb", "");
            check("no CSRF token: 403, nothing started", r.optInt("status") == 403);
            FakeExchange inBody = new FakeExchange("POST", "/api/sql/import/start", new JSONObject().put("sqlFile", sql.getFileName().toString())
                    .put("database", "gooddb").put("csrf_token", csrf).toString()).withCookie();
            FakeExchange.run(new SqlImportStart(), inBody);
            check("  the token in the body, as the page sent it until 06/12/2026: 403", inBody.status == 403);

            OUT.println("\n== 6. The other changes of state without the token ==");
            FakeExchange cancel = new FakeExchange("POST", "/api/sql/import/cancel", new JSONObject().put("jobId", "none").toString()).withCookie();
            FakeExchange.run(new SqlImportCancel(), cancel);
            check("the import's cancel: 403", cancel.status == 403);
            FakeExchange fix = new FakeExchange("POST", "/api/fix_all_ssl_permissions", "").withCookie();
            FakeExchange.run(new FixAllSslPermissionsApi(), fix);
            check("the SSL permissions' fix for every site: 403", fix.status == 403);
        } finally {
            Files.deleteIfExists(sql);
            Files.deleteIfExists(marker);
        }
    }

    /**
     * The slow log is in /var/db/mysql, which is mysql's: whoever runs as mysql can make it a link to a file of root's.
     * The page reads it and empties it: as mysql, it must neither show nor truncate that file; a real slow log of
     * mysql's is read and emptied (the check's other side). A slow log already there is set aside and put back.
     */
    static void slowLog() throws Exception {
        OUT.println("\n== 7. MySQL's slow log, in mysql's folder ==");
        Path log = Path.of("/var/db/mysql/slow.log");
        boolean mysqlThere = Shell.run(java.time.Duration.ofSeconds(10), "id", "mysql").success();
        if (!"root".equals(System.getProperty("user.name")) || !Files.isDirectory(log.getParent()) || !mysqlThere) {
            OUT.println("  SKIPPED: it needs root, /var/db/mysql and the user mysql (the VM)");
            return;
        }
        Path aside = log.resolveSibling("slow.log.stored-names-test");
        boolean wasThere = Files.exists(log, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (wasThere) Files.move(log, aside);
        Path secret = Files.createTempFile("root-only-", ".txt");
        try {
            Files.writeString(secret, "ROOT ONLY LINE\n");
            Files.setPosixFilePermissions(secret, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            Files.createSymbolicLink(log, secret);
            JSONObject read = mysqlApiGet("slow_log");
            check("a link to a file of root's: its content is not shown (" + read.optString("content").replace("\n", " ").trim() + ")",
                    !read.optString("content").contains("ROOT ONLY LINE"));
            mysqlApiPost("clear_slow_log");
            check("  and emptying it does not truncate that file", Files.readString(secret).equals("ROOT ONLY LINE\n"));

            Files.delete(log);
            Files.writeString(log, "# Query_time: 3.1  slow query\n");
            var mysql = log.getFileSystem().getUserPrincipalLookupService();
            Files.setOwner(log, mysql.lookupPrincipalByName("mysql"));
            check("a real slow log of mysql's: read (the check's other side)", mysqlApiGet("slow_log").optString("content").contains("slow query"));
            mysqlApiPost("clear_slow_log");
            check("  and emptied", Files.size(log) == 0);
        } finally {
            Files.deleteIfExists(log);
            if (wasThere) Files.move(aside, log);
            Files.deleteIfExists(secret);
        }
    }

    static JSONObject mysqlApiGet(String action) throws Exception {
        FakeExchange ex = new FakeExchange("GET", "/mysql_config_api?action=" + action + "&lines=10", null).withCookie();
        FakeExchange.run(new MysqlConfigApi(), ex);
        try { return ex.json(); } catch (Exception e) { return new JSONObject(); }
    }

    static JSONObject mysqlApiPost(String action) throws Exception {
        String sid = FakeExchange.cookie.substring(FakeExchange.cookie.indexOf('=') + 1);
        FakeExchange ex = new FakeExchange("POST", "/mysql_config_api", new JSONObject().put("action", action).toString())
                .withCookie().withToken(Main.sessionsManager.getCsrfToken(sid));
        FakeExchange.run(new MysqlConfigApi(), ex);
        try { return ex.json(); } catch (Exception e) { return new JSONObject(); }
    }

    /** The error is that text, in either language (the handler is called without the language of a request). */
    static boolean said(JSONObject r, String key, java.util.Map<String, ?> params) {
        return List.of("en", "it").stream().anyMatch(l -> r.optString("error").equals(I18n.t(l, key, params)));
    }

    static JSONObject start(String file, String database, String csrf) throws Exception {
        FakeExchange ex = new FakeExchange("POST", "/api/sql/import/start",
                new JSONObject().put("sqlFile", file).put("database", database).toString()).withCookie().withToken(csrf);
        FakeExchange.run(new SqlImportStart(), ex);
        JSONObject r;
        try { r = ex.json(); } catch (Exception e) { r = new JSONObject(); }
        return r.put("status", ex.status);
    }

    static void deleteTree(Path p) throws Exception {
        try (var w = Files.walk(p)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
    }
}
