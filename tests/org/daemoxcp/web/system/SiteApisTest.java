package org.daemoxcp.web.system;

import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.handlers.files.WebsiteBackupsApi;
import org.daemoxcp.web.handlers.ssl.FixAllSslPermissionsApi;
import org.daemoxcp.web.handlers.vhost.FixPermissionsApi;
import org.daemoxcp.web.handlers.vhost.NginxHealthApi;
import org.daemoxcp.web.handlers.vhost.UpdateVhost;
import org.daemoxcp.web.handlers.vhost.VhostCachingApi;
import org.daemoxcp.web.handlers.vhost.VhostKeyApi;
import org.daemoxcp.web.handlers.vhost.VhostPhpSettingsApi;
import org.daemoxcp.web.handlers.vhost.VhostRegenerateApi;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * The sites' APIs as SITES-OUT-OF-ROOT.md stage 6a made them, with the real handlers: one shape for all (SiteApi), each
 * value refused when it is not right and never cleaned (rule r4), every action with its audit line, the key only on
 * request, the backups named only as the panel names them.
 *
 * <p>The requests go through the handlers with a temporary SQLite database, a real session and the sites in a temporary
 * folder (VirtualHost, SiteUser, the backups' folder and nginx.conf moved there); nginx is a fake that takes everything.
 * Nothing of the server's is read or written.
 *
 * Run it as root from an empty folder containing "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteApisTest)
 */
public class SiteApisTest {

    /**
     * nginx's reload as rc.d does it: its own nginx -t first (reload_precmd), so a refusing test is a refused reload.
     * Until 05/12/2026 the fake reload always succeeded, and a save whose drawn file did not change (nginx -t asked only
     * by the reload) could not be refused at all: the check of that refusal failed with or without a fault.
     */
    static final java.util.function.BooleanSupplier RELOAD = () -> NginxControl.test.get() == null;

    private static int failed = 0;
    static final PrintStream OUT = System.out;
    static String csrf;
    /** nginx's reloads, counted. */
    static int reloads;

    /**
     * acme.sh's user, which its package makes. Without it the test says what it needs and stops (12/12/2026: on a clean
     * install that never had acme.sh it ended in a UserPrincipalNotFoundException that named nothing).
     */
    static java.nio.file.attribute.UserPrincipal acmeUser(Path any) throws java.io.IOException {
        try {
            return any.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(AcmeSh.USER);
        } catch (java.nio.file.attribute.UserPrincipalNotFoundException e) {
            check("run as root on the VM with acme.sh installed (its user " + AcmeSh.USER + "; a site's certificate card installs it)", false);
            OUT.println("\n" + failed + " CHECKS FAILED");
            System.exit(1);
            return null;
        }
    }

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static void write(Path p, String t) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, t);
    }

    /** A request with the session's cookie and, when given, the X-CSRF-Token header. */
    static FakeExchange call(HttpHandler h, String method, String uri, String body, String token) throws Exception {
        FakeExchange ex = new FakeExchange(method, uri, body).withCookie();
        if (token != null) ex.requestHeaders.add("X-CSRF-Token", token);
        return FakeExchange.run(h, ex);
    }

    static FakeExchange post(HttpHandler h, String uri, String body) throws Exception {
        return call(h, "POST", uri, body, csrf);
    }

    /** The audit lines of an action, oldest first: "actor|detail|ip". */
    static List<String> audit(String action) throws Exception {
        List<String> out = new ArrayList<>();
        try (PreparedStatement p = Main.dbManager.get_connection().prepareStatement(
                "SELECT actor, detail, ip FROM audit_log WHERE action = ? ORDER BY id")) {
            p.setString(1, action);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(r.getString(1) + "|" + r.getString(2) + "|" + r.getString(3));
            }
        }
        return out;
    }

    static String last(String action) throws Exception {
        List<String> all = audit(action);
        return all.isEmpty() ? "" : all.get(all.size() - 1);
    }

    /** A refusal as SiteApi gives it: the status, {"success": false, "error": the key's text}, JSON with its charset, never kept. */
    static boolean refused(FakeExchange ex, int status, String key) {
        try {
            return ex.status == status && !ex.json().optBoolean("success", true) && ex.json().optString("error").equals(I18n.tr(key))
                    && "application/json; charset=utf-8".equals(ex.responseHeaders.getFirst("Content-Type"))
                    && "no-store".equals(ex.responseHeaders.getFirst("Cache-Control"));
        } catch (Exception e) {
            return false;
        }
    }

    /** The sites' checker on a folder it cannot read: "no folder" (a file in its place) or a failure, never issues. */
    static boolean checkerSaysNotRead() {
        try {
            JSONObject r = SiteChecker.scan();
            return r.optBoolean("noFolder") && !r.has("issues");
        } catch (RuntimeException e) {
            return true;
        }
    }

    static String mode(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    static final class FakeNginx implements VirtualHost.Nginx {
        @Override public VirtualHost.Outcome probe() { return new VirtualHost.Outcome(true, "ok"); }
        @Override public VirtualHost.Outcome reload() { return new VirtualHost.Outcome(true, ""); }
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        // The audit lines go to the panel's database, in the table the sign-in's start makes (AuthStore): the same one here.
        try (Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS audit_log (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at DATETIME NOT NULL,"
                    + " actor TEXT NOT NULL, action TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '', ip TEXT NOT NULL DEFAULT '')");
        }
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "Admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        FakeExchange.cookie = prefix + "=" + sid;
        csrf = Main.sessionsManager.getCsrfToken(sid);

        Path base = Files.createTempDirectory("site-apis-test");
        VirtualHost.vhosts = base.resolve("vhosts");
        VirtualHost.archive = base.resolve("vhosts_deleted");
        VirtualHost.sites = base;
        SiteUser.sites = base;
        FilesBeingMade.folder = base.resolve("files-being-made");
        SiteUser.vhosts = VirtualHost.vhosts;
        SiteUser.pool = Files.createDirectories(base.resolve("php-fpm.d"));
        SiteUser.passwd = Files.writeString(base.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n");
        SiteLogs.conf = base.resolve("newsyslog-sites.conf");
        SiteLogs.siteConfs = base.resolve("site-logs");
        SiteLogs.cronFile = base.resolve("cron.d/daemoxcp-site-logs");
        VirtualHost.nginx = new FakeNginx();
        CloudflareDns.localAddresses = java.util.Set::of;
        VhostIpv6.kernelHasIpv6 = () -> false;
        java.util.Map<String, String> store = new java.util.HashMap<>();
        SiteConfig.store = new SitePhp.Settings() {
            @Override public String get(String k) { return store.getOrDefault(k, ""); }
            @Override public void set(String k, String v) { store.put(k, v); }
        };
        NginxControl.reload = () -> { reloads++; return RELOAD.getAsBoolean(); };
        NginxControl.test = () -> null;
        // blog: a site with its certificate and key; shop: a site without them; link: a site whose key is a link (to blog's).
        for (String s : List.of("blog.example.com", "shop.example.com", "link.example.com"))
            write(VirtualHost.vhosts.resolve(s + ".conf"), "server {\n    server_name " + s + ";\n}\n");
        Path blogSsl = Files.createDirectories(base.resolve("blog.example.com/ssl"));
        VhostRoutesTest.selfSigned(blogSsl, "blog.example.com");
        String blogKey = Files.readString(blogSsl.resolve("blog.example.com.key"));
        String blogCrt = Files.readString(blogSsl.resolve("blog.example.com.crt"));
        Path linkSsl = Files.createDirectories(base.resolve("link.example.com/ssl"));
        Files.copy(blogSsl.resolve("blog.example.com.crt"), linkSsl.resolve("link.example.com.crt"));
        Files.createSymbolicLink(linkSsl.resolve("link.example.com.key"), blogSsl.resolve("blog.example.com.key"));
        write(base.resolve("blog.example.com/public_html/index.php"), "<?php echo 'site';\n");
        Files.createDirectories(base.resolve("shop.example.com"));

        lines(blogCrt);
        key(blogKey);
        shape();
        regenerate();
        permissions(base);
        phpSettings();
        caching();
        rootOps(base);
        rootReads(base, blogCrt, blogKey);
        update(blogCrt, blogKey, blogSsl);
        backups(base);
        sslPermissions();
        nginxHealth(base);
        checker(base);
        users();
        certificates(base);
        // Before others(): its last check closes the session.
        files(base);
        others(base, blogCrt);
        exceptionTexts();
        sourceRules();

        OUT.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed > 0 ? 1 : 0);
    }

    // ===================== the audit lines' values =====================

    static void lines(String blogCrt) throws Exception {
        OUT.println("\n== SiteAudit: what a line holds ==");
        check("an empty value or none: \"-\"", org.daemoxcp.web.handlers.vhost.SiteAudit.value(null).equals("-")
                && org.daemoxcp.web.handlers.vhost.SiteAudit.value("").equals("-"));
        check("spaces, line ends and other characters: \"?\", so that a value never makes a line of its own",
                org.daemoxcp.web.handlers.vhost.SiteAudit.value("a b\nc\u00e9").equals("a?b?c?"));
        check("at most 120 characters, said cut", org.daemoxcp.web.handlers.vhost.SiteAudit.value("x".repeat(130)).equals("x".repeat(120) + "...")
                && org.daemoxcp.web.handlers.vhost.SiteAudit.value("x".repeat(120)).equals("x".repeat(120)));
        byte[] der = org.daemoxcp.web.security.PemTls.certificates(blogCrt).get(0).getEncoded();
        String sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(der));
        check("a certificate: the SHA-256 of its leaf, 16 digits", org.daemoxcp.web.handlers.vhost.SiteAudit.fingerprint(blogCrt).equals(sha.substring(0, 16)));
        check("  none to read: \"-\"", org.daemoxcp.web.handlers.vhost.SiteAudit.fingerprint("File not found").equals("-")
                && org.daemoxcp.web.handlers.vhost.SiteAudit.fingerprint(null).equals("-"));
    }

    // ===================== the key, on request =====================

    static void key(String blogKey) throws Exception {
        OUT.println("\n== /api/vhost_key: a site's key only on request, with its audit line ==");
        VhostKeyApi api = new VhostKeyApi();
        FakeExchange shown = call(api, "GET", "/api/vhost_key?vhostname=blog.example.com", null, null);
        check("the site's key, as it is (" + shown.status + ")", shown.status == 200 && shown.json().getBoolean("success")
                && shown.json().getString("key").equals(blogKey) && shown.json().getString("site").equals("blog.example.com"));
        check("  never kept by the browser, with its charset", "no-store".equals(shown.responseHeaders.getFirst("Cache-Control"))
                && String.valueOf(shown.responseHeaders.getFirst("Content-Type")).toLowerCase(java.util.Locale.ROOT).contains("charset=utf-8"));
        check("  its audit line: who, the site, success, from where; never the key",
                last("SITE_KEY_SHOWN").equals("Admin|site=blog.example.com success=true|" + FakeExchange.IP)
                        && !String.join("\n", audit("SITE_KEY_SHOWN")).contains("PRIVATE"));
        FakeExchange none = call(api, "GET", "/api/vhost_key?vhostname=shop.example.com", null, null);
        check("a site without a key: 404, said; its line with success=false", none.status == 404
                && none.json().optString("error").equals(I18n.tr("server.vhost.keyMissing")) && !none.json().has("message")
                && last("SITE_KEY_SHOWN").equals("Admin|site=shop.example.com success=false|" + FakeExchange.IP));
        FakeExchange link = call(api, "GET", "/api/vhost_key?vhostname=link.example.com", null, null);
        check("a key that is a link (to another site's key): never followed, 404", link.status == 404 && !link.text().contains("PRIVATE"));
        int lines = audit("SITE_KEY_SHOWN").size();
        for (String no : new String[] { "missing.example.com", "..%2Fblog.example.com", "%20blog.example.com", "blog.example.com%0A" }) {
            FakeExchange n = call(api, "GET", "/api/vhost_key?vhostname=" + no, null, null);
            check("vhostname \"" + no + "\": 404, said as no such site (never as a site without a key), nothing read",
                    refused(n, 404, "server.vhost.notFound") && !n.text().contains("PRIVATE"));
        }
        // A name not well encoded (%zz) never reaches a page: the server refuses its request line first, and
        // SiteApi.param's own answer to it (none) is checked in SiteHttpsTest.
        for (String q : new String[] { "?vhostname=", "" })
            check("\"" + q + "\": no name, 400, said (until 06/12/2026 a 404), nothing read",
                    refused(call(api, "GET", "/api/vhost_key" + q, null, null), 400, "server.vhost.domainRequired"));
        check("  and no line for a name that is no site's", audit("SITE_KEY_SHOWN").size() == lines);
        FakeExchange posted = call(api, "POST", "/api/vhost_key?vhostname=blog.example.com", "{}", csrf);
        check("POST: 405 with Allow GET, no key", posted.status == 405 && "GET".equals(posted.responseHeaders.getFirst("Allow"))
                && !posted.text().contains("PRIVATE"));
        FakeExchange anonymous = FakeExchange.run(api, new FakeExchange("GET", "/api/vhost_key?vhostname=blog.example.com", null));
        check("without a session: 401, no key", anonymous.status == 401 && !anonymous.text().contains("PRIVATE"));
    }

    // ===================== one shape for every site API (SiteApi) =====================

    static void shape() throws Exception {
        OUT.println("\n== SiteApi: one shape for the sites' APIs (through /api/vhost_regenerate) ==");
        VhostRegenerateApi api = new VhostRegenerateApi();
        String uri = "/api/vhost_regenerate";
        FakeExchange get = call(api, "GET", uri, null, csrf);
        check("GET: 405 with Allow POST, said in the panel's language", refused(get, 405, "server.common.methodNotAllowed")
                && "POST".equals(get.responseHeaders.getFirst("Allow")));
        check("no token: 403", refused(call(api, "POST", uri, "{\"domain\":\"blog.example.com\"}", null), 403, "server.common.invalidToken"));
        check("a wrong token: 403", refused(call(api, "POST", uri, "{\"domain\":\"blog.example.com\"}", csrf + "x"), 403, "server.common.invalidToken"));
        check("the token in the body instead of the header: 403", refused(call(api, "POST", uri,
                new JSONObject().put("domain", "blog.example.com").put("csrf_token", csrf).toString(), null), 403, "server.common.invalidToken"));
        check("a body over 64 KB: 413, never read whole", refused(post(api, uri, "{\"domain\":\"" + "a".repeat(70_000) + "\"}"), 413,
                "server.common.tooLarge"));
        check("a body that is not JSON: 400", refused(post(api, uri, "domain=blog.example.com"), 400, "server.common.badRequest"));
        check("a JSON array: 400", refused(post(api, uri, "[\"blog.example.com\"]"), 400, "server.common.badRequest"));
        check("no name: 400", refused(post(api, uri, "{}"), 400, "server.vhost.domainRequired"));
        check("the name not a string: 400, never taken as \"42\"", refused(post(api, uri, "{\"domain\":42}"), 400, "server.vhost.domainRequired"));
        for (String no : new String[] { " blog.example.com", "blog.example.com ", "BLOG.example.com", "../blog.example.com", "missing.example.com" })
            check("domain \"" + no + "\": 404, never cleaned into a site's name (r4)", refused(post(api, uri,
                    new JSONObject().put("domain", no).toString()), 404, "server.vhost.notFound"));
        FakeExchange anonymous = FakeExchange.run(api, new FakeExchange("POST", uri, "{\"domain\":\"blog.example.com\"}"));
        check("without a session: 401", refused(anonymous, 401, "server.common.unauthorized"));

        // A request of the administrator's starts the session's half hour again, as the pages do; its absolute end stays
        // where the sign-in put it (MAIL-PARITY.md stage 6).
        java.lang.reflect.Field all = org.daemoxcp.web.webserver.WebSessions.class.getDeclaredField("sessions");
        all.setAccessible(true);
        Object session = ((List<?>) all.get(Main.sessionsManager)).get(0);
        java.lang.reflect.Field expire = session.getClass().getDeclaredField("expire");
        java.lang.reflect.Field last = session.getClass().getDeclaredField("lastActivity");
        expire.setAccessible(true);
        last.setAccessible(true);
        java.time.Instant end = (java.time.Instant) expire.get(session);
        last.set(session, java.time.Instant.now().minusSeconds(20 * 60));
        call(api, "GET", uri, null, null);
        check("a request starts the session's half hour again, its absolute end does not move",
                ((java.time.Instant) last.get(session)).isAfter(java.time.Instant.now().minusSeconds(5)) && end.equals(expire.get(session)));

        // A Host that is not the panel's: 421, from every site API (HostCheck; the backups had no check).
        for (HttpHandler h : List.<HttpHandler>of(api, new VhostKeyApi(), new FixPermissionsApi(), new VhostPhpSettingsApi(), new VhostCachingApi(),
                new WebsiteBackupsApi(), new FixAllSslPermissionsApi(), new NginxHealthApi())) {
            FakeExchange ex = new FakeExchange("GET", "/api/website_backups/list", null).withCookie();
            ex.requestHeaders.set("Host", "attacker.example.net");
            FakeExchange.run(h, ex);
            check("  another Host to " + h.getClass().getSimpleName() + ": 421 and one sentence", ex.misdirected());
        }
    }

    static void regenerate() throws Exception {
        OUT.println("\n== /api/vhost_regenerate ==");
        VhostRegenerateApi api = new VhostRegenerateApi();
        FakeExchange done = post(api, "/api/vhost_regenerate", "{\"domain\":\"blog.example.com\"}");
        check("a site with its certificate: drawn again (" + done.status + ")", done.status == 200 && done.json().getBoolean("success")
                && Files.readString(VirtualHost.vhosts.resolve("blog.example.com.conf")).contains("ssl_certificate_key"));
        check("  its line: SITE_SETTING name=regenerate success=true",
                last("SITE_SETTING").equals("Admin|site=blog.example.com name=regenerate success=true|" + FakeExchange.IP));
        String shopBefore = Files.readString(VirtualHost.vhosts.resolve("shop.example.com.conf"));
        check("a site without its certificate: 400, its file as it was", refused(post(api, "/api/vhost_regenerate",
                "{\"domain\":\"shop.example.com\"}"), 400, "server.vhost.certsMissing")
                && Files.readString(VirtualHost.vhosts.resolve("shop.example.com.conf")).equals(shopBefore));
        check("a site whose key is a link: 400, never drawn with it", refused(post(api, "/api/vhost_regenerate",
                "{\"domain\":\"link.example.com\"}"), 400, "server.vhost.certsMissing"));
        // A site whose certificate is a link (and its key a file): refused as well.
        Path crtLink = VirtualHost.vhosts.resolve("crtlink.example.com.conf");
        write(crtLink, "server {\n    server_name crtlink.example.com;\n}\n");
        Path crtLinkSsl = Files.createDirectories(VirtualHost.sslFolder("crtlink.example.com"));
        Files.createSymbolicLink(crtLinkSsl.resolve("crtlink.example.com.crt"), VirtualHost.sslFolder("blog.example.com").resolve("blog.example.com.crt"));
        Files.copy(VirtualHost.sslFolder("blog.example.com").resolve("blog.example.com.key"), crtLinkSsl.resolve("crtlink.example.com.key"));
        check("a site whose certificate is a link: 400", refused(post(api, "/api/vhost_regenerate", "{\"domain\":\"crtlink.example.com\"}"), 400,
                "server.vhost.certsMissing"));
        Files.delete(crtLink);
        // nginx refusing the file drawn: put back as it was, said, its line with success=false.
        String blogConf = Files.readString(VirtualHost.vhosts.resolve("blog.example.com.conf"));
        SiteConfig.store.set(SiteConfig.KEY + "blog.example.com", SiteConfig.settings("blog.example.com").withCaching(9).json().toString());
        NginxControl.test = () -> "nginx: [emerg] refused by the test";
        FakeExchange no = post(api, "/api/vhost_regenerate", "{\"domain\":\"blog.example.com\"}");
        NginxControl.test = () -> null;
        SiteConfig.store.set(SiteConfig.KEY + "blog.example.com", SiteConfig.settings("blog.example.com").withCaching(0).json().toString());
        check("nginx refusing the file drawn: 500, said, the file as it was (" + no.text() + ")", no.status == 500
                && no.json().optString("error").startsWith(I18n.tr("server.vhost.regenNotDone", java.util.Map.of("why", "WHY")).split("WHY")[0])
                && Files.readString(VirtualHost.vhosts.resolve("blog.example.com.conf")).equals(blogConf));
        check("  its line: success=false", last("SITE_SETTING").equals("Admin|site=blog.example.com name=regenerate success=false|" + FakeExchange.IP));
    }

    static void permissions(Path base) throws Exception {
        OUT.println("\n== /api/fix_permissions ==");
        FixPermissionsApi api = new FixPermissionsApi();
        Path index = base.resolve("blog.example.com/public_html/index.php");
        Files.setPosixFilePermissions(index, PosixFilePermissions.fromString("rw-------"));
        write(base.resolve("blog.example.com/public_html/style.css"), "body {}\n");
        FakeExchange done = post(api, "/api/fix_permissions", "{\"domain\":\"blog.example.com\"}");
        check("a site's files given back u=rwX,go=rX (" + done.status + " " + done.text() + ")", done.status == 200
                && done.json().getBoolean("success") && mode(index).equals("rw-r--r--")
                && mode(base.resolve("blog.example.com/public_html")).equals("rwxr-xr-x"));
        check("  its line: SITE_PERMISSIONS isolated=false with the counts", last("SITE_PERMISSIONS").startsWith(
                "Admin|site=blog.example.com isolated=false files=2 folders=1 success=true|"));
        // A file root cannot change (the system's immutable flag): the error said, its line with success=false.
        Path stuck = base.resolve("blog.example.com/public_html/stuck.txt");
        write(stuck, "x\n");
        Files.setPosixFilePermissions(stuck, PosixFilePermissions.fromString("rw-------"));
        org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(10), "/bin/chflags", "schg", stuck.toString());
        FakeExchange stuckAnswer;
        try {
            stuckAnswer = post(api, "/api/fix_permissions", "{\"domain\":\"blog.example.com\"}");
        } finally {
            org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(10), "/bin/chflags", "noschg", stuck.toString());
            Files.delete(stuck);
        }
        check("a file root cannot change (schg): 500, its line with success=false (" + stuckAnswer.text() + ")",
                refused(stuckAnswer, 500, "server.common.internalError")
                        && last("SITE_PERMISSIONS").equals("Admin|site=blog.example.com isolated=false success=false|" + FakeExchange.IP));
        check("a site without public_html: 404, said with its name", post(api, "/api/fix_permissions", "{\"domain\":\"shop.example.com\"}")
                .json().optString("error").equals(I18n.tr("server.vhost.noPublicHtml", java.util.Map.of("name", "shop.example.com"))));
        Files.createSymbolicLink(base.resolve("link.example.com/public_html"), base.resolve("blog.example.com/public_html"));
        Files.setPosixFilePermissions(index, PosixFilePermissions.fromString("rw-------"));
        FakeExchange link = post(api, "/api/fix_permissions", "{\"domain\":\"link.example.com\"}");
        check("public_html a link: 404, nothing changed through it", link.status == 404 && mode(index).equals("rw-------"));
        Files.setPosixFilePermissions(index, PosixFilePermissions.fromString("rw-r--r--"));
        check("a name with a space: 404 (it was trimmed)", refused(post(api, "/api/fix_permissions", "{\"domain\":\" blog.example.com\"}"), 404,
                "server.vhost.notFound"));
        check("the name not a string: 400, never taken as \"42\"", refused(post(api, "/api/fix_permissions", "{\"domain\":42}"), 400,
                "server.vhost.domainRequired"));

        // An isolated site (its user, its pool, its folder root's): the isolation's permissions, never u=rwX,go=rX, with
        // their own line. The user is not one of the system's here: the isolation says what it could not do.
        String user = "iso_example_com";
        Path isoConf = VirtualHost.vhosts.resolve("iso.example.com.conf");
        write(isoConf, "server {\n    server_name iso.example.com;\n}\n");
        Path isoIndex = base.resolve("iso.example.com/public_html/index.php");
        write(isoIndex, "<?php echo 'iso';\n");
        Files.setPosixFilePermissions(isoIndex, PosixFilePermissions.fromString("rw-------"));
        String passwd = Files.readString(SiteUser.passwd);
        Files.writeString(SiteUser.passwd, passwd + user + ":*:2901:2901:" + SiteUser.COMMENT + "iso.example.com:" + base.resolve("iso.example.com")
                + ":/usr/sbin/nologin\n");
        Files.writeString(SiteUser.pool.resolve(user + ".conf"), "[" + user + "]\n");
        FakeExchange gone = post(api, "/api/fix_permissions", "{\"domain\":\"iso.example.com\"}");
        check("an isolated site whose user is not on the system: 500, nothing of the error said, its files as they were (" + gone.text() + ")",
                refused(gone, 500, "server.common.internalError") && mode(isoIndex).equals("rw-------"));
        check("  its line all the same: isolated, success=false", last("SITE_PERMISSIONS").equals(
                "Admin|site=iso.example.com isolated=true success=false|" + FakeExchange.IP));
        // The system's side replaced (SiteUser.os): what the isolation asks, and what it says back.
        SiteUser.OsAccess keepOs = SiteUser.os;
        List<String> asked = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        SiteUser.os = new SiteUser.OsAccess() {
            @Override public SiteUser.Outcome run(String... command) { asked.add(String.join(" ", command)); return new SiteUser.Outcome(true, ""); }
            @Override public boolean socketReady(String path) { return true; }
            @Override public java.util.Optional<String> owner(Path p) {
                try { return java.util.Optional.of(Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).getName()); }
                catch (java.io.IOException e) { return java.util.Optional.empty(); }
            }
            @Override public SafeTree.Result files(String what, List<String> names, String owner, String mode) {
                asked.add(what + " " + names + " " + owner + " " + mode);
                return new SafeTree.Result(0, 0, 0, 0, List.of(), List.of(), List.copyOf(errors));
            }
        };
        try {
            FakeExchange iso = post(api, "/api/fix_permissions", "{\"domain\":\"iso.example.com\"}");
            check("an isolated site: the isolation's permissions (its user and www), never go=rX (" + iso.text() + ")", iso.status == 200
                    && iso.json().getBoolean("success") && iso.json().getBoolean("isolated")
                    && asked.contains("tree [iso.example.com, public_html] " + user + ":www u+rwX,g+rX,g-w,o-rwx") && mode(isoIndex).equals("rw-------"));
            check("  its line: isolated, no errors", last("SITE_PERMISSIONS").equals("Admin|site=iso.example.com isolated=true errors=0 success=true|"
                    + FakeExchange.IP));
            errors.add("a file not changed");
            errors.add(base.resolve("iso.example.com/public_html/locked.php") + ": Operation not permitted");
            FakeExchange failing = post(api, "/api/fix_permissions", "{\"domain\":\"iso.example.com\"}");
            check("  what it could not do: a failure (500), said without the paths (the file's name only, rule r19), its line with the count ("
                    + failing.text() + ")", failing.status == 500
                    && !failing.json().getBoolean("success") && failing.json().getBoolean("isolated") && !failing.json().has("message")
                    && failing.json().getString("error").contains("a file not changed")
                    && failing.json().getString("error").contains("locked.php: Operation not permitted")
                    && !failing.text().contains(base.toString()) && !failing.text().contains("public_html/")
                    && last("SITE_PERMISSIONS").matches("Admin\\|site=iso\\.example\\.com isolated=true errors=[1-9][0-9]* success=false\\|.*"));
        } finally {
            SiteUser.os = keepOs;
            Files.delete(isoConf);
            Files.writeString(SiteUser.passwd, passwd);
        }
    }

    static void phpSettings() throws Exception {
        OUT.println("\n== /vhost_php_api: PHP's error settings ==");
        VhostPhpSettingsApi api = new VhostPhpSettingsApi();
        FakeExchange read = call(api, "GET", "/vhost_php_api?domain=blog.example.com", null, null);
        // A site's file without PHP's values reads as "off" (SiteConfig.read): the panel never sets one it was not asked for.
        check("read: the site's profile, the profiles there are (" + read.text() + ")", read.status == 200
                && read.json().getJSONObject("settings").getString("preset").equals("off")
                && read.json().getJSONArray("presets").toList().equals(List.of("production", "development", "debug", "off")));
        check("read a name that is no site's: 404", call(api, "GET", "/vhost_php_api?domain=missing.example.com", null, null).status == 404);
        check("read without a name: 400", call(api, "GET", "/vhost_php_api", null, null).status == 400);
        java.util.function.Function<JSONObject, FakeExchange> set = b -> {
            try { return call(api, "POST", "/vhost_php_api", b.toString(), csrf); } catch (Exception e) { throw new RuntimeException(e); }
        };
        JSONObject good = new JSONObject().put("action", "set_preset").put("domain", "blog.example.com").put("preset", "development");
        FakeExchange ok = set.apply(new JSONObject(good.toString()));
        check("set: development (" + ok.status + ")", ok.status == 200 && SiteConfig.settings("blog.example.com").phpErrors().equals("development"));
        check("  no CSRF token in the answers, the reading's nor the change's (until 06/12/2026 both gave it back)",
                !ok.json().has("csrf_token") && !read.json().has("csrf_token") && ok.json().getBoolean("success"));
        check("  its line with the value of before and after", last("SITE_SETTING").equals(
                "Admin|site=blog.example.com name=php_errors before=off after=development success=true|" + FakeExchange.IP));
        check("no profile: 400, never production by default", set.apply(new JSONObject(good.toString()).put("preset", JSONObject.NULL)).status == 400
                && set.apply(new JSONObject(good.toString()).put("preset", "")).status == 400
                && SiteConfig.settings("blog.example.com").phpErrors().equals("development"));
        JSONObject noPreset = new JSONObject(good.toString());
        noPreset.remove("preset");
        check("  the field missing: 400 too", set.apply(noPreset).status == 400);
        check("a profile that is not one: 400, said", refused(set.apply(new JSONObject(good.toString()).put("preset", "Production")), 400, "server.vhost.php.presetInvalid")
                && set.apply(new JSONObject(good.toString()).put("preset", 1)).status == 400
                && SiteConfig.settings("blog.example.com").phpErrors().equals("development"));
        check("another action: 400, said", refused(set.apply(new JSONObject(good.toString()).put("action", "set_values")), 400, "server.common.invalidAction")
                && refused(set.apply(new JSONObject(good.toString()).put("action", 1)), 400, "server.common.invalidAction"));
        check("a wrong token: 403", refused(call(api, "POST", "/vhost_php_api", good.toString(), "x"), 403, "server.common.invalidToken"));
        check("the token in the body, as until 06/12/2026: 403, nothing set", refused(call(api, "POST", "/vhost_php_api",
                new JSONObject(good.toString()).put("preset", "debug").put("csrf_token", csrf).toString(), null), 403, "server.common.invalidToken")
                && SiteConfig.settings("blog.example.com").phpErrors().equals("development"));
        check("a name with a space: 404", refused(set.apply(new JSONObject(good.toString()).put("domain", "blog.example.com ")), 404, "server.vhost.notFound"));
        check("a name that is not a string, or none: 400, said", refused(set.apply(new JSONObject(good.toString()).put("domain", 1)), 400, "server.vhost.domainRequired")
                && refused(set.apply(new JSONObject(good.toString()).put("domain", "")), 400, "server.vhost.domainRequired"));
        FakeExchange put = call(api, "PUT", "/vhost_php_api", good.toString(), null);
        check("PUT: 405 with Allow GET, POST", put.status == 405 && "GET, POST".equals(put.responseHeaders.getFirst("Allow")));
        check("a body over 64 KB: 413", refused(call(api, "POST", "/vhost_php_api", new JSONObject(good.toString()).put("x", "a".repeat(70_000)).toString(), csrf), 413,
                "server.common.tooLarge"));
    }

    static void caching() throws Exception {
        OUT.println("\n== /api/vhost_caching ==");
        VhostCachingApi api = new VhostCachingApi();
        FakeExchange read = call(api, "GET", "/api/vhost_caching?domain=blog.example.com", null, null);
        check("read: off, 30 days offered", read.status == 200 && !read.json().getBoolean("enabled") && read.json().getInt("days") == 30);
        check("read a name that is no site's: 404", refused(call(api, "GET", "/api/vhost_caching?domain=missing.example.com", null, null), 404,
                "server.vhost.notFound"));
        check("read without a name: 400", refused(call(api, "GET", "/api/vhost_caching", null, null), 400, "server.vhost.domainRequired"));
        String uri = "/api/vhost_caching";
        for (String bad : new String[] { "{\"domain\":\"blog.example.com\"}", "{\"domain\":\"blog.example.com\",\"enabled\":\"true\"}",
                "{\"domain\":\"blog.example.com\",\"enabled\":1,\"days\":7}" })
            check("\"enabled\" missing or not a boolean " + bad + ": 400", refused(post(api, uri, bad), 400, "server.vhost.cacheInvalid"));
        for (String bad : new String[] { "{\"domain\":\"blog.example.com\",\"enabled\":true}", "{\"domain\":\"blog.example.com\",\"enabled\":true,\"days\":0}",
                "{\"domain\":\"blog.example.com\",\"enabled\":true,\"days\":366}", "{\"domain\":\"blog.example.com\",\"enabled\":true,\"days\":\"7\"}",
                "{\"domain\":\"blog.example.com\",\"enabled\":true,\"days\":7.5}", "{\"domain\":\"blog.example.com\",\"enabled\":false,\"days\":7}" })
            check("days not right " + bad + ": 400, never brought into 1-365", refused(post(api, uri, bad), 400, "server.vhost.cacheDaysInvalid"));
        check("  nothing changed by them", SiteConfig.settings("blog.example.com").cachingDays() == 0 && audit("SITE_SETTING").stream()
                .noneMatch(l -> l.contains("caching_days")));
        FakeExchange on = post(api, uri, "{\"domain\":\"blog.example.com\",\"enabled\":true,\"days\":7}");
        check("on for 7 days (" + on.status + ")", on.status == 200 && SiteConfig.settings("blog.example.com").cachingDays() == 7
                && call(api, "GET", "/api/vhost_caching?domain=blog.example.com", null, null).json().getInt("days") == 7);
        check("  its line: before=0 after=7", last("SITE_SETTING").equals(
                "Admin|site=blog.example.com name=caching_days before=0 after=7 success=true|" + FakeExchange.IP));
        FakeExchange off = post(api, uri, "{\"domain\":\"blog.example.com\",\"enabled\":false}");
        check("off (" + off.status + "), its line: before=7 after=0", off.status == 200 && SiteConfig.settings("blog.example.com").cachingDays() == 0
                && last("SITE_SETTING").equals("Admin|site=blog.example.com name=caching_days before=7 after=0 success=true|" + FakeExchange.IP));
        // nginx refusing it: not set, said, the settings as they were, its line with success=false.
        NginxControl.test = () -> "nginx: [emerg] refused by the test";
        FakeExchange notOn = post(api, uri, "{\"domain\":\"blog.example.com\",\"enabled\":true,\"days\":5}");
        NginxControl.test = () -> null;
        check("nginx refusing it: 500, said, still off, its line with success=false (" + notOn.text() + ")", notOn.status == 500
                && notOn.json().optString("error").startsWith(I18n.tr("server.vhost.cacheNotSet", java.util.Map.of("why", "WHY")).split("WHY")[0])
                && SiteConfig.settings("blog.example.com").cachingDays() == 0
                && last("SITE_SETTING").equals("Admin|site=blog.example.com name=caching_days before=0 after=5 success=false|" + FakeExchange.IP));
        check("no token: 403", refused(call(api, "POST", uri, "{\"domain\":\"blog.example.com\",\"enabled\":false}", null), 403,
                "server.common.invalidToken"));
        FakeExchange del = call(api, "DELETE", uri, null, csrf);
        check("DELETE: 405 with Allow GET, POST, in the panel's language (it was an English text)", refused(del, 405, "server.common.methodNotAllowed")
                && "GET, POST".equals(del.responseHeaders.getFirst("Allow")));
        check("a name with a space: 404 (it was trimmed)", refused(post(api, uri, "{\"domain\":\" blog.example.com\",\"enabled\":false}"), 404,
                "server.vhost.notFound"));
        check("the name not a string: 400, never taken as \"42\"", refused(post(api, uri, "{\"domain\":42,\"enabled\":false}"), 400,
                "server.vhost.domainRequired"));
    }

    // ===================== root's operations for the sites' settings (stage 6c) =====================

    static final String CACHING = "/api/vhost_caching", HTTPS = "/api/vhost_https", PHP = "/vhost_php_api", REGENERATE = "/api/vhost_regenerate";
    /** The administrator and the address the root part put in the request's token: not the session's, so a line shows whose it took. */
    static final String OPERATOR = "Operator", OPERATOR_IP = "198.51.100.7";

    /** The work part's question with a token of this route's, answered by root as over the socket (WorkOps.answer). */
    static JSONObject ask(String route, boolean changing, String op, JSONObject args) {
        return ask(route, changing, op, args, "");
    }

    /** The same, for a request whose query (as it came) is the one given: an operation bound to what it asked reads it. */
    static JSONObject ask(String route, boolean changing, String op, JSONObject args, String query) {
        String token = WorkOps.open(route, changing, OPERATOR, "s-ops", OPERATOR_IP, "127.0.0.1:2096", query);
        try {
            return askWith(token, op, args);
        } finally {
            WorkOps.close(token);
        }
    }

    /** A question with a token already open, answered by root as over the socket. */
    static JSONObject askWith(String token, String op, JSONObject args) {
        JSONObject body = new JSONObject().put("token", token).put("args", args);
        return WorkOps.answer("/op/" + op, body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static JSONObject named(String domain) {
        return new JSONObject().put("domain", domain);
    }

    static void rootOps(Path base) throws Exception {
        OUT.println("\n== root's operations for a site's settings (SITES-OUT-OF-ROOT.md stage 6c) ==");
        String blog = "blog.example.com";
        JSONObject c = ask(CACHING, false, "site_state", named(blog)), h = ask(HTTPS, false, "site_state", named(blog)),
                p = ask(PHP, false, "site_state", named(blog));
        check("a site's setting: each page gets its own and nothing else (" + c + " " + h + " " + p + ")",
                c.keySet().equals(java.util.Set.of("exists", "cachingDays", "own")) && c.getInt("cachingDays") == SiteConfig.settings(blog).cachingDays()
                        && h.keySet().equals(java.util.Set.of("exists", "headers", "own")) && SiteConfig.settings(blog).headers().equals(SiteConfig.Headers.strict(h.getJSONObject("headers")))
                        && p.keySet().equals(java.util.Set.of("exists", "phpErrors", "own")) && p.getString("phpErrors").equals(SiteConfig.settings(blog).phpErrors()));
        check("  a name no site has, none, one with a space, a number: no site, said so (not a failure)",
                ask(CACHING, false, "site_state", named("missing.example.com")).optBoolean("exists", true) == false
                        && ask(CACHING, false, "site_state", new JSONObject()).optBoolean("exists", true) == false
                        && ask(HTTPS, false, "site_state", named(" " + blog)).optBoolean("exists", true) == false
                        && ask(PHP, false, "site_state", new JSONObject().put("domain", 5)).optBoolean("exists", true) == false);
        check("  the regenerate page reads none, the preload only the HTTPS page", ask(REGENERATE, true, "site_state", named(blog)).has("refused")
                && ask(CACHING, false, "sites_preload", new JSONObject()).has("refused"));

        OUT.println("  -- a change: the route's setting only, every value checked again by root, its line written by root --");
        int lines = audit("SITE_SETTING").size(), days = SiteConfig.settings(blog).cachingDays();
        String file = Files.readString(VirtualHost.vhosts.resolve(blog + ".conf"));
        check("asked by a request that may only read: refused", ask(CACHING, false, "site_setting", named(blog).put("value", 7)).has("refused"));
        for (Object bad : new Object[] { "7", 7.5, -1, 366, true, "debug", new JSONObject() })
            check("  the caching page's value " + bad + ": refused", ask(CACHING, true, "site_setting", named(blog).put("value", bad)).has("refused"));
        check("  none at all: refused", ask(CACHING, true, "site_setting", named(blog)).has("refused"));
        JSONObject four = new SiteConfig.Headers(true, true, true, false).json(), three = new JSONObject(four.toString());
        three.remove("noSniff");
        check("  the HTTPS page's value without a switch, or with one not a boolean, or not the four: refused",
                ask(HTTPS, true, "site_setting", named(blog).put("value", new JSONObject(four.toString()).put("hstsPreload", "true"))).has("refused")
                        && ask(HTTPS, true, "site_setting", named(blog).put("value", three)).has("refused")
                        && ask(HTTPS, true, "site_setting", named(blog).put("value", 30)).has("refused"));
        check("  the PHP page's value not one of the profiles: refused", ask(PHP, true, "site_setting", named(blog).put("value", "nope")).has("refused")
                && ask(PHP, true, "site_setting", named(blog).put("value", 1)).has("refused")
                && ask(PHP, true, "site_setting", named(blog).put("value", 30)).has("refused"));
        check("  nothing changed by them, no line", SiteConfig.settings(blog).cachingDays() == days && audit("SITE_SETTING").size() == lines
                && Files.readString(VirtualHost.vhosts.resolve(blog + ".conf")).equals(file));
        JSONObject missing = ask(CACHING, true, "site_setting", named("missing.example.com").put("value", 7));
        check("a site that does not exist: said so, no line (" + missing + ")", missing.optBoolean("exists", true) == false && audit("SITE_SETTING").size() == lines);
        // Each change of the caching made over a PHP profile of its own, two different ones: a change that writes any one
        // profile with the caching cannot meet both.
        ask(PHP, true, "site_setting", named(blog).put("value", "off"));
        int reloaded = reloads;
        JSONObject set = ask(CACHING, true, "site_setting", named(blog).put("value", 365));
        check("the caching page's 365: set (" + set + "), nginx reloaded, its line with the request's administrator and address, from the token",
                set.getBoolean("exists") && set.getBoolean("ok") && !set.has("why") && SiteConfig.settings(blog).cachingDays() == 365 && reloads == reloaded + 1
                        && last("SITE_SETTING").equals(OPERATOR + "|site=" + blog + " name=caching_days before=" + days + " after=365 success=true|" + OPERATOR_IP));
        check("  and nothing else: the PHP profile and the headers as they were", SiteConfig.settings(blog).phpErrors().equals("off")
                && SiteConfig.settings(blog).headers().equals(SiteConfig.Headers.strict(h.getJSONObject("headers"))));
        ask(PHP, true, "site_setting", named(blog).put("value", "development"));
        check("  0: off again, and nothing else (another PHP profile this time)", ask(CACHING, true, "site_setting", named(blog).put("value", 0)).getBoolean("ok")
                && SiteConfig.settings(blog).cachingDays() == 0 && SiteConfig.settings(blog).phpErrors().equals("development")
                && SiteConfig.settings(blog).headers().equals(SiteConfig.Headers.strict(h.getJSONObject("headers"))));
        ask(PHP, true, "site_setting", named(blog).put("value", p.getString("phpErrors")));
        String profile = SiteConfig.settings(blog).phpErrors(), other = profile.equals("debug") ? "production" : "debug";
        check("the PHP page: the profile set, and nothing else (" + profile + " -> " + other + ")", ask(PHP, true, "site_setting", named(blog).put("value", other)).getBoolean("ok")
                && SiteConfig.settings(blog).phpErrors().equals(other) && SiteConfig.settings(blog).cachingDays() == 0
                && last("SITE_SETTING").equals(OPERATOR + "|site=" + blog + " name=php_errors before=" + profile + " after=" + other + " success=true|" + OPERATOR_IP));
        ask(PHP, true, "site_setting", named(blog).put("value", profile));
        SiteConfig.Headers was = SiteConfig.settings(blog).headers(), now = new SiteConfig.Headers(false, true, true, false);
        check("the HTTPS page: the four switches set, and nothing else", ask(HTTPS, true, "site_setting", named(blog).put("value", now.json())).getBoolean("ok")
                && SiteConfig.settings(blog).headers().equals(now) && SiteConfig.settings(blog).cachingDays() == 0
                && SiteConfig.settings(blog).phpErrors().equals(profile)
                && last("SITE_SETTING").equals(OPERATOR + "|site=" + blog + " name=https before=" + was.switches() + " after=" + now.switches() + " success=true|" + OPERATOR_IP));
        ask(HTTPS, true, "site_setting", named(blog).put("value", was.json()));

        OUT.println("  -- nginx refusing: said, put back, its line success=false; the page gets the reason without its paths (rule r19) --");
        NginxControl.test = () -> "nginx: [emerg] unknown directive in " + VirtualHost.vhosts.resolve(blog + ".conf") + ":3";
        int before = audit("SITE_SETTING").size();
        JSONObject refusedByNginx = ask(CACHING, true, "site_setting", named(blog).put("value", 9));
        FakeExchange page = post(new org.daemoxcp.web.handlers.vhost.VhostCachingApi(), CACHING, "{\"domain\":\"" + blog + "\",\"enabled\":true,\"days\":9}");
        NginxControl.test = () -> null;
        check("root: not done, why (" + refusedByNginx + "), the file as it was, its line with success=false", refusedByNginx.getBoolean("exists")
                && !refusedByNginx.getBoolean("ok") && refusedByNginx.getString("why").contains(VirtualHost.vhosts.toString())
                && SiteConfig.settings(blog).cachingDays() == 0 && Files.readString(VirtualHost.vhosts.resolve(blog + ".conf")).equals(file)
                && audit("SITE_SETTING").size() == before + 2 && last("SITE_SETTING").contains(" name=caching_days before=0 after=9 success=false|"));
        check("  the page: 500, nginx's words with the file's name only (" + page.text() + ")", page.status == 500
                && page.json().getString("error").contains("unknown directive in " + blog + ".conf:3") && !page.text().contains(VirtualHost.vhosts.toString()));

        // A file touched by hand, so that the one drawn again differs from it (the same file is not written again).
        Path blogConf = VirtualHost.vhosts.resolve(blog + ".conf");
        String drawn = Files.readString(blogConf), touched = drawn.replace("    server_name", "    # touched\n    server_name");
        Files.writeString(blogConf, touched);
        NginxControl.test = () -> "nginx: [emerg] unknown directive in " + VirtualHost.vhosts.resolve(blog + ".conf") + ":3";
        FakeExchange httpsPage = post(new org.daemoxcp.web.handlers.vhost.VhostHttpsApi(), HTTPS, now.json().put("domain", blog).toString()),
                regeneratePage = post(new VhostRegenerateApi(), REGENERATE, named(blog).toString()),
                phpPage = call(new VhostPhpSettingsApi(), "POST", PHP, new JSONObject().put("action", "set_preset").put("domain", blog)
                        .put("preset", "debug").toString(), csrf);
        NginxControl.test = () -> null;
        for (FakeExchange e : List.of(httpsPage, regeneratePage))
            check("  the " + (e == httpsPage ? "HTTPS" : "regenerate") + " page too: 500, nginx's words without the path (" + e.text() + ")", e.status == 500
                    && e.json().getString("error").contains("unknown directive in " + blog + ".conf:3") && !e.text().contains(VirtualHost.vhosts.toString()));
        check("  the PHP page: 500, not set, said (" + phpPage.text() + ")", phpPage.status == 500 && !phpPage.json().getBoolean("success")
                && phpPage.json().getString("error").startsWith(I18n.tr("server.vhost.php.presetFailed") + " ") && !phpPage.text().contains(VirtualHost.vhosts.toString()) && SiteConfig.settings(blog).phpErrors().equals(profile));
        check("  and the settings and the file as they were", SiteConfig.settings(blog).headers().equals(was) && SiteConfig.settings(blog).cachingDays() == 0
                && Files.readString(blogConf).equals(touched));
        Files.writeString(blogConf, drawn);

        OUT.println("  -- the pages: a site root does not have, no name --");
        check("caching: an empty name 400, as none", refused(call(new VhostCachingApi(), "GET", CACHING + "?domain=", null, null), 400, "server.vhost.domainRequired"));
        // An answer of root's without "exists" (another version's, during an upgrade, say): no site, never one taken as there.
        WorkOps.transport = (route, body) -> new JSONObject().put("ok", true).put("cachingDays", 3);
        String own = WorkOps.open(CACHING, false, "Admin", "s-own", FakeExchange.IP, "127.0.0.1:2096");
        WorkOps.setCurrent(own);
        FakeExchange noExists;
        try {
            noExists = call(new VhostCachingApi(), "GET", CACHING + "?domain=" + blog, null, null);
        } finally {
            WorkOps.setCurrent(null);
            WorkOps.close(own);
            WorkOps.transport = FakeExchange.IN_PROCESS;
        }
        check("  an answer of root's without \"exists\": 404, as no site (" + noExists.text() + ")", refused(noExists, 404, "server.vhost.notFound"));
        org.daemoxcp.web.handlers.vhost.VhostHttpsApi httpsApi = new org.daemoxcp.web.handlers.vhost.VhostHttpsApi();
        FakeExchange httpsRead = call(httpsApi, "GET", HTTPS + "?domain=" + blog, null, null);
        check("HTTPS: a site's four switches (" + httpsRead.text() + ")", httpsRead.status == 200
                && was.equals(SiteConfig.Headers.strict(httpsRead.json())) && httpsRead.json().getBoolean("success"));
        check("  a site it does not have: 404; no name: 400, said (until 06/12/2026 a 404)",
                refused(call(httpsApi, "GET", HTTPS + "?domain=missing.example.com", null, null), 404, "server.vhost.notFound")
                        && refused(call(httpsApi, "GET", HTTPS, null, null), 400, "server.vhost.domainRequired"));
        check("  a switch not a boolean: 400, nothing asked", refused(post(httpsApi, HTTPS, was.json().put("frameOptions", "false").put("domain", blog).toString()),
                400, "server.common.badRequest"));
        // A save names its site as a text that is not empty, else 400 before root is asked; a name that is no site's, 404.
        boolean unnamed = true;
        for (JSONObject b : new JSONObject[] { was.json(), was.json().put("domain", ""), was.json().put("domain", 1), was.json().put("domain", JSONObject.NULL) })
            unnamed &= refused(post(httpsApi, HTTPS, b.toString()), 400, "server.vhost.domainRequired");
        check("  a save without a name, with an empty one or one that is not a text: 400, said; a name that is no site's: 404", unnamed
                && refused(post(httpsApi, HTTPS, was.json().put("domain", "missing.example.com").toString()), 404, "server.vhost.notFound"));
        check("regenerate: a site it does not have 404, no name 400", refused(post(new VhostRegenerateApi(), REGENERATE, named("missing.example.com").toString()),
                404, "server.vhost.notFound") && refused(post(new VhostRegenerateApi(), REGENERATE, "{}"), 400, "server.vhost.domainRequired"));
        check("PHP: a site it does not have, on a change: 404", call(new VhostPhpSettingsApi(), "POST", PHP, new JSONObject().put("action", "set_preset")
                .put("domain", "missing.example.com").put("preset", "debug").toString(), csrf).status == 404);
        ask(PHP, true, "site_setting", named(blog).put("value", "off"));
        FakeExchange off = call(new VhostPhpSettingsApi(), "GET", PHP + "?domain=" + blog, null, null);
        check("  the profile \"off\": only its name, no values (" + off.text() + ")", off.status == 200
                && off.json().getJSONObject("settings").toString().equals("{\"preset\":\"off\"}"));
        ask(PHP, true, "site_setting", named(blog).put("value", profile));

        OUT.println("  -- the file drawn again: only with the site's certificate and key, as files --");
        Path blogSsl = base.resolve(blog + "/ssl"), aside = base.resolve("crt-aside");
        lines = audit("SITE_SETTING").size();
        JSONObject noFiles = ask(REGENERATE, true, "site_setting", named("shop.example.com")), keyLink = ask(REGENERATE, true, "site_setting", named("link.example.com"));
        Files.move(blogSsl.resolve(blog + ".crt"), aside);
        JSONObject noCrt = ask(REGENERATE, true, "site_setting", named(blog));
        Files.move(aside, blogSsl.resolve(blog + ".crt"));
        check("without them, with the key a link, without the certificate: said, no line (" + noFiles + " " + keyLink + " " + noCrt + ")",
                noFiles.getBoolean("certsMissing") && keyLink.getBoolean("certsMissing") && noCrt.getBoolean("certsMissing") && !noFiles.has("ok")
                        && audit("SITE_SETTING").size() == lines);
        JSONObject redrawn = ask(REGENERATE, true, "site_setting", named(blog).put("value", 7));
        check("with them: drawn again from its settings as they are (a value is not one of its), its line (" + redrawn + ")", redrawn.getBoolean("ok")
                && SiteConfig.settings(blog).cachingDays() == 0 && last("SITE_SETTING").equals(OPERATOR + "|site=" + blog + " name=regenerate success=true|" + OPERATOR_IP));

        OUT.println("  -- the Sites list's preload --");
        Path odd = VirtualHost.vhosts.resolve("bad.example.com.conf");
        Files.write(odd, new byte[] { (byte) 0xff, (byte) 0xfe, 's', 'e', 'r', 'v', 'e', 'r' });
        JSONObject preload = ask(HTTPS, false, "sites_preload", new JSONObject());
        FakeExchange list = call(new org.daemoxcp.web.handlers.vhost.VhostHttpsApi(), "GET", HTTPS + "?all=1", null, null);
        Files.delete(odd);
        java.util.Set<String> all = new java.util.HashSet<>(VirtualHost.inventory());
        all.add("bad.example.com");
        check("every site's preload, also of one with bytes that are not UTF-8 (" + preload + ")",
                preload.getJSONObject("sites").keySet().equals(all)
                        && !preload.getJSONObject("sites").getBoolean("bad.example.com") && !preload.getJSONObject("sites").getBoolean(blog));
        check("  the page: the same, each as {hstsPreload} (" + list.text() + ")", list.status == 200
                && !list.json().getJSONObject("sites").getJSONObject("bad.example.com").getBoolean("hstsPreload")
                && !list.json().getJSONObject("sites").getJSONObject(blog).getBoolean("hstsPreload"));
    }

    static final String LIST = "/get_vhosts", PARENT = "/vhost_parent_certs", SYNC = "/vhost_cf_sync", KEY = "/api/vhost_key",
            PERMISSIONS = "/api/fix_permissions", CERT = "/api/vhost_certificate", USERS_ROUTE = "/api/vhost_users";

    /** The work part's question with a changing or reading token of this route's for the action root read (null: none). */
    static JSONObject askAction(String route, boolean changing, String op, JSONObject args, String action) {
        String token = WorkOps.open(route, changing, OPERATOR, "s-ops", OPERATOR_IP, "127.0.0.1:2096", "", action);
        try {
            return askWith(token, op, args);
        } finally {
            WorkOps.close(token);
        }
    }

    static void rootReads(Path base, String blogCrt, String blogKey) throws Exception {
        OUT.println("\n== root's operations for the Sites list, the parent's certificate, the Cloudflare switch, the key, the permissions (stage 6c) ==");
        String blog = "blog.example.com";
        JSONObject list = ask(LIST, false, "sites_list", new JSONObject());
        check("the Sites list: the sites the panel has (" + list + ")", list.getJSONArray("sites").toList().equals(new ArrayList<Object>(VirtualHost.inventory())));
        check("  only to its page", ask(CACHING, false, "sites_list", new JSONObject()).has("refused"));

        OUT.println("  -- the parent's certificate: the most specific parent with its certificate and its key as files, never the key --");
        JSONObject parent = ask(PARENT, false, "site_parent", new JSONObject().put("name", "shop.blog.example.com"));
        check("a subdomain of blog: blog's certificate, its chain (none: empty), nothing else (" + parent.keySet() + ")", parent.getBoolean("found")
                && parent.getString("parentDomain").equals(blog) && parent.getString("certificate").equals(blogCrt)
                && parent.getString("caCertificate").isEmpty()
                && parent.keySet().equals(java.util.Set.of("found", "parentDomain", "certificate", "caCertificate")) && !parent.toString().contains("PRIVATE"));
        JSONObject deep = ask(PARENT, false, "site_parent", new JSONObject().put("name", "A.Shop.BLOG.example.com"));
        check("  two levels down, in capitals: blog's, the name in lower case", deep.getBoolean("found") && deep.getString("parentDomain").equals(blog));
        check("  a parent whose key is a link, one without its files, one the panel does not have, a name of two labels: none",
                !ask(PARENT, false, "site_parent", new JSONObject().put("name", "x.link.example.com")).getBoolean("found")
                        && !ask(PARENT, false, "site_parent", new JSONObject().put("name", "x.shop.example.com")).getBoolean("found")
                        && !ask(PARENT, false, "site_parent", new JSONObject().put("name", "x.missing.example.com")).getBoolean("found")
                        && !ask(PARENT, false, "site_parent", new JSONObject().put("name", "example.com")).getBoolean("found"));
        // crtlink: its certificate a link, its key a file (its folder left by the regenerate's section), a site again here;
        // gone: a certificate and a key, files left behind by a site the panel no longer has.
        Path crtLinkConf = VirtualHost.vhosts.resolve("crtlink.example.com.conf"), gone = VirtualHost.sslFolder("gone.example.com");
        write(crtLinkConf, "server {\n    server_name crtlink.example.com;\n}\n");
        Files.createDirectories(gone);
        Files.writeString(gone.resolve("gone.example.com.crt"), blogCrt);
        Files.writeString(gone.resolve("gone.example.com.key"), blogKey);
        try {
            check("  a parent whose certificate is a link, files of a site the panel no longer has: none",
                    VirtualHost.exists("crtlink.example.com") && !ask(PARENT, false, "site_parent", new JSONObject().put("name", "x.crtlink.example.com")).getBoolean("found")
                            && !ask(PARENT, false, "site_parent", new JSONObject().put("name", "x.gone.example.com")).getBoolean("found"));
        } finally {
            Files.delete(crtLinkConf);
            Files.delete(gone.resolve("gone.example.com.crt"));
            Files.delete(gone.resolve("gone.example.com.key"));
            Files.delete(gone);
            Files.delete(gone.getParent());
        }
        boolean refusedAll = true;
        for (Object bad : new Object[] { "", "../blog.example.com", "x blog.example.com", "x.blog.example.com/", " x.blog.example.com", 5 })
            refusedAll &= ask(PARENT, false, "site_parent", new JSONObject().put("name", bad)).has("refused");
        check("  a name not a site's name (empty, a path, a space, a slash, a number): refused, nothing read", refusedAll
                && ask(PARENT, false, "site_parent", new JSONObject()).has("refused"));
        check("  only to its page", ask(KEY, false, "site_parent", new JSONObject().put("name", "shop.blog.example.com")).has("refused"));

        OUT.println("  -- the Cloudflare switch of a deletion: read, set with root's line --");
        JSONObject syncs = ask(SYNC, false, "sites_sync", new JSONObject());
        java.util.Set<String> names = new java.util.HashSet<>(VirtualHost.inventory());
        check("every site's switch, on by default (" + syncs + ")", syncs.getJSONObject("sync").keySet().equals(names)
                && syncs.getJSONObject("sync").getBoolean(blog));
        int lines = audit("SITE_SETTING").size();
        check("set by a request that may only read: refused", ask(SYNC, false, "site_sync", named(blog).put("enabled", false)).has("refused"));
        boolean badRefused = true;
        for (Object bad : new Object[] { "false", 0, JSONObject.NULL, new JSONObject() })
            badRefused &= ask(SYNC, true, "site_sync", named(blog).put("enabled", bad)).has("refused");
        check("  a value not a boolean, or none: refused", badRefused && ask(SYNC, true, "site_sync", named(blog)).has("refused"));
        check("  by another page: refused", ask(PERMISSIONS, true, "site_sync", named(blog).put("enabled", false)).has("refused"));
        JSONObject noSite = ask(SYNC, true, "site_sync", named("missing.example.com").put("enabled", false));
        check("  a site the panel does not have: said, nothing saved, no line", !noSite.getBoolean("exists")
                && audit("SITE_SETTING").size() == lines && Main.dbManager.setting(VirtualHost.SYNC_KEY + "missing.example.com", "").isEmpty()
                && SSLWebServer.syncCloudflare(blog));
        JSONObject off = ask(SYNC, true, "site_sync", named(blog).put("enabled", false));
        check("off: saved, its line with the request's administrator and address (" + off + ")", off.getBoolean("exists") && off.getBoolean("saved")
                && !SSLWebServer.syncCloudflare(blog) && ask(SYNC, false, "sites_sync", new JSONObject()).getJSONObject("sync").getBoolean(blog) == false
                && last("SITE_SETTING").equals(OPERATOR + "|site=" + blog + " name=cloudflare_sync before=true after=false success=true|" + OPERATOR_IP));
        JSONObject on = ask(SYNC, true, "site_sync", named(blog).put("enabled", true));
        check("  on again: its line", on.getBoolean("saved") && SSLWebServer.syncCloudflare(blog)
                && last("SITE_SETTING").equals(OPERATOR + "|site=" + blog + " name=cloudflare_sync before=false after=true success=true|" + OPERATOR_IP));

        OUT.println("  -- a site's key: only the one the request asked for, once, with root's line --");
        lines = audit("SITE_KEY_SHOWN").size();
        JSONObject key = ask(KEY, false, "site_key", named(blog), "vhostname=" + blog);
        check("the request's site: its key, its line with the request's administrator and address", key.getBoolean("exists")
                && key.getString("key").equals(blogKey) && last("SITE_KEY_SHOWN").equals(OPERATOR + "|site=" + blog + " success=true|" + OPERATOR_IP));
        check("  another site than the request's, none, no query, an empty one: refused, no line",
                ask(KEY, false, "site_key", named("shop.example.com"), "vhostname=" + blog).has("refused")
                        && ask(KEY, false, "site_key", new JSONObject(), "vhostname=" + blog).has("refused")
                        && ask(KEY, false, "site_key", named(blog), null).has("refused") && ask(KEY, false, "site_key", named(blog), "").has("refused")
                        && ask(KEY, false, "site_key", named(blog), "vhostname=" + blog.toUpperCase(java.util.Locale.ROOT)).has("refused")
                        && audit("SITE_KEY_SHOWN").size() == lines + 1);
        String token = WorkOps.open(KEY, false, OPERATOR, "s-ops", OPERATOR_IP, "127.0.0.1:2096", "vhostname=" + blog);
        JSONObject first, second;
        try {
            first = askWith(token, "site_key", named(blog));
            second = askWith(token, "site_key", named(blog));
        } finally {
            WorkOps.close(token);
        }
        check("  twice in one request: the second refused, one line", first.has("key") && second.has("refused") && audit("SITE_KEY_SHOWN").size() == lines + 2);
        check("  by another page, even with the same query: refused", ask(PARENT, false, "site_key", named(blog), "vhostname=" + blog).has("refused")
                && audit("SITE_KEY_SHOWN").size() == lines + 2);
        JSONObject shop = ask(KEY, false, "site_key", named("shop.example.com"), "vhostname=shop.example.com"),
                link = ask(KEY, false, "site_key", named("link.example.com"), "vhostname=link.example.com"),
                missing = ask(KEY, false, "site_key", named("missing.example.com"), "vhostname=missing.example.com");
        check("  a site without a key, one whose key is a link: no key, a line with success=false; a site it does not have: said, no line",
                shop.getBoolean("exists") && !shop.has("key") && link.getBoolean("exists") && !link.has("key") && !link.toString().contains("PRIVATE")
                        && !missing.getBoolean("exists") && audit("SITE_KEY_SHOWN").size() == lines + 4
                        && last("SITE_KEY_SHOWN").equals(OPERATOR + "|site=link.example.com success=false|" + OPERATOR_IP));

        OUT.println("  -- a site's files given their permissions back, by root, with its line --");
        Path index = base.resolve(blog + "/public_html/index.php");
        Files.setPosixFilePermissions(index, PosixFilePermissions.fromString("rw-------"));
        lines = audit("SITE_PERMISSIONS").size();
        check("asked by a request that may only read, or by another page: refused, nothing changed",
                ask(PERMISSIONS, false, "site_permissions", named(blog)).has("refused") && ask(SYNC, true, "site_permissions", named(blog)).has("refused")
                        && mode(index).equals("rw-------") && audit("SITE_PERMISSIONS").size() == lines);
        JSONObject fixed = ask(PERMISSIONS, true, "site_permissions", named(blog));
        check("done: the counts, the modes, its line with the request's administrator and address (" + fixed + ")", fixed.getBoolean("exists")
                && !fixed.getBoolean("isolated") && fixed.getBoolean("ok") && mode(index).equals("rw-r--r--")
                && last("SITE_PERMISSIONS").equals(OPERATOR + "|site=" + blog + " isolated=false files=" + fixed.getInt("files") + " folders="
                        + fixed.getInt("folders") + " success=true|" + OPERATOR_IP) && fixed.getInt("files") >= 2 && fixed.getInt("folders") >= 1);
        JSONObject noHtml = ask(PERMISSIONS, true, "site_permissions", named("shop.example.com")),
                notOne = ask(PERMISSIONS, true, "site_permissions", named("missing.example.com"));
        check("  a site without public_html, one it does not have: said, no line", noHtml.getBoolean("exists") && noHtml.getBoolean("noPublicHtml")
                && !notOne.getBoolean("exists") && audit("SITE_PERMISSIONS").size() == lines + 1);

        OUT.println("  -- the pages in the work part: none reads a site's file or the panel's database itself --");
        StringBuilder reading = new StringBuilder();
        for (String page : List.of("vhost/VhostCachingApi", "vhost/VhostHttpsApi", "vhost/VhostPhpSettingsApi", "vhost/VhostRegenerateApi",
                "vhost/ListVhosts", "vhost/VhostParentCertificates", "vhost/VhostCloudflareSync", "vhost/VhostKeyApi", "vhost/FixPermissionsApi",
                "vhost/NginxHealthApi", "ssl/FixAllSslPermissionsApi", "vhost/VhostCheckerApi", "ssl/SslDiagnosticsApi", "vhost/VhostUsers",
                "vhost/VhostCertificateApi", "vhost/CreateVhost", "vhost/UpdateVhost", "vhost/DeleteVhost")) {
            String src = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/" + page + ".java"));
            for (String no : List.of("Files.", "SmallFiles", "SafeTree", "SiteUser.", "VirtualHost.exists", "VirtualHost.inventory", "sslFolder",
                    "sitesRoot", "SiteConfig.settings", "SiteConfig.write", "dbManager", "syncCloudflare", "SiteAudit.line", "AuthStore.audit",
                    "Shell.", "NginxRepair.", "NginxControl.", "SiteKeys.", "SiteChecker.", "SslDiagnostics.", "NginxHealth.", "Listening.",
                    "SitePhp.", "SitePhpVersion.", "SiteAcme.", "AcmeSh.", "SiteCertificate.", "PackageQueue.", "KafkaJob",
                    "SiteMaking.start", "SiteMaking.job", "SiteMaking.form", "SiteUpdate.update", "VirtualHost.delete", "deletionPreview",
                    "VirtualHost.busy", "SiteCertificateInstall", "SiteCertificateCheck", "undoCreation", "isValidPEM", "SiteLogs."))
                if (src.contains(no)) reading.append(page).append(": ").append(no).append("; ");
        }
        check("their sources (" + reading + ")", reading.isEmpty());

        // What the sites' pages show carries no exception's text (rule r19: a path, often): its kind, the text in the log.
        // Two are words about the certificate, never a path: the trust's reason (CertPathValidator) and AcmeOrder's own.
        java.util.regex.Pattern shown = java.util.regex.Pattern.compile("(I18n\\.tr|Translated\\.of)\\([^;]*getMessage\\(\\)|put\\(\"(message|error)\", [^;]*getMessage\\(\\)"
                + "|return \"[^\"]*\" \\+ e\\.getMessage\\(\\)|append\\(e\\.getMessage\\(\\)\\)");
        java.util.Set<String> allowed = java.util.Set.of("SiteCertificateCheck.java: return I18n.tr(\"server.acme.untrusted\", Map.of(\"why\", String.valueOf(e.getMessage())));",
                "SiteAcme.java: return Translated.of(\"server.acme.why.orderRefused\", Map.of(\"why\", String.valueOf(e.getMessage())));",
                // CloudflareRanges's log line only, never a page.
                "NginxRealIp.java: return \"; nginx's list NOT written (\" + e.getMessage() + \")\";",
                // SitePhp.mysqlTlsAtBoot's log line only (the root part's start), never a page.
                "SitePhp.java: return \"error: \" + e.getMessage();");
        StringBuilder texts = new StringBuilder();
        List<Path> sources = new java.util.ArrayList<>();
        try (java.util.stream.Stream<Path> found = Files.list(Path.of("src/main/java/org/daemoxcp/web/system"))) {
            found.filter(f -> f.getFileName().toString().matches("(Site|Nginx|Acme).*\\.java|VirtualHost\\.java|CloudflareDns\\.java|SslDiagnostics\\.java"))
                    .forEach(sources::add);
        }
        for (String dir : List.of("handlers/vhost", "handlers/ssl"))
            try (java.util.stream.Stream<Path> found = Files.list(Path.of("src/main/java/org/daemoxcp/web/" + dir))) { found.forEach(sources::add); }
        for (Path f : sources)
            for (String line : Files.readAllLines(f)) {
                String l = f.getFileName() + ": " + line.strip();
                if (shown.matcher(line).find() && !allowed.contains(l)) texts.append(l).append(" ; ");
            }
        check("the sites' answers: an exception's kind, never its text (" + sources.size() + " sources; " + texts + ")", sources.size() > 30 && texts.isEmpty());
        String update = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteUpdate.java")),
                making = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteMaking.java")),
                acme = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteAcme.java"));
        check("  nginx's words without their paths: a change refused, a making refused, a certificate not installed, a PHP not moved",
                Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SitePhpVersion.java")).contains("\"why\", org.daemoxcp.web.webserver.SSLWebServer.withoutPaths(why))")
                        && update.contains("I18n.tr(\"server.vhost.changeRefused\", java.util.Map.of(\"back\", SSLWebServer.withoutPaths(SiteConfig.said(o.why()))))")
                        && making.contains("I18n.tr(\"server.vhost.createFailed\", Map.of(\"output\", SSLWebServer.withoutPaths(drawn.why())))")
                        && acme.contains("Map.of(\"why\", org.daemoxcp.web.webserver.SSLWebServer.withoutPaths(o.why()))"));
    }

    // ===================== the edit form, without the key =====================

    static void update(String blogCrt, String blogKey, Path blogSsl) throws Exception {
        OUT.println("\n== /modify_virtualhost: the key's field left empty keeps the site's key ==");
        UpdateVhost api = new UpdateVhost();
        java.util.function.Function<JSONObject, FakeExchange> modify = b -> {
            try { return call(api, "POST", "/modify_virtualhost", b.toString(), csrf); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        JSONObject form = new JSONObject().put("domain", "blog.example.com").put("certificate", blogCrt).put("certificateKey", "")
                .put("caCertificate", "").put("aliases", "");
        FakeExchange kept = modify.apply(new JSONObject(form.toString()));
        check("saved with the key's field empty (" + kept.status + " " + kept.text() + ")", kept.status == 200
                && Files.readString(blogSsl.resolve("blog.example.com.key")).equals(blogKey));
        check("  its line: the certificate's fingerprint before and after, the key kept, never a key nor a certificate",
                last("SITE_UPDATED").matches("Admin\\|site=blog\\.example\\.com aliases=->- certificate=([0-9a-f]{16})>\\1 key=kept success=true\\|.*")
                        && !String.join("\n", audit("SITE_UPDATED")).contains("-----"));
        FakeExchange given = modify.apply(new JSONObject(form.toString()).put("certificateKey", blogKey));
        check("saved with the key given in the field (" + given.status + " " + given.text() + "): its line says key=new", given.status == 200
                && Files.readString(blogSsl.resolve("blog.example.com.key")).equals(blogKey)
                && last("SITE_UPDATED").matches("Admin\\|site=blog\\.example\\.com aliases=->- certificate=([0-9a-f]{16})>\\1 key=new success=true\\|.*")
                && !String.join("\n", audit("SITE_UPDATED")).contains("-----"));
        // The site's file drawn as it was: nginx is asked by the reload alone (its own test first), and refuses.
        NginxControl.test = () -> "nginx: [emerg] refused by the test";
        FakeExchange refusedSave = modify.apply(new JSONObject(form.toString()));
        NginxControl.test = () -> null;
        check("nginx refusing the save: 500, the key as it was, its line with success=false (" + refusedSave.status + " " + refusedSave.text() + ")",
                refusedSave.status == 500 && !refusedSave.json().getBoolean("success") && !refusedSave.json().optString("error").isEmpty()
                && !refusedSave.json().has("message") && Files.readString(blogSsl.resolve("blog.example.com.key")).equals(blogKey)
                && last("SITE_UPDATED").matches("Admin\\|site=blog\\.example\\.com aliases=->- certificate=([0-9a-f]{16})>\\1 key=kept success=false\\|.*"));
        FakeExchange noKey = modify.apply(new JSONObject(form.toString()).put("domain", "shop.example.com"));
        check("a site with no key of its own and the field empty: 400, the key is not valid", noKey.status == 400
                && noKey.json().optString("error").equals(I18n.tr("server.vhost.keyInvalid")));
        FakeExchange linkKey = modify.apply(new JSONObject(form.toString()).put("domain", "link.example.com"));
        check("a site whose key is a link and the field empty: 400, the link never read", linkKey.status == 400
                && linkKey.json().optString("error").equals(I18n.tr("server.vhost.keyInvalid")));
        // Its file changed by hand to name a certificate of somebody's, as certbot keeps them (live/ is links): the site's is that one.
        Path conf = VirtualHost.vhosts.resolve("blog.example.com.conf"), others = Files.createDirectories(VirtualHost.sites.resolveSibling(VirtualHost.sites.getFileName() + "-of-others")),
                live = Files.createDirectories(others.resolve("live"));
        VhostRoutesTest.selfSigned(others, "blog.example.com");
        for (String n : List.of("crt", "key")) Files.createSymbolicLink(live.resolve("site." + n), others.resolve("blog.example.com." + n));
        String drawn = Files.readString(conf), named = drawn.replaceAll("ssl_certificate [^;]+;", "ssl_certificate " + live.resolve("site.crt") + ";")
                .replaceAll("ssl_certificate_key [^;]+;", "ssl_certificate_key " + live.resolve("site.key") + ";");
        String theirs = Files.readString(others.resolve("blog.example.com.crt")), theirKey = Files.readString(others.resolve("blog.example.com.key"));
        check("the panel's own certificate in its file: the site's ssl/", SiteConfig.certificate("blog.example.com").panels() && SiteAcme.certificateInUse("blog.example.com").equals(blogCrt));
        Files.writeString(conf, named);
        SiteConfig.Certificate c = SiteConfig.certificate("blog.example.com");
        check("another one written there by hand: that one is read, its links followed", !named.equals(drawn) && !c.panels() && c.text().equals(theirs) && c.keyText().equals(theirKey)
                && SiteAcme.certificateInUse("blog.example.com").equals(theirs) && SiteAcme.inUse("blog.example.com") != null);
        JSONObject card = SiteCertificate.answer("blog.example.com");
        check("  the page's card names it, and says Let's Encrypt does not renew it", card.getString("another").equals(live.resolve("site.crt").toString()) && !card.getBoolean("letsEncrypt"));
        org.daemoxcp.web.i18n.Translated no = SiteAcme.issue("blog.example.com", false, l -> { });
        check("  no certificate is asked for that would not be used (" + no + ")", no != null && no.english().contains(live.resolve("site.crt").toString()));
        JSONObject diagnosed = SslDiagnostics.diagnoseDomain("blog.example.com", conf, VirtualHost.sites.toString());
        check("  the certificate check looks at it", diagnosed.getJSONObject("certificate").getBoolean("valid_pem") && diagnosed.getBoolean("cert_key_match")
                && diagnosed.getJSONObject("vhost_config").getBoolean("ssl_certificate_exists"));
        FakeExchange same = modify.apply(new JSONObject(form.toString()).put("certificate", theirs));
        check("  the page saved with it: done, nothing written over the certificates (" + same.status + " " + same.text() + ")", same.status == 200 && Files.readString(conf).equals(named)
                && Files.readString(blogSsl.resolve("blog.example.com.crt")).equals(blogCrt) && Files.readString(others.resolve("blog.example.com.crt")).equals(theirs));
        FakeExchange pasted = modify.apply(new JSONObject(form.toString()).put("certificateKey", blogKey));
        check("  another one pasted: refused, with the lines that have no place, and nothing changed (" + pasted.status + " " + pasted.text() + ")", pasted.status == 500
                && pasted.json().getString("error").contains("ssl_certificate ") && Files.readString(conf).equals(named) && Files.readString(blogSsl.resolve("blog.example.com.crt")).equals(blogCrt));
        Files.writeString(conf, named.replace(live.resolve("site.crt").toString(), "/usr/local/certs/$ssl_server_name.crt"));
        c = SiteConfig.certificate("blog.example.com");
        check("  a path with a variable: known only to nginx, not said missing", !c.panels() && c.file() == null && c.text().isEmpty()
                && !SslDiagnostics.diagnoseDomain("blog.example.com", conf, VirtualHost.sites.toString()).getJSONObject("vhost_config").has("ssl_certificate_exists"));
        Files.delete(blogSsl.resolve("blog.example.com.crt"));
        Files.createSymbolicLink(blogSsl.resolve("blog.example.com.crt"), others.resolve("blog.example.com.crt"));
        Files.writeString(conf, drawn);
        check("  a link in the site's own folder is not followed", SiteAcme.certificateInUse("blog.example.com").isEmpty());
        Files.writeString(conf, drawn.replaceAll("ssl_certificate_key [^;]+;", "ssl_certificate_key " + others.resolve("blog.example.com.key") + ";"));
        check("  not even when its file names another key", !SiteConfig.certificate("blog.example.com").panels() && SiteAcme.certificateInUse("blog.example.com").isEmpty());
        Files.delete(blogSsl.resolve("blog.example.com.crt"));
        Files.writeString(blogSsl.resolve("blog.example.com.crt"), blogCrt);
        Files.writeString(conf, drawn);
        // The certificate not written (a folder where its file goes, with a file in it): refused, said with the errors' kinds,
        // never a path (rule r19); everything put back by hand after.
        Path crt = blogSsl.resolve("blog.example.com.crt");
        java.util.Map<Path, byte[]> before = new java.util.LinkedHashMap<>();
        for (String n : List.of("blog.example.com.crt", "blog.example.com.key", "blog.example.com.ca-bundle.crt"))
            before.put(blogSsl.resolve(n), Files.isRegularFile(blogSsl.resolve(n), LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(blogSsl.resolve(n)) : null);
        Files.delete(crt);
        Files.createDirectories(crt);
        Files.writeString(crt.resolve("inside"), "x");
        FakeExchange notWritten;
        try {
            notWritten = modify.apply(new JSONObject(form.toString()));
        } finally {
            Files.delete(crt.resolve("inside"));
            Files.delete(crt);
            for (var e : before.entrySet()) {
                if (e.getValue() == null) Files.deleteIfExists(e.getKey());
                else Files.write(e.getKey(), e.getValue());
            }
        }
        check("a certificate that cannot be written: 500, its kind said, never a path (" + notWritten.text() + ")", notWritten.status == 500
                && notWritten.json().optString("error").contains("not written: ") && notWritten.json().optString("error").contains("Exception")
                && !notWritten.text().contains(blogSsl.toString()) && !notWritten.text().contains("/blog.example.com")
                && last("SITE_UPDATED").endsWith("success=false|" + FakeExchange.IP));
    }

    // ===================== the backups =====================

    static void backups(Path base) throws Exception {
        OUT.println("\n== /api/website_backups ==");
        WebsiteBackupsApi api = new WebsiteBackupsApi();
        Path dir = Files.createDirectories(base.resolve("websites_backups"));
        java.lang.reflect.Field folder = WebsiteBackupsApi.class.getDeclaredField("backupsDir");
        folder.setAccessible(true);
        folder.set(null, dir);
        String name = "blog_example_com_20261205_101010.zip", older = "shop_example_com_20261204_090000.zip";
        byte[] zip = new byte[3000];
        new java.util.Random(7).nextBytes(zip);
        Files.write(dir.resolve(name), zip);
        Files.write(dir.resolve(older), new byte[] { 1, 2, 3 });
        Files.setLastModifiedTime(dir.resolve(older), java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2026-12-04T09:00:00Z")));
        Path outside = Files.writeString(base.resolve("secret.zip"), "SECRET");
        Files.createSymbolicLink(dir.resolve("link_example_com_20261205_101010.zip"), outside);
        Files.writeString(dir.resolve("notes.zip"), "not a backup's name");

        FakeExchange list = call(api, "GET", "/api/website_backups/list", null, null);
        check("the list: the backups only, newest first, never a link or another name (" + list.text() + ")", list.status == 200
                && list.json().getJSONArray("backups").length() == 2
                && list.json().getJSONArray("backups").getJSONObject(0).getString("name").equals(name)
                && list.json().getJSONArray("backups").getJSONObject(0).getString("size").equals("2.9 KB")
                && list.json().getJSONArray("backups").getJSONObject(1).getString("name").equals(older));
        check("  the list by POST: 405 with Allow GET", call(api, "POST", "/api/website_backups/list", "{}", csrf).status == 405);

        String dl = "/api/website_backups/download?file=";
        FakeExchange checked = call(api, "GET", dl + name + "&check=1", null, null);
        check("check=1: only whether it can be taken, nothing of the file", checked.status == 200 && checked.json().getBoolean("success")
                && checked.json().getString("name").equals(name) && checked.json().length() == 2);
        check("  check with another value: 400, never taken as either", refused(call(api, "GET", dl + name + "&check=0", null, null), 400,
                "server.common.badRequest") && refused(call(api, "GET", dl + name + "&check=true", null, null), 400, "server.common.badRequest"));
        int before = audit("BACKUP_DOWNLOADED").size();
        FakeExchange taken = call(api, "GET", dl + name, null, null);
        check("the download: the file's bytes, as an attachment with its name, never kept", taken.status == 200
                && java.util.Arrays.equals(taken.output.toByteArray(), zip)
                && ("attachment; filename=\"" + name + "\"").equals(taken.responseHeaders.getFirst("Content-Disposition"))
                && "application/zip".equals(taken.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(taken.responseHeaders.getFirst("Cache-Control")));
        check("  its line: the name and the size; the check had none", audit("BACKUP_DOWNLOADED").size() == before + 1
                && last("BACKUP_DOWNLOADED").equals("Admin|name=" + name + " size=3000 success=true|" + FakeExchange.IP));
        for (String no : new String[] { "../secret.zip", "..%2Fsecret.zip", "notes.zip", "%2Fetc%2Fpasswd", name + "%00", "", "BLOG.zip" })
            check("download \"" + no + "\": 400, the name is not a backup's", refused(call(api, "GET", dl + no, null, null), 400, "server.sqlExport.badName"));
        check("download without the parameter: 400", refused(call(api, "GET", "/api/website_backups/download", null, null), 400, "server.sqlExport.badName"));
        FakeExchange viaLink = call(api, "GET", dl + "link_example_com_20261205_101010.zip", null, null);
        check("a backup's name that is a link: 404, never followed", refused(viaLink, 404, "server.sqlExport.notFound") && !viaLink.text().contains("SECRET"));
        check("a backup that is not there: 404", refused(call(api, "GET", dl + "blog_example_com_20200101_000000.zip", null, null), 404,
                "server.sqlExport.notFound"));
        check("the download by POST: 405", call(api, "POST", dl + name, "{}", csrf).status == 405);
        String folderName = "dir_example_com_20261205_101010.zip";
        Files.createDirectories(dir.resolve(folderName));
        check("a folder with a backup's name: 404 to the check and to the download (a folder opens too)",
                refused(call(api, "GET", dl + folderName + "&check=1", null, null), 404, "server.sqlExport.notFound")
                        && refused(call(api, "GET", dl + folderName, null, null), 404, "server.sqlExport.notFound"));
        check("  not deleted either", refused(post(api, "/api/website_backups/delete", new JSONObject().put("filename", folderName).toString()), 404,
                "server.sqlExport.notFound") && Files.isDirectory(dir.resolve(folderName)));
        check("  not listed", call(api, "GET", "/api/website_backups/list", null, null).json().getJSONArray("backups").length() == 2);
        check("a link's check: 404 too", refused(call(api, "GET", dl + "link_example_com_20261205_101010.zip&check=1", null, null), 404,
                "server.sqlExport.notFound"));

        String delete = "/api/website_backups/delete";
        check("delete without the token: 403, the file there", refused(call(api, "POST", delete, new JSONObject().put("filename", older).toString(), null), 403,
                "server.common.invalidToken") && Files.exists(dir.resolve(older)));
        check("delete by GET: 405", call(api, "GET", delete + "?filename=" + older, null, csrf).status == 405 && Files.exists(dir.resolve(older)));
        check("delete \"../secret.zip\": 400, the file outside there", refused(post(api, delete, new JSONObject().put("filename", "../secret.zip").toString()), 400,
                "server.sqlExport.badName") && Files.exists(outside));
        check("delete a link: 404, the link and what it points to there", refused(post(api, delete,
                new JSONObject().put("filename", "link_example_com_20261205_101010.zip").toString()), 404, "server.sqlExport.notFound")
                && Files.isSymbolicLink(dir.resolve("link_example_com_20261205_101010.zip")) && Files.exists(outside));
        FakeExchange deleted = post(api, delete, new JSONObject().put("filename", older).toString());
        check("delete a backup: gone, its line", deleted.status == 200 && deleted.json().getBoolean("success") && !Files.exists(dir.resolve(older))
                && last("BACKUP_DELETED").equals("Admin|name=" + older + " success=true|" + FakeExchange.IP));
        check("delete it again: 404", refused(post(api, delete, new JSONObject().put("filename", older).toString()), 404, "server.sqlExport.notFound"));

        String create = "/api/website_backups/create";
        check("create for a name that is no site's: 404, nothing made", refused(post(api, create, "{\"domain\":\"config\"}"), 404, "server.vhost.notFound")
                && refused(post(api, create, "{\"domain\":\"missing.example.com\"}"), 404, "server.vhost.notFound"));
        Path noFolder = VirtualHost.vhosts.resolve("nofolder.example.com.conf");
        write(noFolder, "server {\n    server_name nofolder.example.com;\n}\n");
        check("create for a site without its folder: 404, said", refused(post(api, create, "{\"domain\":\"nofolder.example.com\"}"), 404,
                "server.backups.noDomainDir") && !Files.exists(base.resolve("nofolder.example.com")));
        Files.delete(noFolder);
        check("create by GET: 405", call(api, "GET", create + "?domain=blog.example.com", null, csrf).status == 405);
        check("create without the token: 403", refused(call(api, "POST", create, "{\"domain\":\"blog.example.com\"}", null), 403, "server.common.invalidToken"));
        check("another path: 404", call(api, "GET", "/api/website_backups/other", null, null).status == 404);

        // A backup made: in the backups' folder, named as the panel names them, root's only, with its line.
        FakeExchange made = post(api, create, "{\"domain\":\"blog.example.com\"}");
        String madeName = made.json().optString("filename");
        check("create a backup of a site: made (" + made.text() + "), named as the panel names them, root's only, its line", made.status == 200
                && made.json().getBoolean("success") && madeName.matches("blog_example_com_[0-9]{8}_[0-9]{6}\\.zip")
                && Files.isRegularFile(dir.resolve(madeName), LinkOption.NOFOLLOW_LINKS) && mode(dir.resolve(madeName)).equals("rw-------")
                && last("BACKUP_CREATED").equals("Admin|site=blog.example.com name=" + madeName + " success=true|" + FakeExchange.IP));
        Files.delete(dir.resolve(madeName));
        // One that takes long: a number, asked for on the list's address by who started it, until the archive is there.
        java.time.Duration keepWait = FileJobs.waitFor;
        FileJobs.waitFor = java.time.Duration.ZERO;
        int madeLines = audit("BACKUP_CREATED").size();
        FakeExchange going = post(api, create, "{\"domain\":\"blog.example.com\"}");
        String number = going.json().optString("running");
        FakeExchange second = post(api, create, "{\"domain\":\"blog.example.com\"}");
        check("a backup that takes long: a number to ask with (" + going.text() + "), a second one of the same site refused meanwhile", going.status == 200
                && number.matches("[0-9a-f]{64}") && !going.json().has("filename") && (refused(second, 409, "server.w.fm.busy") || second.json().has("running")));
        FileJobs.waitFor = keepWait;
        String askJob = "/api/website_backups/list?site=blog.example.com&job=";
        FakeExchange end = call(api, "GET", askJob + number, null, null);
        for (int i = 0; i < 20 && end.json().has("running"); i++) end = call(api, "GET", askJob + number, null, null);
        String longName = end.json().optString("filename");
        check("  then its archive, with its size (" + end.text() + "), its line for who asked", end.status == 200 && Files.isRegularFile(dir.resolve(longName), LinkOption.NOFOLLOW_LINKS)
                && !end.json().optString("size").isEmpty() && audit("BACKUP_CREATED").size() > madeLines
                && last("BACKUP_CREATED").startsWith("Admin|site=blog.example.com name=blog_example_com_"));
        check("  another number, or another site's: 409, said", refused(call(api, "GET", askJob + "0".repeat(64), null, null), 409, "server.backups.jobGone")
                && refused(call(api, "GET", "/api/website_backups/list?site=shop.example.com&job=" + number, null, null), 409, "server.backups.jobGone"));
        for (int i = 0; i < 200 && FileJobs.working("blog.example.com"); i++) Thread.sleep(50);
        Files.deleteIfExists(dir.resolve(longName));
        if (second.json().has("running")) {
            String other = call(api, "GET", askJob + second.json().getString("running"), null, null).json().optString("filename");
            if (!other.isEmpty()) Files.deleteIfExists(dir.resolve(other));
        }
        // The backups' folder immutable (the system's flag, which binds root too): not made, said, its line with success=false.
        org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(10), "/bin/chflags", "schg", dir.toString());
        FakeExchange notMade;
        try {
            notMade = post(api, create, "{\"domain\":\"blog.example.com\"}");
        } finally {
            org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(10), "/bin/chflags", "noschg", dir.toString());
        }
        check("a backup that cannot be written: 500, said, its line with success=false (" + notMade.text() + ")", notMade.status == 500
                && !notMade.json().getBoolean("success") && last("BACKUP_CREATED").matches(
                        "Admin\\|site=blog\\.example\\.com name=blog_example_com_[0-9]{8}_[0-9]{6}\\.zip success=false\\|.*"));

        // The backups' folder itself a link: nothing listed, nothing taken through it.
        Path real = Files.move(dir, base.resolve("websites_backups.real"));
        Files.createSymbolicLink(dir, real);
        check("the backups' folder a link: nothing listed", call(api, "GET", "/api/website_backups/list", null, null).json().getJSONArray("backups").isEmpty());
        check("  nothing taken through it", refused(call(api, "GET", dl + name, null, null), 404, "server.sqlExport.notFound"));
        check("  nothing deleted through it", refused(post(api, delete, new JSONObject().put("filename", name).toString()), 404, "server.sqlExport.notFound")
                && Files.exists(real.resolve(name)));
    }

    // ===================== the keys of every site, nginx's file =====================

    static void sslPermissions() throws Exception {
        OUT.println("\n== /api/fix_all_ssl_permissions ==");
        FixAllSslPermissionsApi api = new FixAllSslPermissionsApi();
        String uri = "/api/fix_all_ssl_permissions";
        check("a body: 400, never read whole", refused(post(api, uri, "{}"), 400, "server.common.badRequest"));
        FakeExchange get = call(api, "GET", uri, null, csrf);
        check("GET: 405 with Allow POST", get.status == 405 && "POST".equals(get.responseHeaders.getFirst("Allow")));
        check("no token: 403", refused(call(api, "POST", uri, null, null), 403, "server.common.invalidToken"));
        FakeExchange done = post(api, uri, null);
        java.util.Set<String> fixed = new java.util.HashSet<>(), failedSites = new java.util.HashSet<>();
        for (Object o : done.json().optJSONArray("fixed")) fixed.add(((JSONObject) o).getString("domain"));
        for (Object o : done.json().optJSONArray("failed")) failedSites.add(((JSONObject) o).getString("domain"));
        Path linkKey = VirtualHost.sslFolder("link.example.com").resolve("link.example.com.key");
        Path blogKey = VirtualHost.sslFolder("blog.example.com").resolve("blog.example.com.key");
        check("every site's keys made root's; a key that is a link taken away, never followed (" + done.text() + ")", done.status == 200
                && fixed.equals(java.util.Set.of("blog.example.com", "shop.example.com", "link.example.com")) && failedSites.isEmpty()
                && done.json().getBoolean("nginx_reloaded") && !Files.exists(linkKey, LinkOption.NOFOLLOW_LINKS)
                && Files.readString(blogKey).contains("PRIVATE KEY") && mode(blogKey).equals("rw-------")
                && mode(VirtualHost.sslFolder("blog.example.com")).equals("rwx------"));
        check("  its line with the counts", last("SITES_KEYS_SECURED").equals("Admin|fixed=3 failed=0 reloaded=true success=true|" + FakeExchange.IP));
        // A key with another name somewhere (a hard link): left as it is (SafeTree), so not root's alone after: said failed.
        Path shopSsl = VirtualHost.sslFolder("shop.example.com"), shopKey = shopSsl.resolve("shop.example.com.key"),
                elsewhere = VirtualHost.sitesRoot().resolve("shop.example.com").resolve("elsewhere.key");
        write(elsewhere, "-----BEGIN PRIVATE KEY-----\nx\n-----END PRIVATE KEY-----\n");
        Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rw-r--r--"));
        Files.createDirectories(shopSsl);
        Files.createLink(shopKey, elsewhere);
        FakeExchange linked;
        try {
            linked = post(api, uri, null);
        } finally {
            Files.delete(shopKey);
            Files.delete(shopSsl);
            Files.delete(elsewhere);
        }
        java.util.Set<String> linkedFixed = new java.util.HashSet<>(), linkedFailed = new java.util.HashSet<>();
        for (Object o : linked.json().optJSONArray("fixed")) linkedFixed.add(((JSONObject) o).getString("domain"));
        for (Object o : linked.json().optJSONArray("failed")) linkedFailed.add(((JSONObject) o).getString("domain"));
        check("a key hard-linked elsewhere: left as it is, its site said failed, the others fixed (" + linked.text() + ")", linked.status == 200
                && linkedFailed.equals(java.util.Set.of("shop.example.com")) && linkedFixed.equals(java.util.Set.of("blog.example.com", "link.example.com"))
                && linked.json().getInt("failed_count") == 1);
        check("  its line: failed=1, success=false", last("SITES_KEYS_SECURED").equals("Admin|fixed=2 failed=1 reloaded=true success=false|" + FakeExchange.IP));
        Path keep = VirtualHost.vhosts;
        int[] reloads = {0};
        NginxControl.reload = () -> { reloads[0]++; return RELOAD.getAsBoolean(); };
        try {
            VirtualHost.vhosts = Files.createDirectories(keep.resolveSibling("no-vhosts"));
            FakeExchange none = post(api, uri, null);
            check("no site: nothing fixed, nginx not reloaded for nothing", none.status == 200 && none.json().getInt("fixed_count") == 0
                    && !none.json().getBoolean("nginx_reloaded") && reloads[0] == 0
                    && last("SITES_KEYS_SECURED").equals("Admin|fixed=0 failed=0 reloaded=false success=true|" + FakeExchange.IP));
            // The sites' folder missing: said as such (404), nothing reloaded, no line of keys secured.
            VirtualHost.vhosts = keep.resolveSibling("no-such-vhosts");
            String lineBefore = last("SITES_KEYS_SECURED");
            FakeExchange missing = post(api, uri, null);
            check("the sites' folder missing: 404, said as such, nothing reloaded, no line (" + missing.text() + ")", missing.status == 404
                    && I18n.tr("server.vhost.check.noDir").equals(missing.json().optString("error")) && !missing.text().contains("no-such-vhosts") && !missing.json().has("fixed") && reloads[0] == 0
                    && last("SITES_KEYS_SECURED").equals(lineBefore));
        } finally {
            VirtualHost.vhosts = keep;
            NginxControl.reload = RELOAD;
        }
    }

    static void nginxHealth(Path base) throws Exception {
        OUT.println("\n== /api/nginx_health ==");
        NginxHealthApi api = new NginxHealthApi();
        String uri = "/api/nginx_health";
        Path keepConf = NginxRepair.conf;
        try {
            NginxRepair.conf = base.resolve("nginx.conf");
            Files.writeString(NginxRepair.conf, "events {}\nhttp {\n    include mime.types;\n}\n");
            FakeExchange read = call(api, "GET", uri, null, null);
            check("the diagnosis: JSON, made (success), not healthy, the include said missing (" + read.status + ")", read.status == 200
                    && read.json().getBoolean("success") && !read.json().getBoolean("healthy")
                    && read.text().contains(I18n.tr("server.health.includeMissing"))
                    && "application/json; charset=utf-8".equals(read.responseHeaders.getFirst("Content-Type")));
            Path keepVhosts = VirtualHost.vhosts;
            VirtualHost.vhosts = base.resolve("no-such-vhosts");
            FakeExchange noFolder = call(api, "GET", uri, null, null);
            VirtualHost.vhosts = keepVhosts;
            check("the sites' folder missing: said, never its path (rule r19)", noFolder.json().getJSONArray("issues").toList().contains(
                    I18n.tr("server.vhost.check.noDir")) && !noFolder.text().contains("no-such-vhosts"));
            String before = Files.readString(NginxRepair.conf);
            check("a repair with a body: 400, nothing changed", refused(post(api, uri, "{}"), 400, "server.common.badRequest")
                    && Files.readString(NginxRepair.conf).equals(before));
            check("a repair without the token: 403, nothing changed", refused(call(api, "POST", uri, null, null), 403, "server.common.invalidToken")
                    && Files.readString(NginxRepair.conf).equals(before));
            FakeExchange put = call(api, "PUT", uri, null, csrf);
            check("PUT: 405 with Allow GET, POST", put.status == 405 && "GET, POST".equals(put.responseHeaders.getFirst("Allow")));

            // The repair: nginx's restart replaced (NginxRepair.restart), the server's never touched.
            int[] restarts = {0};
            NginxRepair.restart = (fixed, failedOnes) -> { restarts[0]++; fixed.add("restarted (test)"); };
            FakeExchange repaired = post(api, uri, null);
            String after = Files.readString(NginxRepair.conf);
            // 200 only when nothing failed and the diagnosis after finds nothing (this machine's nginx, its ports, its
            // files decide that here); otherwise 500 with what was done: never a 200 whose "success" is false.
            JSONObject afterRepair = repaired.json();
            boolean whole = afterRepair.getJSONArray("failed").isEmpty() && afterRepair.getJSONObject("diagnosis_after").getBoolean("healthy");
            check("the repair: 200 and success only when whole (" + whole + "), else 500 said, the fields kept, no \"repaired\" (" + repaired.text() + ")",
                    (whole ? repaired.status == 200 && afterRepair.getBoolean("success") && !afterRepair.has("error")
                            : repaired.status == 500 && !afterRepair.getBoolean("success")
                                    && afterRepair.getString("error").equals(I18n.tr("server.health.fix.notAll")))
                            && afterRepair.has("fixed") && !afterRepair.has("repaired"));
            check("the repair: the include in the http block, the file of before kept, nginx restarted once",
                    NginxRepair.includedInHttp(after) && after.startsWith("events {}\nhttp {\n    include mime.types;\n")
                            && Files.readString(base.resolve("nginx.conf.before-repair")).equals(before) && restarts[0] == 1);
            check("  its line: changed, not put back, from the administrator's address (" + last("NGINX_REPAIRED") + ")",
                    last("NGINX_REPAIRED").startsWith("Admin|changed=true put_back=false fixed=") && last("NGINX_REPAIRED").endsWith("|" + FakeExchange.IP));
            // nginx refuses what the repair wrote: put back, never restarted on it.
            Files.writeString(NginxRepair.conf, before);
            NginxControl.test = () -> "nginx: [emerg] refused by the test";
            FakeExchange refusedRepair = post(api, uri, null);
            check("nginx refusing the repaired file: 500, put back as it was, not restarted, said (" + refusedRepair.text() + ")", refusedRepair.status == 500
                    && !refusedRepair.json().getBoolean("success") && refusedRepair.json().getString("error").equals(I18n.tr("server.health.fix.notAll"))
                    && Files.readString(NginxRepair.conf).equals(before) && restarts[0] == 1
                    && refusedRepair.json().getJSONArray("failed").toList().contains(I18n.tr("server.health.fix.putBack"))
                    && refusedRepair.json().getJSONArray("failed").toList().contains(I18n.tr("server.health.fix.stillFails")));
            check("  its line: put back, success=false", last("NGINX_REPAIRED").startsWith("Admin|changed=false put_back=true fixed=0 failed=2 ")
                    && last("NGINX_REPAIRED").endsWith(" success=false|" + FakeExchange.IP));
            // A repair that did all its part while the diagnosis after still finds something (here the sites' folder gone):
            // a failure, 500, with the diagnosis that says what is left, never "repaired".
            NginxControl.test = () -> null;
            Files.writeString(NginxRepair.conf, before);
            VirtualHost.vhosts = base.resolve("no-such-vhosts");
            FakeExchange stillIll;
            try {
                stillIll = post(api, uri, null);
            } finally {
                VirtualHost.vhosts = keepVhosts;
            }
            check("a repair done whose diagnosis after still finds something: 500, said, nothing failed, the diagnosis in the answer ("
                    + stillIll.status + ")", stillIll.status == 500 && !stillIll.json().getBoolean("success")
                    && stillIll.json().getString("error").equals(I18n.tr("server.health.fix.notAll"))
                    && stillIll.json().getJSONArray("failed").isEmpty() && !stillIll.json().getJSONObject("diagnosis_after").getBoolean("healthy")
                    && restarts[0] == 2 && last("NGINX_REPAIRED").contains(" failed=0 ") && last("NGINX_REPAIRED").endsWith(" success=false|" + FakeExchange.IP));
        } finally {
            NginxRepair.conf = keepConf;
            NginxControl.test = () -> null;
        }
    }

    // ===================== the other pages of the sites =====================

    static void others(Path base, String blogCrt) throws Exception {
        OUT.println("\n== /get_vhosts: the sites the panel has, nothing else ==");
        Path linkConf = VirtualHost.vhosts.resolve("linked.example.com.conf"), oddConf = VirtualHost.vhosts.resolve("Odd Name.conf"),
                copyConf = VirtualHost.vhosts.resolve("blog.example.com.conf.backup");
        // A link in root's own folder to a site's file kept elsewhere (a configuration in git): nginx reads it, so it is a site. One that leads nowhere is not.
        Path elsewhere = Files.createDirectories(base.resolve("in-git")).resolve("linked.conf"), lostConf = VirtualHost.vhosts.resolve("lost.example.com.conf");
        write(elsewhere, "server {\n    server_name linked.example.com;\n}\n");
        Files.createSymbolicLink(linkConf, elsewhere);
        Files.createSymbolicLink(lostConf, base.resolve("in-git/nothing.conf"));
        write(oddConf, "server {}\n");
        write(copyConf, "server {}\n");
        org.daemoxcp.web.handlers.vhost.ListVhosts list = new org.daemoxcp.web.handlers.vhost.ListVhosts();
        FakeExchange all = call(list, "GET", "/get_vhosts", null, null);
        List<Object> names = all.json().getJSONArray("sites").toList();
        check("the list: the panel's sites " + names + ", one that is a link too, never a link to nothing, a name that is no site's or a copy", all.status == 200
                && all.json().getBoolean("success")
                && names.equals(new ArrayList<Object>(VirtualHost.inventory())) && names.containsAll(List.of("blog.example.com", "shop.example.com", "linked.example.com"))
                && !all.text().contains("lost") && !all.text().contains("Odd") && !all.text().contains("backup"));
        check("  JSON with its charset, never kept", "application/json; charset=utf-8".equals(all.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(all.responseHeaders.getFirst("Cache-Control")));
        FakeExchange listPost = call(list, "POST", "/get_vhosts", "{}", csrf);
        check("POST: 405 with Allow GET, said in the panel's language as a refusal (until 06/12/2026 a list holding it)",
                refused(listPost, 405, "server.common.methodNotAllowed") && "GET".equals(listPost.responseHeaders.getFirst("Allow")));

        OUT.println("\n== /stats: the sites counted as the list gives them ==");
        org.daemoxcp.web.handlers.system.Stats stats = new org.daemoxcp.web.handlers.system.Stats();
        FakeExchange statsPut = call(stats, "PUT", "/stats", "", csrf);
        // In the pages' shape (PAGES-SHAPE.md): a refusal is {"success": false, "error"}, as the Home reads it.
        check("PUT: 405 with Allow GET, said in the panel's language as a refusal, with its charset, never kept", statsPut.status == 405
                && "GET".equals(statsPut.responseHeaders.getFirst("Allow")) && !statsPut.json().optBoolean("success", true)
                && statsPut.json().optString("error").equals(I18n.tr("server.common.methodNotAllowed"))
                && "application/json; charset=utf-8".equals(statsPut.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(statsPut.responseHeaders.getFirst("Cache-Control")));
        check("without a session: 401", FakeExchange.run(stats, new FakeExchange("GET", "/stats", null)).status == 401);
        String statsSource = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/Stats.java"));
        FakeExchange counted = call(stats, "GET", "/stats", null, null);
        check("the count: the list's own (VirtualHost.inventoryRead), so links and other names are never counted ("
                + counted.json().opt("vhosts") + ")", counted.status == 200 && counted.json().opt("vhosts") instanceof Integer n && n == names.size()
                && statsSource.contains("java.util.List<String> sites = org.daemoxcp.web.system.VirtualHost.inventoryRead();"));

        // A sites' folder that cannot be read is not "no sites" (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull
        // request 354): until 18/12/2026 the home page counted 0 sites, the Sites page said "no sites", the checks "no issues".
        Path realVhosts = VirtualHost.vhosts;
        Path notAFolder = base.resolve("vhosts-not-a-folder");
        write(notAFolder, "not a folder\n");
        VirtualHost.vhosts = notAFolder;
        try {
            FakeExchange unread = call(stats, "GET", "/stats", null, null);
            check("a sites' folder that cannot be read: /stats says null (the home page shows -), never 0",
                    unread.status == 200 && unread.json().has("vhosts") && unread.json().isNull("vhosts"));
            FakeExchange listUnread = call(list, "GET", "/get_vhosts", null, null);
            check("  the Sites list refused (" + listUnread.status + "), not \"no sites\"",
                    listUnread.status == 500 && !listUnread.json().optBoolean("success", true) && !listUnread.json().has("sites"));
            check("  the sites' checker: no folder said (the page's 404), never \"no issues\"", checkerSaysNotRead());
            check("  the TLS diagnosis: refused, never \"no site, all OK\"", !SslDiagnostics.report(null).optBoolean("success", true));
            check("  the work through every site reads none (VirtualHost.inventory)", VirtualHost.inventory().isEmpty());
            VirtualHost.vhosts = base.resolve("vhosts-never-made");
            FakeExchange none = call(stats, "GET", "/stats", null, null);
            check("a sites' folder not there at all (nginx not installed): 0 sites, read", none.status == 200
                    && none.json().opt("vhosts") instanceof Integer z && z == 0 && VirtualHost.inventoryRead().isEmpty());
        } finally {
            VirtualHost.vhosts = realVhosts;
        }
        check("the services asked with a time bound, their output read while they run (Shell.run), never waited for",
                statsSource.contains("Shell.run(java.time.Duration.ofSeconds(10), \"/usr/sbin/service\", serviceName, \"status\").success()")
                        && !statsSource.contains("waitFor()"));
        Files.delete(linkConf);
        Files.delete(lostConf);
        Files.delete(oddConf);
        Files.delete(copyConf);

        OUT.println("\n== /vhost_parent_certs: the name decoded once, in lower case ==");
        org.daemoxcp.web.handlers.vhost.VhostParentCertificates parents = new org.daemoxcp.web.handlers.vhost.VhostParentCertificates();
        FakeExchange upper = call(parents, "GET", "/vhost_parent_certs?domain=SUB.Blog.Example.COM", null, null);
        check("a name in capitals: its parent found all the same, DNS names ignore case (" + upper.text().length() + " characters)", upper.status == 200
                && upper.json().getBoolean("found") && upper.json().getString("parentDomain").equals("blog.example.com")
                && upper.json().getString("certificate").contains("BEGIN CERTIFICATE") && !upper.text().contains("PRIVATE"));
        FakeExchange once = call(parents, "GET", "/vhost_parent_certs?domain=sub%2Eblog.example.com", null, null);
        check("a dot written %2E: decoded once, found", once.status == 200 && once.json().getBoolean("found"));
        FakeExchange twice = call(parents, "GET", "/vhost_parent_certs?domain=sub%252Eblog.example.com", null, null);
        check("a dot written %252E: decoded once only, so not a name: 400, said (until 06/12/2026 a 200 with found false)",
                refused(twice, 400, "server.vhost.domainInvalidShort") && !twice.json().has("found"));
        // Only the new site's page asks: a name a new site may take, else 400 ("a..b" was looked for until 06/12/2026).
        boolean noneRefused = true;
        for (String q : new String[] { "", "?domain=", "?domain=a..b", "?domain=sub..blog.example.com", "?domain=-sub.blog.example.com", "?domain=config" })
            noneRefused &= refused(call(parents, "GET", "/vhost_parent_certs" + q, null, null), 400, "server.vhost.domainInvalidShort");
        check("  no name, or one no new site may take (a..b, an empty label, a label that starts with -, one of the panel's entries): 400, said",
                noneRefused);
        check("  a name that is: success with found", upper.json().getBoolean("success") && once.json().getBoolean("success"));
        FakeExchange parentsPost = call(parents, "POST", "/vhost_parent_certs?domain=sub.blog.example.com", "{}", csrf);
        check("POST: 405 with Allow GET, said in the panel's language, never kept", refused(parentsPost, 405, "server.common.methodNotAllowed")
                && "GET".equals(parentsPost.responseHeaders.getFirst("Allow")));
        check("  and the answers with their charset", "application/json; charset=utf-8".equals(upper.responseHeaders.getFirst("Content-Type")));

        OUT.println("\n== /api/vhost_https: the name as it came, every change in the audit ==");
        org.daemoxcp.web.handlers.vhost.VhostHttpsApi https = new org.daemoxcp.web.handlers.vhost.VhostHttpsApi();
        JSONObject switches = new JSONObject().put("noSniff", true).put("referrerPolicy", true).put("frameOptions", false).put("hstsPreload", false);
        int httpsLines = audit("SITE_SETTING").size();
        for (String no : new String[] { " blog.example.com", "blog.example.com ", "BLOG.example.com" })
            check("domain \"" + no + "\": 404, never trimmed into a site's name (r4)", refused(post(https, "/api/vhost_https",
                    new JSONObject(switches.toString()).put("domain", no).toString()), 404, "server.vhost.notFound"));
        check("  and no line for them", audit("SITE_SETTING").size() == httpsLines);
        check("a body over 4 KB: 413, said as too large", refused(post(https, "/api/vhost_https",
                new JSONObject(switches.toString()).put("domain", "blog.example.com").put("x", "a".repeat(5000)).toString()), 413, "server.common.tooLarge"));
        SiteConfig.Headers was = SiteConfig.settings("blog.example.com").headers();
        String wasLine = "nosniff:" + (was.noSniff() ? 1 : 0) + ",referrer:" + (was.referrerPolicy() ? 1 : 0) + ",frames:" + (was.frameOptions() ? 1 : 0)
                + ",preload:" + (was.hstsPreload() ? 1 : 0);
        FakeExchange set = post(https, "/api/vhost_https", new JSONObject(switches.toString()).put("domain", "blog.example.com").toString());
        check("set: 200, never kept; its line with the four switches before and after (" + last("SITE_SETTING") + ")", set.status == 200
                && "no-store".equals(set.responseHeaders.getFirst("Cache-Control"))
                && last("SITE_SETTING").equals("Admin|site=blog.example.com name=https before=" + wasLine
                        + " after=nosniff:1,referrer:1,frames:0,preload:0 success=true|" + FakeExchange.IP));
        NginxControl.test = () -> "nginx: [emerg] refused by the test";
        FakeExchange notSet = post(https, "/api/vhost_https", new JSONObject(switches.toString()).put("domain", "blog.example.com")
                .put("frameOptions", true).toString());
        NginxControl.test = () -> null;
        check("nginx refusing it: 500, its line with success=false", notSet.status == 500 && !notSet.json().getBoolean("success")
                && last("SITE_SETTING").equals("Admin|site=blog.example.com name=https before=nosniff:1,referrer:1,frames:0,preload:0"
                        + " after=nosniff:1,referrer:1,frames:1,preload:0 success=false|" + FakeExchange.IP));

        OUT.println("\n== /api/vhost_certificate: the name as it came ==");
        org.daemoxcp.web.handlers.vhost.VhostCertificateApi certificates = new org.daemoxcp.web.handlers.vhost.VhostCertificateApi();
        for (String no : new String[] { " blog.example.com", "blog.example.com\n" })
            check("domain \"" + no.replace("\n", "\\n") + "\": 404, never trimmed into a site's name (r4)", refused(post(certificates, "/api/vhost_certificate",
                    new JSONObject().put("domain", no).put("letsEncrypt", false).toString()), 404, "server.vhost.notFound"));
        check("a body over 4 KB: 413, said as too large", refused(post(certificates, "/api/vhost_certificate",
                new JSONObject().put("domain", "blog.example.com").put("x", "a".repeat(5000)).toString()), 413, "server.common.tooLarge"));

        OUT.println("\n== /vhost_cf_sync and /delete_vhost: their audit lines ==");
        write(VirtualHost.vhosts.resolve("gone.example.com.conf"), "server {\n    server_name gone.example.com;\n}\n");
        write(base.resolve("gone.example.com/public_html/index.html"), "gone\n");
        org.daemoxcp.web.handlers.vhost.VhostCloudflareSync sync = new org.daemoxcp.web.handlers.vhost.VhostCloudflareSync();
        FakeExchange off = FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                new JSONObject().put("vhost", "gone.example.com").put("enabled", false).toString()).withCookie().withToken(csrf));
        check("Cloudflare's sync off for a site: its line, before and after (" + last("SITE_SETTING") + ")", off.status == 200
                && last("SITE_SETTING").equals("Admin|site=gone.example.com name=cloudflare_sync before=true after=false success=true|" + FakeExchange.IP));
        int syncLines = audit("SITE_SETTING").size();
        check("a name that is no site's: 404, no line", FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                new JSONObject().put("vhost", "missing.example.com").put("enabled", true).toString()).withCookie().withToken(csrf)).status == 404
                && audit("SITE_SETTING").size() == syncLines);
        // The database refusing the setting: said as not saved, never as saved.
        try (java.sql.Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("CREATE TRIGGER test_no_sync_insert BEFORE INSERT ON settings WHEN NEW.name LIKE 'vhost.cf!_sync.%' ESCAPE '!'"
                    + " BEGIN SELECT RAISE(ABORT, 'refused'); END");
            st.executeUpdate("CREATE TRIGGER test_no_sync_update BEFORE UPDATE ON settings WHEN NEW.name LIKE 'vhost.cf!_sync.%' ESCAPE '!'"
                    + " BEGIN SELECT RAISE(ABORT, 'refused'); END");
        }
        FakeExchange notSaved;
        try {
            notSaved = FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                    new JSONObject().put("vhost", "gone.example.com").put("enabled", true).toString()).withCookie().withToken(csrf));
        } finally {
            try (java.sql.Statement st = Main.dbManager.get_connection().createStatement()) {
                st.executeUpdate("DROP TRIGGER test_no_sync_insert");
                st.executeUpdate("DROP TRIGGER test_no_sync_update");
            }
        }
        check("the setting not saved: 500, said as not saved, never as saved; its line with success=false (" + notSaved.status + ", "
                + last("SITE_SETTING") + ")", notSaved.status == 500 && !notSaved.json().optBoolean("success")
                && notSaved.json().optString("error").equals(I18n.tr("server.vhost.syncNotSaved"))
                && last("SITE_SETTING").equals("Admin|site=gone.example.com name=cloudflare_sync before=false after=true success=false|" + FakeExchange.IP)
                && !SSLWebServer.syncCloudflare("gone.example.com"));
        // gone's log rotation file, as the panel writes one for a site with its user: removed with the site (SiteLogs drawn
        // again after the deletion, by root).
        Path goneLogs = SiteLogs.siteConfs.resolve("gone.example.com.conf");
        write(goneLogs, "# gone.example.com's logs\n");
        org.daemoxcp.web.handlers.vhost.DeleteVhost delete = new org.daemoxcp.web.handlers.vhost.DeleteVhost();
        // Its files being worked on (a copy, a backup: FileJobs): its user would be taken away under them.
        java.time.Duration keepWait = FileJobs.waitFor;
        FileJobs.waitFor = java.time.Duration.ofMillis(50);
        java.util.concurrent.CountDownLatch ends = new java.util.concurrent.CountDownLatch(1);
        FileJobs.run("gone.example.com", "Admin", "backup", () -> { ends.await(); return new JSONObject().put("success", true); });
        FakeExchange working = FakeExchange.run(delete, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "gone.example.com").toString()).withCookie().withToken(csrf));
        ends.countDown();
        for (int i = 0; i < 100 && FileJobs.working("gone.example.com"); i++) Thread.sleep(20);
        FileJobs.waitFor = keepWait;
        check("a site whose files are being copied or backed up: not deleted, said (" + working.text() + ")", refused(working, 409, "server.vhost.filesBusy")
                && VirtualHost.exists("gone.example.com") && !FileJobs.working("gone.example.com"));
        FakeExchange gone = FakeExchange.run(delete, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "gone.example.com").toString()).withCookie().withToken(csrf));
        check("a site deleted: its line, who, no user to remove, no record removed, the folder kept (" + last("SITE_DELETED") + ")",
                gone.status == 200 && gone.json().getBoolean("success") && !VirtualHost.exists("gone.example.com")
                        && Files.exists(base.resolve("gone.example.com/public_html/index.html"))
                        && last("SITE_DELETED").equals("Admin|site=gone.example.com user=- records_removed=0 folder=kept success=true|" + FakeExchange.IP));
        check("  its logs no longer rotated: its file of SiteLogs removed", !Files.exists(goneLogs, LinkOption.NOFOLLOW_LINKS));
        check("  the records counted as Cloudflare removed them: the entries that say ok, none when there are none",
                VirtualHost.recordsRemoved(new org.json.JSONArray(
                        "[{\"ok\":true},{\"ok\":false},{\"ok\":true},{},\"x\"]")) == 2
                        && VirtualHost.recordsRemoved(null) == 0);
        int deleteLines = audit("SITE_DELETED").size();
        check("a name that is no site's: 404, no line", FakeExchange.run(delete, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "gone.example.com").toString()).withCookie().withToken(csrf)).status == 404
                && audit("SITE_DELETED").size() == deleteLines);

        OUT.println("\n== /api/ssl_diagnostics ==");
        org.daemoxcp.web.handlers.ssl.SslDiagnosticsApi diagnostics = new org.daemoxcp.web.handlers.ssl.SslDiagnosticsApi();
        java.lang.reflect.Field status = SslDiagnostics.class.getDeclaredField("status");
        status.setAccessible(true);
        String[] keepStatus = (String[]) status.get(null);
        // other.example.com: blog's certificate with a key of its own, so neither its name nor its key.
        Path otherSsl = Files.createDirectories(base.resolve("other.example.com/ssl"));
        VhostRoutesTest.selfSigned(otherSsl, "other.example.com");
        Files.writeString(otherSsl.resolve("other.example.com.crt"), blogCrt);
        write(VirtualHost.vhosts.resolve("other.example.com.conf"), "server {\n    server_name other.example.com;\n}\n");
        // link.example.com's key a link again (the keys' section removed it).
        Path linkKey = base.resolve("link.example.com/ssl/link.example.com.key");
        Files.deleteIfExists(linkKey);
        Files.createSymbolicLink(linkKey, base.resolve("blog.example.com/ssl/blog.example.com.key"));
        try {
            // nginx asked through a command that answers either way: its exit code decides, never its words.
            status.set(null, new String[] { "/bin/sh", "-c", "echo 'nginx is not running.'; exit 1" });
            FakeExchange stopped = call(diagnostics, "GET", "/api/ssl_diagnostics?domain=blog.example.com", null, null);
            check("nginx not running (exit 1; its words say \"running\" too): not running, ISSUES", stopped.status == 200
                    && !stopped.json().getJSONObject("system").getBoolean("nginx_running")
                    && stopped.json().getJSONObject("summary").getString("overall_status").equals("ISSUES"));
            status.set(null, new String[] { "/bin/sh", "-c", "echo 'nginx is running as pid 42.'" });
            FakeExchange running = call(diagnostics, "GET", "/api/ssl_diagnostics?domain=blog.example.com", null, null);
            JSONObject r = running.json();
            check("nginx running (exit 0): running; JSON with its charset, never kept", running.status == 200 && r.getJSONObject("system").getBoolean("nginx_running")
                    && "application/json; charset=utf-8".equals(running.responseHeaders.getFirst("Content-Type").toLowerCase(java.util.Locale.ROOT))
                    && "no-store".equals(running.responseHeaders.getFirst("Cache-Control")));
            check("  only the site asked for", r.getJSONArray("domains").length() == 1 && r.getJSONArray("domains").getJSONObject(0).getString("domain").equals("blog.example.com"));
            JSONObject blog = r.getJSONArray("domains").getJSONObject(0);
            JSONObject details = blog.getJSONObject("certificate").getJSONObject("details");
            java.security.cert.X509Certificate c = org.daemoxcp.web.security.PemTls.certificates(blogCrt).get(0);
            check("its certificate read in Java: subject, issuer, the dates in ISO 8601, the serial, the names, not expired (" + details + ")",
                    details.getString("subject").equals(c.getSubjectX500Principal().getName()) && details.getString("issuer").equals(c.getIssuerX500Principal().getName())
                            && details.getString("valid_from").equals(c.getNotBefore().toInstant().toString())
                            && details.getString("valid_until").equals(c.getNotAfter().toInstant().toString())
                            && details.getString("serial").equals(c.getSerialNumber().toString(16).toUpperCase(java.util.Locale.ROOT))
                            && details.getJSONArray("san").toList().equals(List.of("blog.example.com")) && details.getString("cn").equals("blog.example.com")
                            && !details.getBoolean("expired") && blog.getJSONObject("certificate").getJSONObject("domain_check").getBoolean("valid_for_domain"));
            check("  an EC key with its certificate: theirs (the moduli of before never matched an EC key)", blog.getBoolean("cert_key_match")
                    && !blog.getJSONArray("issues").toList().contains(I18n.tr("server.diag.mismatch")));
            JSONObject other = call(diagnostics, "GET", "/api/ssl_diagnostics?domain=other.example.com", null, null).json().getJSONArray("domains").getJSONObject(0);
            check("another key: not theirs, said; nor the name (" + other.getJSONArray("issues") + ")", !other.getBoolean("cert_key_match")
                    && other.getJSONArray("issues").toList().contains(I18n.tr("server.diag.mismatch"))
                    && !other.getJSONObject("certificate").getJSONObject("domain_check").getBoolean("valid_for_domain"));
            JSONObject link = call(diagnostics, "GET", "/api/ssl_diagnostics?domain=link.example.com", null, null).json().getJSONArray("domains").getJSONObject(0);
            check("a key that is a link: never read through it, never matched", !link.has("cert_key_match")
                    && link.getJSONArray("issues").toList().contains(I18n.tr("server.diag.keyBadPem")));
            FakeExchange every = call(diagnostics, "GET", "/api/ssl_diagnostics", null, null);
            List<String> listed = new ArrayList<>();
            for (int i = 0; i < every.json().getJSONArray("domains").length(); i++) listed.add(every.json().getJSONArray("domains").getJSONObject(i).getString("domain"));
            check("no site asked for: every site of the panel's, from the sites' folder (" + listed + ")", listed.equals(VirtualHost.inventory()));
            for (String no : new String[] { "missing.example.com", "%20blog.example.com", "BLOG.example.com", "..%2Fblog.example.com" })
                check("domain \"" + no + "\": 404, nothing read", refused(call(diagnostics, "GET", "/api/ssl_diagnostics?domain=" + no, null, null), 404,
                        "server.vhost.notFound"));
            check("domain empty: 400", refused(call(diagnostics, "GET", "/api/ssl_diagnostics?domain=", null, null), 400, "server.vhost.domainRequired"));
            // Root's operation itself (SiteOps): a name the panel does not have, or no text, is none; none asked, every site.
            String diag = "/api/ssl_diagnostics";
            check("root's operation: a name the panel does not have, in capitals, empty, a number: none, nothing read",
                    !ask(diag, false, "ssl_diagnostics", named("missing.example.com")).getBoolean("exists")
                            && !ask(diag, false, "ssl_diagnostics", named("BLOG.example.com")).getBoolean("exists")
                            && !ask(diag, false, "ssl_diagnostics", named("")).getBoolean("exists")
                            && !ask(diag, false, "ssl_diagnostics", new JSONObject().put("domain", 42)).getBoolean("exists"));
            JSONObject one = ask(diag, false, "ssl_diagnostics", named("blog.example.com")), allSites = ask(diag, false, "ssl_diagnostics", new JSONObject());
            check("  the one named: its report alone; none named: every site's", one.getBoolean("exists")
                    && one.getJSONObject("report").getJSONArray("domains").length() == 1
                    && allSites.getBoolean("exists") && allSites.getJSONObject("report").getJSONArray("domains").length() == VirtualHost.inventory().size());
            check("  only to its page", ask(CACHING, false, "ssl_diagnostics", new JSONObject()).has("refused"));
            FakeExchange diagnosticsPost = call(diagnostics, "POST", "/api/ssl_diagnostics", "{}", csrf);
            check("POST: 405 with Allow GET, said in the panel's language", refused(diagnosticsPost, 405, "server.common.methodNotAllowed")
                    && "GET".equals(diagnosticsPost.responseHeaders.getFirst("Allow")));
            check("without a session: 401", refused(FakeExchange.run(diagnostics, new FakeExchange("GET", "/api/ssl_diagnostics", null)), 401,
                    "server.common.unauthorized"));
        } finally {
            status.set(null, keepStatus);
        }

        OUT.println("\n== /mod_vhost: the aliases of the site's settings, its folder, its certificate, never its key ==");
        // Last: the page's session check reads the administrator, whom this test's database does not have, so it closes
        // the session (SessionView.local), as it does for an administrator who is gone.
        SiteConfig.Settings now = SiteConfig.settings("blog.example.com");
        SiteConfig.store.set(SiteConfig.KEY + "blog.example.com", new SiteConfig.Settings("www.blog.example.com cdn.blog.example.com",
                now.cachingDays(), now.phpErrors(), now.phpSocket(), now.headers()).json().toString());
        String keyBody = Files.readAllLines(base.resolve("blog.example.com/ssl/blog.example.com.key")).get(1);
        FakeExchange page = call(new org.daemoxcp.web.handlers.vhost.EditVhostPage(), "GET", "/mod_vhost?vhostname=blog.example.com", null, null);
        check("every alias, from the settings the site's file is drawn from, and the folder the drawing gives it (" + page.status + ")", page.status == 200
                && page.text().contains("value=\"www.blog.example.com, cdn.blog.example.com\"")
                && page.text().contains("value=\"" + org.daemoxcp.web.i18n.I18n.escapeHtml(base.resolve("blog.example.com/public_html").toString()) + "\""));
        check("  its certificate in the page, never its key", page.text().contains("BEGIN CERTIFICATE") && keyBody.length() > 20
                && !page.text().contains(keyBody));
    }

    // ===================== never an exception's own text on a page (rule r19) =====================

    // ===================== the file manager (SITES-OUT-OF-ROOT.md stage 6d) =====================

    /** The worker's operation in a command line root asked for: the word after SiteFilesWorker's class. */
    static String workerOp(List<String> argv) {
        int i = argv.indexOf(SiteFilesWorker.class.getName());
        return i < 0 || i + 1 >= argv.size() ? "" : argv.get(i + 1);
    }

    /** The worker's argument at {@code n} after its operation (1: public_html, 2: the path, 3: the name). */
    static String workerArg(List<String> argv, int n) {
        int i = argv.indexOf(SiteFilesWorker.class.getName());
        return i < 0 || i + 1 + n >= argv.size() ? "" : argv.get(i + 1 + n);
    }

    /** The options root gave the worker with an operation: its last argument. */
    static JSONObject workerOptions(List<String> argv) { return new JSONObject(workerArg(argv, 6)); }

    /** The file manager of 23/12/2026: permissions, moving, copying, archives, files in and out in pieces, versions. */
    static void filesOf23December(org.daemoxcp.web.handlers.files.FilesApi api, String uri, String blog, List<List<String>> asked, List<byte[]> given,
                                  String[] answer) throws Exception {
        OUT.println("  -- the permissions, moving, copying, archives, files in pieces, previous versions (23/12/2026) --");
        java.util.function.Supplier<List<String>> worker = () -> asked.get(asked.size() - 1);
        JSONObject on = new JSONObject().put("site", blog).put("path", "wp-content");
        answer[0] = "{\"success\":true,\"changed\":12,\"left\":0,\"octal\":\"750\"}";
        FakeExchange modes = post(api, uri, new JSONObject(on.toString()).put("action", "chmod").put("mode", "750").put("inside", true).put("files", "640").put("folders", "750").toString());
        JSONObject o = workerOptions(worker.get());
        check("the permissions of a folder and of what is in it: the worker's four values, how many said (" + modes.text() + ")", modes.json().getBoolean("success")
                && workerOp(worker.get()).equals("chmod") && o.keySet().equals(java.util.Set.of("mode", "inside", "files", "folders")) && o.getString("mode").equals("750")
                && o.getBoolean("inside") && o.getString("files").equals("640") && o.getString("folders").equals("750")
                && modes.json().getString("message").equals(I18n.trn("server.w.fm.perms", 12, java.util.Map.of())) && modes.json().getInt("changed") == 12);
        check("  root's line says which and how many (" + last("SITE_FILES") + ")", last("SITE_FILES").equals("Admin|site=" + blog
                + " action=chmod path=wp-content mode=750 inside=true files=640 folders=750 changed=12 left=0 success=true|" + FakeExchange.IP));
        answer[0] = "{\"success\":true,\"changed\":3,\"left\":2}";
        check("  some of them another user's: said, with how many", post(api, uri, new JSONObject(on.toString()).put("action", "chmod").put("mode", "750").put("inside", true)
                .put("files", "640").put("folders", "750").toString()).json().getString("message").equals(I18n.trn("server.w.fm.permsLeft", 2, java.util.Map.of())));
        answer[0] = "{\"success\":false,\"code\":\"badMode\"}";
        FakeExchange badMode = post(api, uri, new JSONObject(on.toString()).put("action", "chmod").put("mode", "777").toString());
        check("  not allowed: its sentence, its code for the page, its line with the ones asked for (" + last("SITE_FILES") + ")", !badMode.json().getBoolean("success")
                && badMode.json().getString("error").equals(I18n.tr("server.w.fm.badMode")) && badMode.json().getString("code").equals("badMode")
                && last("SITE_FILES").equals("Admin|site=" + blog + " action=chmod path=wp-content mode=777 success=false code=badMode|" + FakeExchange.IP));

        answer[0] = "{\"success\":true}";
        post(api, uri, new JSONObject(on.toString()).put("action", "move").put("to", "old site").toString());
        check("moved: where to, to the worker and in the line (" + last("SITE_FILES") + ")", workerOp(worker.get()).equals("move") && workerOptions(worker.get()).toMap().equals(java.util.Map.of("to", "old site"))
                && last("SITE_FILES").equals("Admin|site=" + blog + " action=move path=wp-content to=old?site success=true|" + FakeExchange.IP));
        answer[0] = "{\"success\":true,\"copied\":4,\"links\":1}";
        FakeExchange copied = post(api, uri, new JSONObject(on.toString()).put("action", "copy").put("to", "").put("name", "wp-copy").toString());
        check("copied: the links left out are said", workerArg(worker.get(), 3).equals("wp-copy") && copied.json().getString("message").equals(I18n.trn("server.w.fm.copiedNoLinks", 1, java.util.Map.of())));
        answer[0] = "{\"success\":true,\"files\":30,\"folders\":4}";
        FakeExchange opened = post(api, uri, new JSONObject().put("site", blog).put("path", "theme.zip").put("action", "extract").put("to", "wp-content/themes").put("name", "theme").toString());
        check("an archive opened: its files said, its line (" + last("SITE_FILES") + ")", opened.json().getString("message").equals(I18n.trn("server.w.fm.extracted", 30, java.util.Map.of()))
                && last("SITE_FILES").equals("Admin|site=" + blog + " action=extract path=theme.zip name=theme to=wp-content/themes files=30 folders=4 success=true|" + FakeExchange.IP));

        // One that takes long: a number, asked for until it ends; its line when it ends, for who asked it.
        SiteFiles.Launcher answers = SiteFiles.launcher;
        java.time.Duration keepWait = FileJobs.waitFor;
        FileJobs.waitFor = java.time.Duration.ofMillis(100);
        java.util.concurrent.CountDownLatch ends = new java.util.concurrent.CountDownLatch(1);
        int already = audit("SITE_FILES").size();
        SiteFiles.launcher = (argv, env, stdin, to, timeout) -> {
            if (workerOp(argv).equals("delete") && workerOptions(argv).optBoolean("single"))
                return new SiteFiles.Outcome(0, "{\"success\":false,\"code\":\"isDir\"}".getBytes(StandardCharsets.UTF_8), false);
            if (!workerOp(argv).equals("copy")) return answers.run(argv, env, stdin, to, timeout);
            try {
                ends.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new SiteFiles.Outcome(0, "{\"success\":true,\"copied\":7,\"links\":0}".getBytes(StandardCharsets.UTF_8), false);
        };
        FakeExchange going = post(api, uri, new JSONObject(on.toString()).put("action", "copy").put("to", "").put("name", "long").toString());
        String number = going.json().optString("running");
        check("a copy that takes long: a number to ask with, no line yet (" + going.text() + ")", going.status == 200 && going.json().getBoolean("success") && number.matches("[0-9a-f]{64}")
                && audit("SITE_FILES").size() == already);
        FakeExchange still = call(api, "GET", uri + "?site=" + blog + "&action=job&job=" + number, null, null);
        FakeExchange another = post(api, uri, new JSONObject(on.toString()).put("action", "delete").toString());
        check("  asked: still going; another long one on the site: refused, said", still.json().optString("running").equals(number)
                && !another.json().getBoolean("success") && another.json().getString("error").equals(I18n.tr("server.w.fm.busy")));
        answer[0] = "{\"success\":true,\"entries\":[]}";
        check("  its folders are read meanwhile, and say which one is going", number.equals(call(api, "GET", uri + "?site=" + blog + "&path=wp-content&action=list", null, null).json().optString("job")));
        ends.countDown();
        FakeExchange end = call(api, "GET", uri + "?site=" + blog + "&action=job&job=" + number, null, null);
        for (int i = 0; i < 20 && end.json().has("running"); i++) end = call(api, "GET", uri + "?site=" + blog + "&action=job&job=" + number, null, null);
        check("  it ends: its own sentence, its line (" + end.text() + ", " + last("SITE_FILES") + ")", end.json().getString("message").equals(I18n.tr("server.w.fm.copied"))
                && last("SITE_FILES").startsWith("Admin|site=" + blog + " action=copy path=wp-content name=long to=") && last("SITE_FILES").endsWith("success=true|" + FakeExchange.IP));
        FileJobs.waitFor = java.time.Duration.ZERO;
        String zip = FileJobs.run(blog, "Admin", FileJobs.BACKUP, () -> new JSONObject().put("success", true)).optString("running");
        FakeExchange backed = call(api, "GET", uri + "?site=" + blog + "&action=job&job=" + zip, null, null);
        check("  a backup followed from here: its own sentence, not a deletion's (" + backed.text() + ")", backed.json().getString("message").equals(I18n.tr("server.w.fm.backupMade")));
        check("  nothing going any more; a number that is nobody's: said", !call(api, "GET", uri + "?site=" + blog + "&path=wp-content&action=list", null, null).json().has("job")
                && call(api, "GET", uri + "?site=" + blog + "&action=job&job=" + "0".repeat(64), null, null).json().getString("error").equals(I18n.tr("server.w.fm.jobGone")));
        SiteFiles.launcher = answers;
        FileJobs.waitFor = keepWait;

        String id = "0123456789abcdef0123456789abcdef";
        int lines = audit("SITE_FILES").size();
        JSONObject upload = new JSONObject(on.toString()).put("action", "upload").put("name", "a.bin").put("id", id).put("offset", 0).put("total", 5).put("replace", false)
                .put("content", java.util.Base64.getEncoder().encodeToString(new byte[] { 1, 0, 2 }));
        answer[0] = "{\"success\":true,\"received\":3}";
        FakeExchange piece = post(api, uri, upload.toString());
        check("a piece of a file: its bytes on the worker's input as they are, how far it is said, no line yet", java.util.Arrays.equals(given.get(given.size() - 1), new byte[] { 1, 0, 2 })
                && workerOptions(worker.get()).toMap().equals(java.util.Map.of("id", id, "offset", 0, "total", 5, "replace", false)) && !workerArg(worker.get(), 5).isEmpty()
                && piece.json().getInt("received") == 3 && audit("SITE_FILES").size() == lines);
        answer[0] = "{\"success\":true,\"done\":true}";
        FakeExchange whole = post(api, uri, new JSONObject(upload.toString()).put("offset", 3).toString());
        check("  the last one: one line for the whole file (" + last("SITE_FILES") + ")", whole.json().getBoolean("done") && audit("SITE_FILES").size() == lines + 1
                && last("SITE_FILES").equals("Admin|site=" + blog + " action=upload path=wp-content name=a.bin bytes=5 replace=false success=true|" + FakeExchange.IP));
        int before = asked.size();
        check("  a piece larger than one may be: refused, the worker never asked", !askAction(uri, true, "site_files_change", new JSONObject(upload.toString()).put("domain", blog)
                .put("content", java.util.Base64.getEncoder().encodeToString(new byte[SiteFilesWorker.MAX_CHUNK + 1])), "upload").getJSONObject("result").getBoolean("success") && asked.size() == before);
        answer[0] = "{\"success\":true}";
        lines = audit("SITE_FILES").size();
        check("  given up: done, no line (nothing of the site changed)", post(api, uri, new JSONObject().put("site", blog).put("action", "upload_stop").put("id", id).toString()).json().getBoolean("success")
                && workerOptions(worker.get()).toMap().equals(java.util.Map.of("id", id)) && audit("SITE_FILES").size() == lines);

        answer[0] = "{\"success\":false,\"code\":\"stale\"}";
        FakeExchange stale = post(api, uri, new JSONObject(on.toString()).put("path", "index.php").put("action", "save").put("content", "x").put("seen", "13-1-a").put("charset", "iso-8859-1").toString());
        check("a file saved: as it was seen, in its own character set; changed meanwhile, the page is told which refusal it is", workerOptions(worker.get()).toMap()
                .equals(java.util.Map.of("version", "13-1-a", "charset", "iso-8859-1")) && stale.json().getString("code").equals("stale") && stale.json().getString("error").equals(I18n.tr("server.w.fm.stale")));

        // Taken away: three pieces, one answer, one line.
        List<String> pieces = List.of("ab", "cd", "e");
        SiteFiles.Launcher keep = SiteFiles.launcher;
        SiteFiles.launcher = (argv, env, stdin, to, timeout) -> {
            asked.add(List.copyOf(argv));
            given.add(stdin);
            int at = (int) (workerOptions(argv).optLong("offset", 0) / 2);
            return new SiteFiles.Outcome(0, new JSONObject().put("success", true).put("name", "caff\u00e8 \"1\".pdf").put("size", 5).put("version", "v1")
                    .put("data", java.util.Base64.getEncoder().encodeToString(pieces.get(at).getBytes())).toString().getBytes(StandardCharsets.UTF_8), false);
        };
        lines = audit("SITE_FILE_DOWNLOADED").size();
        before = asked.size();
        FakeExchange download = call(api, "GET", uri + "?site=" + blog + "&path=x.pdf&action=download", null, null);
        check("a file downloaded: whole, asked for a piece at a time, each as the first was (" + download.text() + ")", download.status == 200 && download.text().equals("abcde") && asked.size() == before + 3
                && workerOptions(asked.get(before)).getString("version").isEmpty() && workerOptions(asked.get(before + 2)).getString("version").equals("v1") && workerOptions(asked.get(before + 2)).getInt("offset") == 4);
        check("  always as a file to save, never a page of the panel's address: " + download.responseHeaders.getFirst("Content-Disposition"),
                "application/octet-stream".equals(download.responseHeaders.getFirst("Content-Type")) && "no-store".equals(download.responseHeaders.getFirst("Cache-Control"))
                        && "attachment; filename=\"caff_ _1_.pdf\"; filename*=UTF-8''caff%C3%A8%20%221%22.pdf".equals(download.responseHeaders.getFirst("Content-Disposition")));
        check("  one line, with its size (" + last("SITE_FILE_DOWNLOADED") + ")", audit("SITE_FILE_DOWNLOADED").size() == lines + 1
                && last("SITE_FILE_DOWNLOADED").equals("Admin|site=" + blog + " path=x.pdf bytes=5 success=true|" + FakeExchange.IP));
        SiteFiles.launcher = keep;
        answer[0] = "{\"success\":false,\"code\":\"link\"}";
        FakeExchange noFile = call(api, "GET", uri + "?site=" + blog + "&path=link&action=download", null, null);
        check("  refused: 404 with its sentence, a line that says so", noFile.status == 404 && noFile.json().getString("error").equals(I18n.tr("server.w.fm.link"))
                && last("SITE_FILE_DOWNLOADED").endsWith("success=false|" + FakeExchange.IP));

        answer[0] = "{\"success\":true,\"entries\":[],\"more\":false}";
        call(api, "GET", uri + "?site=" + blog + "&path=wp-content&action=find&name=style", null, null);
        check("a name looked for", workerOp(worker.get()).equals("find") && workerArg(worker.get(), 3).equals("style"));
        answer[0] = "{\"success\":true,\"content\":\"old\"}";
        before = asked.size();
        call(api, "GET", uri + "?site=" + blog + "&path=index.php&action=read_version&time=1766480000000", null, null);
        check("a previous version read: which one to the worker and in the line (" + last("SITE_FILE_READ") + ")", workerOptions(worker.get()).getLong("time") == 1766480000000L
                && last("SITE_FILE_READ").equals("Admin|site=" + blog + " path=index.php version=1766480000000 success=true|" + FakeExchange.IP));
        check("  a time that is not one: 400, nothing asked", refused(call(api, "GET", uri + "?site=" + blog + "&path=index.php&action=read_version&time=../x", null, null), 400, "server.common.badRequest")
                && asked.size() == before + 1);
    }

    static void files(Path base) throws Exception {
        OUT.println("\n== /files_api: a site's files, the page in the work part, root runs the site's worker and writes the lines (stage 6d) ==");
        org.daemoxcp.web.handlers.files.FilesApi api = new org.daemoxcp.web.handlers.files.FilesApi();
        String uri = "/files_api", blog = "blog.example.com";
        check("the page runs in the work part", WorkPart.ROUTES.contains(uri));
        // The page's script: each change it posts carries the session's token in the X-CSRF-Token header, the only place
        // the page reads it; a token in the body would be refused (403), so the file manager could change nothing.
        // Since 23/12/2026 it posts only through the panel's own function (panel.js), as its uploads do.
        String script = Files.readString(Path.of("src/main/resources/assets/pages/files.js")) + Files.readString(Path.of("src/main/resources/assets/file-upload.js"));
        String shared = Files.readString(Path.of("src/main/resources/assets/panel.js"));
        int posted = script.split("panelPost\\('/files_api'", -1).length - 1;
        check("  its script posts with the token in the X-CSRF-Token header, never in the body (" + posted + " places, all through panelPost)",
                posted >= 2 && !script.matches("(?s).*fetch\\([^;]*method\\s*:.*") && !script.contains("csrf_token")
                        && shared.contains("headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': panelToken() }"));
        // The worker replaced (SiteFiles.launcher): what root asks it, what it reads on its input, and its answer.
        SiteFiles.Launcher keepLauncher = SiteFiles.launcher;
        List<List<String>> asked = new ArrayList<>();
        List<byte[]> given = new ArrayList<>();
        String[] answer = {"{\"success\":true,\"items\":[]}"};
        SiteFiles.launcher = (argv, env, stdin, to, timeout) -> {
            asked.add(List.copyOf(argv));
            given.add(stdin);
            return new SiteFiles.Outcome(answer[0].startsWith("{") ? 0 : 1, answer[0].getBytes(StandardCharsets.UTF_8), false);
        };
        try {
            int reads = audit("SITE_FILE_READ").size(), changes = audit("SITE_FILES").size();
            FakeExchange list = call(api, "GET", uri + "?site=" + blog + "&path=wp-content&action=list", null, null);
            check("a folder listed: root asked the worker for it, the answer as it gave it, no line (" + list.text() + ")", list.status == 200
                    && list.json().getBoolean("success") && list.json().has("items") && asked.size() == 1 && workerOp(asked.get(0)).equals("list")
                    && workerArg(asked.get(0), 2).equals("wp-content") && audit("SITE_FILE_READ").size() == reads
                    && "application/json; charset=utf-8".equals(list.responseHeaders.getFirst("Content-Type"))
                    && "no-store".equals(list.responseHeaders.getFirst("Cache-Control")));
            answer[0] = "{\"success\":true,\"content\":\"<?php echo 1;\",\"size\":13}";
            FakeExchange read = call(api, "GET", uri + "?site=" + blog + "&path=index.php&action=read", null, null);
            check("a file read: its content, root's line with the request's administrator and address (" + last("SITE_FILE_READ") + ")",
                    read.status == 200 && read.json().getString("content").equals("<?php echo 1;") && workerOp(asked.get(1)).equals("read")
                            && audit("SITE_FILE_READ").size() == reads + 1
                            && last("SITE_FILE_READ").equals("Admin|site=" + blog + " path=index.php success=true|" + FakeExchange.IP));
            call(api, "GET", uri + "?site=" + blog + "&path=a%2541&action=list", null, null);
            check("  the query decoded once: \"a%2541\" is the path \"a%41\" (it was decoded twice, \"aA\")", workerArg(asked.get(2), 2).equals("a%41"));
            answer[0] = "{\"success\":false,\"code\":\"site\"}";
            FakeExchange noSiteRead = call(api, "GET", uri + "?site=" + blog + "&path=x&action=list", null, null);
            check("  the worker's refusal of the site: the reading's own sentence (" + noSiteRead.text() + ")",
                    !noSiteRead.json().getBoolean("success") && noSiteRead.json().getString("error").equals(I18n.tr("server.w.Files_API.1")));
            answer[0] = "{\"success\":false,\"code\":\"notFile\"}";
            call(api, "GET", uri + "?site=" + blog + "&path=gone.php&action=read", null, null);
            check("  a reading the worker refuses: its line says so, success=false (" + last("SITE_FILE_READ") + ")",
                    last("SITE_FILE_READ").equals("Admin|site=" + blog + " path=gone.php success=false|" + FakeExchange.IP));
            answer[0] = "{\"success\":true,\"items\":[]}";
            // A Host that is not the panel's: 421 (HostCheck), the worker never asked.
            FakeExchange otherHost = new FakeExchange("GET", uri + "?site=" + blog + "&action=list", null).withCookie();
            otherHost.requestHeaders.set("Host", "attacker.example.net");
            int beforeHost = asked.size();
            FakeExchange.run(api, otherHost);
            check("  another Host: 421, nothing asked", otherHost.misdirected()
                    && asked.size() == beforeHost);
            int n = asked.size();
            check("  another action: 400, nothing asked", refused(call(api, "GET", uri + "?site=" + blog + "&action=delete&path=x", null, null), 400,
                    "server.common.badRequest") && asked.size() == n);
            check("  a site the panel does not have: 404; none: 400; nothing asked",
                    refused(call(api, "GET", uri + "?site=missing.example.com&action=list", null, null), 404, "server.vhost.notFound")
                            && refused(call(api, "GET", uri + "?action=list", null, null), 400, "server.vhost.domainRequired")
                            && refused(call(api, "GET", uri + "?site=%20" + blog + "&action=list", null, null), 404, "server.vhost.notFound")
                            && asked.size() == n);
            FakeExchange put = call(api, "PUT", uri, "{}", csrf);
            check("PUT: 405 with Allow GET, POST, in the panel's language (it was an English text without Allow)",
                    refused(put, 405, "server.common.methodNotAllowed") && "GET, POST".equals(put.responseHeaders.getFirst("Allow")));

            JSONObject save = new JSONObject().put("action", "save").put("site", blog).put("path", "index.php").put("content", "h\u00e9llo");
            check("a change without the X-CSRF-Token header, or with the token in the body (as before): 403, nothing asked, no line",
                    refused(call(api, "POST", uri, save.toString(), null), 403, "server.common.invalidToken")
                            && refused(call(api, "POST", uri, new JSONObject(save.toString()).put("csrf_token", csrf).toString(), null), 403,
                            "server.common.invalidToken") && asked.size() == n && audit("SITE_FILES").size() == changes);
            check("  another action, none, a body that is not JSON: 400, nothing asked (an unknown action was 200 with the Cloudflare page's words)",
                    refused(post(api, uri, new JSONObject(save.toString()).put("action", "chown").toString()), 400, "server.common.badRequest")
                            && refused(post(api, uri, new JSONObject(save.toString()).put("action", "list").toString()), 400, "server.common.badRequest")
                            && refused(post(api, uri, new JSONObject().put("site", blog).put("path", "x").toString()), 400, "server.common.badRequest")
                            && refused(post(api, uri, "action=save"), 400, "server.common.badRequest") && asked.size() == n);
            check("  a body over 8 MiB: 413, said as too large, never read whole, nothing asked",
                    refused(post(api, uri, new JSONObject(save.toString()).put("content", "a".repeat(8 * 1024 * 1024)).toString()), 413,
                            "server.common.tooLarge") && asked.size() == n);
            check("  a site the panel does not have: 404; none: 400, said as such; nothing asked, no line",
                    refused(post(api, uri, new JSONObject(save.toString()).put("site", "missing.example.com").toString()), 404, "server.vhost.notFound")
                            && refused(post(api, uri, new JSONObject(save.toString()).put("site", "").toString()), 400, "server.vhost.domainRequired")
                            && refused(post(api, uri, new JSONObject(save.toString()).toString().replace("\"site\"", "\"x\"")), 400, "server.vhost.domainRequired")
                            && asked.size() == n && audit("SITE_FILES").size() == changes);
            answer[0] = "{\"success\":true,\"copy\":\"filemanager_backups/index.php.1\"}";
            FakeExchange saved = post(api, uri, save.toString());
            check("a file saved: the worker saves it, its content on its input as the page sent it, the copy said (" + saved.text() + ")",
                    saved.status == 200 && saved.json().getBoolean("success") && workerOp(asked.get(n)).equals("save")
                            && workerArg(asked.get(n), 2).equals("index.php") && new String(given.get(n), StandardCharsets.UTF_8).equals("h\u00e9llo")
                            && saved.json().getString("message").equals(I18n.tr("server.w.fm.savedWithBackup", java.util.Map.of("path", "filemanager_backups/index.php.1"))));
            check("  root's line: the action, the path, the bytes, never the content (" + last("SITE_FILES") + ")",
                    last("SITE_FILES").equals("Admin|site=" + blog + " action=save path=index.php bytes=6 success=true|" + FakeExchange.IP)
                            && !String.join("\n", audit("SITE_FILES")).contains("llo"));
            answer[0] = "{\"success\":true}";
            FakeExchange renamed = post(api, uri, new JSONObject().put("action", "rename").put("site", blog).put("path", "old name.php")
                    .put("newName", "new.php").toString());
            check("a rename: the new name to the worker, its line with the path and the name (spaces written as ?) (" + last("SITE_FILES") + ")",
                    renamed.status == 200 && renamed.json().getString("message").equals(I18n.tr("server.w.fm.renamed"))
                            && workerOp(asked.get(n + 1)).equals("rename") && workerArg(asked.get(n + 1), 3).equals("new.php")
                            && last("SITE_FILES").equals("Admin|site=" + blog + " action=rename path=old?name.php name=new.php success=true|" + FakeExchange.IP));
            FakeExchange spaced = post(api, uri, new JSONObject(save.toString()).put("path", " index.php ").toString());
            check("  a path with spaces at its edges: handed on as it came, never trimmed (the worker decides; rule r4)",
                    spaced.status == 200 && workerArg(asked.get(n + 2), 2).equals(" index.php "));
            answer[0] = "{\"success\":false,\"code\":\"outside\"}";
            FakeExchange outside = post(api, uri, new JSONObject().put("action", "delete").put("site", blog).put("path", "../x").toString());
            check("a refusal of the worker: its sentence, its line with success=false and the code (" + last("SITE_FILES") + ")",
                    outside.status == 200 && !outside.json().getBoolean("success") && outside.json().getString("error").equals(I18n.tr("server.w.Files_API.2"))
                            && last("SITE_FILES").equals("Admin|site=" + blog + " action=delete path=../x success=false code=outside|" + FakeExchange.IP));
            answer[0] = "{\"success\":false,\"code\":\"site\"}";
            FakeExchange noSiteChange = post(api, uri, new JSONObject().put("action", "delete").put("site", blog).put("path", "x").toString());
            check("  the worker's refusal of the site: the change's own sentence (" + noSiteChange.text() + ")",
                    !noSiteChange.json().getBoolean("success") && noSiteChange.json().getString("error").equals(I18n.tr("server.w.Files_API.8")));
            answer[0] = "{\"success\":false,\"code\":\"io\",\"message\":\"/home/panel/blog.example.com/public_html/x: java.nio.file.AccessDeniedException\"}";
            FakeExchange odd = post(api, uri, new JSONObject().put("action", "mkdir").put("site", blog).put("path", "").put("name", "x").toString());
            check("  a refusal the page has no sentence for: a sentence of its own, never the worker's words (a path, an exception) (" + odd.text() + ")",
                    !odd.json().getBoolean("success") && odd.json().getString("error").equals(I18n.tr("server.w.fm.failed"))
                            && !odd.text().contains("/home/panel") && !odd.text().contains("Exception"));
            answer[0] = "not JSON";
            FakeExchange broken = post(api, uri, new JSONObject().put("action", "newfile").put("site", blog).put("path", "").put("name", "y").toString());
            check("  a worker with no answer: the same sentence, the line with code=failed (" + last("SITE_FILES") + ")",
                    broken.json().getString("error").equals(I18n.tr("server.w.fm.failed"))
                            && last("SITE_FILES").equals("Admin|site=" + blog + " action=newfile path=- name=y success=false code=failed|" + FakeExchange.IP));

            filesOf23December(api, uri, blog, asked, given, answer);

            OUT.println("  -- root's operations --");
            answer[0] = "{\"success\":true}";
            n = asked.size();
            int lines = audit("SITE_FILES").size();
            JSONObject args = new JSONObject().put("domain", blog).put("path", "a").put("name", "b").put("op", "delete");
            check("a change by a request that may only read, of no action, of an action that is not a change, of another page: refused, nothing asked",
                    askAction(uri, false, "site_files_change", args, "mkdir").has("refused")
                            && askAction(uri, true, "site_files_change", args, null).has("refused")
                            && askAction(uri, true, "site_files_change", args, "list").has("refused")
                            && askAction(USERS_ROUTE, true, "site_files_change", args, "mkdir").has("refused")
                            && asked.size() == n && audit("SITE_FILES").size() == lines);
            JSONObject made = askAction(uri, true, "site_files_change", args, "mkdir");
            check("  for its own: the request's action, never one the arguments name (\"op\": delete), its line with the request's administrator",
                    made.getBoolean("exists") && asked.size() == n + 1 && workerOp(asked.get(n)).equals("mkdir")
                            && last("SITE_FILES").equals(OPERATOR + "|site=" + blog + " action=mkdir path=a name=b success=true|" + OPERATOR_IP));
            check("  a site that is not there: exists false, nothing asked",
                    !askAction(uri, true, "site_files_change", new JSONObject(args.toString()).put("domain", "missing.example.com"), "mkdir").getBoolean("exists")
                            && asked.size() == n + 1);
            JSONObject notBase64 = askAction(uri, true, "site_files_change", new JSONObject(args.toString()).put("content", "%%%"), "save");
            check("  a content that is not base64: refused, nothing asked, its line with code=failed",
                    !notBase64.getJSONObject("result").getBoolean("success") && asked.size() == n + 1
                            && last("SITE_FILES").equals(OPERATOR + "|site=" + blog + " action=save path=a name=b success=false code=failed|" + OPERATOR_IP));
            JSONObject huge = askAction(uri, true, "site_files_change", new JSONObject(args.toString())
                    .put("content", java.util.Base64.getEncoder().encodeToString(new byte[SiteFilesWorker.MAX_WRITE + 1])), "save");
            check("  a content over the worker's limit: tooLarge, nothing asked",
                    huge.getJSONObject("result").optString("code").equals("tooLarge") && asked.size() == n + 1);
            check("a folder listed or a file read: for any request of the page, never another page's",
                    ask(uri, false, "site_files_read", new JSONObject().put("domain", blog).put("op", "list")).getBoolean("exists")
                            && ask(USERS_ROUTE, false, "site_files_read", new JSONObject().put("domain", blog).put("op", "list")).has("refused"));
            int beforeRead = asked.size();
            check("  a reading that names another operation (\"delete\", \"chmod\", \"upload\", none): refused, nothing asked",
                    ask(uri, false, "site_files_read", new JSONObject().put("domain", blog).put("op", "delete").put("path", "x")).has("refused")
                            && ask(uri, false, "site_files_read", new JSONObject().put("domain", blog).put("op", "chmod").put("path", "x")).has("refused")
                            && ask(uri, false, "site_files_read", new JSONObject().put("domain", blog).put("op", "upload").put("path", "x")).has("refused")
                            && ask(uri, false, "site_files_read", new JSONObject().put("domain", blog).put("path", "x")).has("refused") && asked.size() == beforeRead);
        } finally {
            SiteFiles.launcher = keepLauncher;
        }
    }

    // ===================== rules read in the code =====================

    static void sourceRules() throws Exception {
        OUT.println("\n== rules read in the code: the CSRF token compared in constant time, a forwarded request's token made in one place ==");
        // Rule r14: a CSRF token is compared in constant time (SecurityUtils.validateCsrfToken, WebSessions.validateCsrfToken,
        // MessageDigest.isEqual), never as text. The names that hold a token in a file (from getCsrfToken, the X-CSRF-Token
        // header, the body's csrf_token) never meet String.equals, equalsIgnoreCase, Objects.equals or compareTo.
        java.util.regex.Pattern holder = java.util.regex.Pattern.compile(
                "\\b([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*[^;=]*(?:getCsrfToken\\(|\"X-CSRF-Token\"|\"csrf_token\")[^;]*;");
        List<String> asText = new ArrayList<>();
        int holders = 0, files = 0;
        try (var walk = Files.walk(Path.of("src/main/java"))) {
            for (Path f : walk.filter(x -> x.toString().endsWith(".java")).toList()) {
                String src = Files.readString(f);
                java.util.Set<String> names = new java.util.TreeSet<>();
                java.util.regex.Matcher m = holder.matcher(src);
                while (m.find()) names.add(m.group(1));
                if (names.isEmpty()) continue;
                files++;
                holders += names.size();
                for (String n : names) {
                    String q = java.util.regex.Pattern.quote(n);
                    if (java.util.regex.Pattern.compile("\\b" + q + "\\s*\\.\\s*(?:equals|equalsIgnoreCase|contentEquals|compareTo)\\s*\\(|"
                            + "\\.(?:equals|equalsIgnoreCase|contentEquals|compareTo)\\s*\\(\\s*" + q + "\\s*\\)|Objects\\.equals\\([^;]*\\b" + q + "\\b")
                            .matcher(src).find()) asText.add(f.getFileName() + ":" + n);
                }
            }
        }
        // A token read and handed on at once (ExchangeHelpers.csrf, the sign-in's, a session's view): never compared as text
        // on its own line either. Since the pages' shape the header is read in two places only, so the names that hold a
        // token are fewer (4 files on 06/12/2026, 5 before): every reading counted, not the files.
        java.util.regex.Pattern read = java.util.regex.Pattern.compile("getFirst\\(\"X-CSRF-Token\"\\)|(?<!String )\\bgetCsrfToken\\(");
        java.util.regex.Pattern compared = java.util.regex.Pattern.compile("\\.(?:equals|equalsIgnoreCase|contentEquals|compareTo)\\s*\\(|Objects\\.equals\\(");
        int reads = 0;
        try (var walk = Files.walk(Path.of("src/main/java"))) {
            for (Path f : walk.filter(x -> x.toString().endsWith(".java")).toList())
                for (String line : Files.readAllLines(f))
                    if (read.matcher(line).find()) {
                        reads++;
                        if (compared.matcher(line).find()) asText.add(f.getFileName() + ": " + line.strip());
                    }
        }
        check("every CSRF token compared in constant time, never as text (" + files + " files, " + holders + " names, " + reads
                + " readings; as text: " + asText + ")", asText.isEmpty() && files >= 4 && reads >= 7);
        // The token root opens for a request it forwards to the work part: made in one place (SSLWebServer.workToken: the
        // action root read, changing by the route's rule, the administrator, the client's address); the streams' own
        // (streamToWorkPart) the other. Never one made elsewhere with a fixed "changing" or another address.
        String server = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/SSLWebServer.java"));
        int opened = server.split("WorkOps\\.open\\(", -1).length - 1;
        List<String> elsewhere = new ArrayList<>();
        try (var walk = Files.walk(Path.of("src/main/java"))) {
            for (Path f : walk.filter(x -> x.toString().endsWith(".java")).toList()) {
                if (f.endsWith("SSLWebServer.java") || f.endsWith("WorkOps.java")) continue;
                if (java.util.regex.Pattern.compile("WorkOps\\.open\\(\\s*[^)\\s]").matcher(Files.readString(f)).find()) elsewhere.add(f.getFileName().toString());
            }
        }
        check("a forwarded request's token: made by workToken alone, two places open one in the root part (" + opened + ", elsewhere " + elsewhere + ")",
                server.contains("String token = workToken(route, access, exchange, r, who);") && opened == 2 && elsewhere.isEmpty());
        // The sites' APIs in the pages' shape (PAGES-SHAPE.md section 17): every one of handlers/vhost and handlers/ssl framed
        // by ExchangeHelpers.serve (the headers, the Host, the session, 405 with Allow, an exception a 500 without its text),
        // none with a frame, a method check, a body reader or a token of its own, none taking a name that is not a text.
        // The site's edit page is a page, with its redirect to the sign-in.
        List<String> unframed = new ArrayList<>();
        int apis = 0;
        for (String folder : List.of("src/main/java/org/daemoxcp/web/handlers/vhost", "src/main/java/org/daemoxcp/web/handlers/ssl"))
            try (var all = Files.list(Path.of(folder))) {
                for (Path f : all.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                    String src = Files.readString(f);
                    if (!src.contains("implements HttpHandler") || f.endsWith("EditVhostPage.java")) continue;
                    apis++;
                    if (!src.contains("ExchangeHelpers.serve(exchange, LOGGER, sessionId ->") || src.contains("SiteApi.only(")
                            || src.contains("SiteApi.session(") || src.contains("HostCheck.") || src.contains("addSecurityHeaders")
                            || src.contains("\"csrf_token\"") || src.contains("SiteApi.body(") || src.contains("optString(\"domain\""))
                        unframed.add(f.getFileName().toString());
                }
            }
        check("every site API framed by ExchangeHelpers.serve, none with a frame, a method check, a body or a token of its own ("
                + apis + " APIs; not: " + unframed + ")", unframed.isEmpty() && apis == 19);
    }

    static void exceptionTexts() throws Exception {
        OUT.println("\n== an exception's own text only in the log (rule r19) ==");
        List<Path> files = new ArrayList<>();
        for (String folder : List.of("src/main/java/org/daemoxcp/web/handlers/vhost", "src/main/java/org/daemoxcp/web/handlers/ssl"))
            try (var all = Files.list(Path.of(folder))) { all.filter(f -> f.toString().endsWith(".java")).forEach(files::add); }
        files.add(Path.of("src/main/java/org/daemoxcp/web/handlers/files/WebsiteBackupsApi.java"));
        files.add(Path.of("src/main/java/org/daemoxcp/web/handlers/files/FilesApi.java"));
        files.add(Path.of("src/main/java/org/daemoxcp/web/handlers/system/Stats.java"));
        // And what root does for the pages that run in the work part (SITES-OUT-OF-ROOT.md stage 6c), whose answers they show.
        for (String c : List.of("SiteOps", "SiteChecker", "SslDiagnostics", "NginxHealth", "SiteFiles"))
            files.add(Path.of("src/main/java/org/daemoxcp/web/system/" + c + ".java"));
        List<String> shown = new ArrayList<>();
        for (Path f : files) {
            List<String> lines = Files.readAllLines(f);
            for (int i = 0; i < lines.size(); i++) {
                String l = lines.get(i);
                // A line with an exception's text: a log line, or the undoing of a creation, whose words go only to the log.
                if (l.contains("getMessage()") && !l.contains("LOGGER") && !l.contains("append(\"its folder NOT removed: \").append(e.getMessage())"))
                    shown.add(f.getFileName() + ":" + (i + 1));
                String code = l.trim();
                boolean comment = code.startsWith("//") || code.startsWith("*") || code.startsWith("/*");
                if (!comment && java.util.regex.Pattern.compile("\\bundone\\b").matcher(l).find() && !l.contains("String undone = undoCreation(")
                        && !l.contains("LOGGER"))
                    shown.add(f.getFileName() + ":" + (i + 1) + " (undone)");
            }
        }
        check("in the sites' handlers, the backups and the stats (" + files.size() + " files): none on a page " + shown, shown.isEmpty() && files.size() > 20);
        // Every command by its full path, never found through PATH (a command named alone: "pgrep" until 05/12/2026).
        List<String> bare = new ArrayList<>();
        // Shell.run and Shell.runWithInput with a time bound, and the diagnostics' own run(seconds, ...): the command's first word.
        java.util.regex.Pattern command = java.util.regex.Pattern.compile(
                "(?:Shell\\.(?:run|runWithInput)\\(java\\.time\\.Duration\\.of\\w+\\([^)]*\\),|[^.\\w]run\\([0-9]+,)\\s*(?:\"\",\\s*)?\"([^\"]*)\"");
        int commands = 0;
        for (Path f : files) {
            java.util.regex.Matcher m = command.matcher(Files.readString(f));
            while (m.find()) {
                commands++;
                if (!m.group(1).startsWith("/")) bare.add(f.getFileName() + ": " + m.group(1));
            }
        }
        check("  and every command they run named by its full path (" + commands + " commands) " + bare, bare.isEmpty() && commands >= 5);
    }

    // ===================== the sites' users and PHP =====================

    static void certificates(Path base) throws Exception {
        OUT.println("\n== /api/vhost_certificate: a site's certificate read, ordered, stopped by root with its lines ==");
        String blog = "blog.example.com", missing = "missing.example.com";
        Path keepProgram = AcmeSh.program, keepHome = AcmeSh.home;
        // acme.sh not there: never an order to Let's Encrypt from this test.
        AcmeSh.program = base.resolve("no-acme.sh");
        try {
            JSONObject st = ask(CERT, false, "site_cert_state", named(blog));
            check("root's card: read for any request of the page (" + st + ")", st.getBoolean("exists")
                    && st.getJSONObject("state").getString("domain").equals(blog) && st.getJSONObject("state").getBoolean("success")
                    && !st.getJSONObject("state").getBoolean("acmeInstalled"));
            check("  a name that is no site's: exists false", !ask(CERT, false, "site_cert_state", named(missing)).getBoolean("exists"));
            JSONObject all = ask(CERT, false, "sites_certs", new JSONObject()).getJSONObject("sites");
            check("  every site's: the sites the panel has (" + all.keySet() + ")",
                    new java.util.TreeSet<>(all.keySet()).equals(new java.util.TreeSet<>(VirtualHost.inventory())));
            check("  a job root does not have: none", ask(CERT, false, "site_cert_job", new JSONObject().put("job", "acme-1")).length() == 0);
            check("  by another page: refused", ask(USERS_ROUTE, false, "site_cert_state", named(blog)).has("refused"));
            int issued = audit("ACME_ISSUED").size(), stopped = audit("ACME_STOPPED").size(), installed = audit("ACME_INSTALLED").size();
            check("an order by a request that may only read, of no action, of another action, of another page: refused, nothing done",
                    askAction(CERT, false, "site_cert_issue", named(blog), "issue").has("refused")
                            && askAction(CERT, true, "site_cert_issue", named(blog), null).has("refused")
                            && askAction(CERT, true, "site_cert_issue", named(blog), "stop").has("refused")
                            && askAction(CERT, true, "site_cert_issue", named(blog), "install_acme").has("refused")
                            && askAction(USERS_ROUTE, true, "site_cert_issue", named(blog), "issue").has("refused")
                            && audit("ACME_ISSUED").size() == issued);
            JSONObject order = askAction(CERT, true, "site_cert_issue", named(blog), "issue");
            check("  for its own action, acme.sh not there: said, no job, no line (" + order + ")", order.getBoolean("exists")
                    && !order.getJSONObject("result").getBoolean("success")
                    && order.getJSONObject("result").optString("error").equals(I18n.tr("server.acme.notInstalled"))
                    && !order.getJSONObject("result").has("jobId") && audit("ACME_ISSUED").size() == issued);
            check("  a name that is no site's: exists false", !askAction(CERT, true, "site_cert_issue", named(missing), "issue").getBoolean("exists"));
            check("a stop by another action's request, or by one that may only read: refused, no line",
                    askAction(CERT, true, "site_cert_stop", named(blog), "issue").has("refused")
                            && askAction(CERT, false, "site_cert_stop", named(blog), "stop").has("refused") && audit("ACME_STOPPED").size() == stopped);
            JSONObject stop = askAction(CERT, true, "site_cert_stop", named(blog), "stop");
            check("  for its own: stopped, the card, root's line with the request's administrator and address (" + last("ACME_STOPPED") + ")",
                    stop.getBoolean("exists") && stop.getJSONObject("result").getString("message").equals(I18n.tr("server.acme.stopped"))
                            && !stop.getJSONObject("result").getBoolean("letsEncrypt") && audit("ACME_STOPPED").size() == stopped + 1
                            && last("ACME_STOPPED").equals(OPERATOR + "|site=" + blog + " success=true|" + OPERATOR_IP));
            check("  a name that is no site's: exists false, no line", !askAction(CERT, true, "site_cert_stop", named(missing), "stop").getBoolean("exists")
                    && audit("ACME_STOPPED").size() == stopped + 1);
            check("acme.sh's package by the request of an order, of a stop, of none, or by one that may only read: refused, nothing installed",
                    askAction(CERT, true, "acme_install", new JSONObject(), "issue").has("refused")
                            && askAction(CERT, true, "acme_install", new JSONObject(), "stop").has("refused")
                            && askAction(CERT, true, "acme_install", new JSONObject(), null).has("refused")
                            && askAction(CERT, false, "acme_install", new JSONObject(), "install_acme").has("refused")
                            && audit("ACME_INSTALLED").size() == installed);
            // acme.sh there (its program, acme's home acme's): the package's own request is told so, nothing run.
            Path home = Files.createDirectories(base.resolve("acme-home"));
            Files.setOwner(home, acmeUser(home));
            Path program = Files.writeString(base.resolve("acme.sh"), "#!/bin/sh\nexit 1\n");
            AcmeSh.home = home;
            AcmeSh.program = program;
            JSONObject there;
            try {
                there = askAction(CERT, true, "acme_install", new JSONObject(), "install_acme");
            } finally {
                AcmeSh.program = base.resolve("no-acme.sh");
                AcmeSh.home = keepHome;
            }
            check("  for its own, the package there: said installed, no job, no line (" + there + ")", there.getJSONObject("result").getBoolean("success")
                    && there.getJSONObject("result").getString("message").equals(I18n.tr("server.acme.installed"))
                    && !there.getJSONObject("result").has("jobId") && audit("ACME_INSTALLED").size() == installed);
            // acme.sh not there and pkg refusing it (pkg replaced: this test never installs a package): a job ending in an
            // error, root's line with the request's administrator and address.
            java.util.function.Supplier<org.daemoxcp.web.util.Shell.Result> keepPkg = SiteCertificate.pkgInstall;
            Path keepLogs = SiteAcme.logs, keepList = PackageQueue.list;
            SiteCertificate.pkgInstall = () -> new org.daemoxcp.web.util.Shell.Result(1, "pkg: refused by the test", false, List.of("/usr/sbin/pkg"));
            SiteAcme.logs = base.resolve("acme-logs");
            PackageQueue.list = base.resolve("no-package-list");
            PackageQueue.turnLock = base.resolve("package-turn.lock");
            PackageQueue.snapshot = () -> new org.json.JSONObject();
            org.daemoxcp.web.handlers.kafka.KafkaJob installJob = null;
            try {
                JSONObject inst = askAction(CERT, true, "acme_install", new JSONObject(), "install_acme");
                installJob = SiteCertificate.jobs.get(inst.getJSONObject("result").optString("jobId", ""));
                for (int i = 0; i < 100 && installJob != null && installJob.endTime == 0; i++) Thread.sleep(100);
            } finally {
                SiteCertificate.pkgInstall = keepPkg;
                SiteAcme.logs = keepLogs;
                PackageQueue.list = keepList;
            }
            check("  for its own, the package not there and pkg refusing it: a job ending in an error, root's line with the request's administrator and"
                    + " address (" + last("ACME_INSTALLED") + ")", installJob != null && "error".equals(installJob.status)
                    && audit("ACME_INSTALLED").size() == installed + 1
                    && last("ACME_INSTALLED").startsWith(OPERATOR + "|package=" + AcmeSh.PACKAGE + " success=false why=")
                    && last("ACME_INSTALLED").endsWith("|" + OPERATOR_IP));
            // An order for its own action with acme.sh there, the order itself refused (replaced: this test never asks Let's
            // Encrypt): a job ending in an error, root's line with the request's administrator and address.
            SiteCertificate.Order keepOrder = SiteCertificate.order;
            SiteCertificate.order = (d, names, log) -> org.daemoxcp.web.i18n.Translated.of("server.acme.why.error", java.util.Map.of("why", "TestRefusal"));
            AcmeSh.home = home;
            AcmeSh.program = program;
            SiteAcme.logs = base.resolve("acme-logs");
            org.daemoxcp.web.handlers.kafka.KafkaJob orderJob = null;
            try {
                JSONObject ordered = askAction(CERT, true, "site_cert_issue", named(blog), "issue");
                orderJob = SiteCertificate.jobs.get(ordered.getJSONObject("result").optString("jobId", ""));
                for (int i = 0; i < 100 && orderJob != null && orderJob.endTime == 0; i++) Thread.sleep(100);
            } finally {
                SiteCertificate.order = keepOrder;
                AcmeSh.program = base.resolve("no-acme.sh");
                AcmeSh.home = keepHome;
                SiteAcme.logs = keepLogs;
            }
            check("  an order with acme.sh there, refused: a job ending in an error, root's line with the request's administrator and address ("
                    + last("ACME_ISSUED") + ")", orderJob != null && "error".equals(orderJob.status) && audit("ACME_ISSUED").size() == issued + 1
                    && last("ACME_ISSUED").startsWith(OPERATOR + "|site=" + blog + " success=false why=") && last("ACME_ISSUED").endsWith("|" + OPERATOR_IP));

            OUT.println("  -- the page, in the work part --");
            org.daemoxcp.web.handlers.vhost.VhostCertificateApi api = new org.daemoxcp.web.handlers.vhost.VhostCertificateApi();
            FakeExchange card = call(api, "GET", CERT + "?domain=" + blog, null, null);
            check("the card root read (" + card.status + ")", card.status == 200 && card.json().getString("domain").equals(blog)
                    && card.json().has("letsEncrypt") && "no-store".equals(card.responseHeaders.getFirst("Cache-Control")));
            check("  a name that is no site's: 404; none: 400 (until 06/12/2026 a 404 too)", refused(call(api, "GET", CERT + "?domain=" + missing, null, null), 404, "server.vhost.notFound")
                    && refused(call(api, "GET", CERT, null, null), 400, "server.vhost.domainRequired")
                    && refused(call(api, "GET", CERT + "?domain=", null, null), 400, "server.vhost.domainRequired"));
            FakeExchange list = call(api, "GET", CERT + "?all=1", null, null);
            check("  every site's", list.status == 200 && list.json().getJSONObject("sites").has(blog));
            check("  a job root does not have: 404, said", refused(call(api, "GET", CERT + "?jobId=acme-1", null, null), 404, "server.acme.noJob"));
            org.daemoxcp.web.handlers.kafka.KafkaJob job = new org.daemoxcp.web.handlers.kafka.KafkaJob("acme-42", "acme_issue", "test");
            job.status = "completed";
            SiteCertificate.jobs.put("acme-42", job);
            try {
                FakeExchange followed = call(api, "GET", CERT + "?jobId=acme-42", null, null);
                check("  a job of root's: followed (" + followed.status + ")", followed.status == 200 && followed.json().getBoolean("success")
                        && followed.json().getJSONObject("job").getString("status").equals("completed"));
            } finally {
                SiteCertificate.jobs.remove("acme-42");
            }
            // acme.sh's install while the packages' turn is another's: root refuses it in its result (no status of its own),
            // the page says it as a 409 with who holds the turn, and no job starts.
            Path keepTurnList = PackageQueue.list;
            PackageQueue.list = base.resolve("no-package-list");
            PackageQueue.turnLock = base.resolve("package-turn.lock");
            PackageQueue.snapshot = () -> new org.json.JSONObject();
            String holding = "test-turn-" + System.nanoTime();
            boolean taken = PackageQueue.take(holding, "a test's turn") == null;
            try {
                FakeExchange busyInstall = post(api, CERT, new JSONObject().put("action", "install_acme").toString());
                check("  acme.sh's install while the packages' turn is another's: 409, said with who holds it, no job (" + busyInstall.status + ")",
                        taken && busyInstall.status == 409 && !busyInstall.json().optBoolean("success", true)
                                && busyInstall.json().optString("error").contains("a test's turn") && !busyInstall.json().has("jobId"));
            } finally {
                if (taken) PackageQueue.release(holding);
                PackageQueue.list = keepTurnList;
            }
            int stopLines = audit("ACME_STOPPED").size();
            FakeExchange stopped2 = post(api, CERT, new JSONObject().put("action", "stop").put("domain", blog).toString());
            check("  stop: root's answer, root's line with the session's administrator (" + last("ACME_STOPPED") + ")", stopped2.status == 200
                    && stopped2.json().getString("message").equals(I18n.tr("server.acme.stopped"))
                    && last("ACME_STOPPED").equals("Admin|site=" + blog + " success=true|" + FakeExchange.IP) && audit("ACME_STOPPED").size() == stopLines + 1);
            FakeExchange issue = post(api, CERT, new JSONObject().put("action", "issue").put("domain", blog).toString());
            check("  issue, acme.sh not there: 409, said in the pages' shape (until 06/12/2026 a 200)", refused(issue, 409, "server.acme.notInstalled")
                    && !issue.json().has("message"));
            check("  a name that is no site's: 404 first, whatever the action; another action for a site: 400; nothing stopped",
                    refused(post(api, CERT, new JSONObject().put("action", "issue").put("domain", missing).toString()), 404, "server.vhost.notFound")
                            && refused(post(api, CERT, new JSONObject().put("action", "stop").put("domain", missing).toString()), 404, "server.vhost.notFound")
                            && refused(post(api, CERT, new JSONObject().put("action", "renew").put("domain", missing).toString()), 404, "server.vhost.notFound")
                            && refused(post(api, CERT, new JSONObject().put("action", "renew").put("domain", blog).toString()), 400, "server.common.invalidAction")
                            && refused(post(api, CERT, new JSONObject().put("action", 1).put("domain", blog).toString()), 400, "server.common.invalidAction")
                            && refused(post(api, CERT, new JSONObject().put("action", "stop").put("domain", 1).toString()), 400, "server.vhost.domainRequired")
                            && audit("ACME_STOPPED").size() == stopLines + 1);
            check("  without the CSRF token: 403, nothing stopped", refused(call(api, "POST", CERT,
                    new JSONObject().put("action", "stop").put("domain", blog).toString(), null), 403, "server.common.invalidToken")
                    && audit("ACME_STOPPED").size() == stopLines + 1);

            // The token root opens for a request it forwards (SSLWebServer.workToken; the pages above get theirs from
            // FakeExchange): the action root read and checked goes in it, with the administrator signed in and the
            // request's address. A stop's request stops and orders nothing; one whose action root did not read, nothing.
            OUT.println("  -- the token root opens for the request it forwards --");
            org.daemoxcp.web.webserver.Access certAccess = FakeExchange.ACCESS.get(CERT);
            org.daemoxcp.web.webserver.SessionView.Info who = new org.daemoxcp.web.webserver.SessionView.Info("s-fwd", OPERATOR, "owner",
                    java.util.Set.of(), "", "en", true, true);
            String fwdIp = "198.51.100.77";
            org.daemoxcp.web.webserver.RootChannel.Request fwd = new org.daemoxcp.web.webserver.RootChannel.Request(CERT, "POST", CERT, "",
                    java.util.Map.of(), fwdIp, "en", "s-fwd", null);
            FakeExchange stopRequest = new FakeExchange("POST", CERT, "{}");
            org.daemoxcp.web.webserver.ExchangeScope.put(stopRequest, org.daemoxcp.web.webserver.Access.ACTION_ATTRIBUTE, "stop");
            String stopToken = SSLWebServer.workToken(CERT, certAccess, stopRequest, fwd, who);
            int forwardedStops = audit("ACME_STOPPED").size();
            JSONObject orderedByStop, stoppedByStop;
            try {
                orderedByStop = askWith(stopToken, "site_cert_issue", named(blog));
                stoppedByStop = askWith(stopToken, "site_cert_stop", named(blog));
            } finally {
                WorkOps.close(stopToken);
            }
            check("a stop's request: its token stops, root's line with the administrator signed in and the request's address, and orders nothing ("
                    + orderedByStop + ", " + last("ACME_STOPPED") + ")", orderedByStop.has("refused") && stoppedByStop.optBoolean("exists")
                    && audit("ACME_STOPPED").size() == forwardedStops + 1 && last("ACME_STOPPED").equals(OPERATOR + "|site=" + blog + " success=true|" + fwdIp));
            FakeExchange noAction = new FakeExchange("POST", CERT, "{}");
            String noActionToken = SSLWebServer.workToken(CERT, certAccess, noAction, fwd, who);
            try {
                check("  a request whose action root did not read: no order, no stop, no package, nothing written",
                        askWith(noActionToken, "site_cert_issue", named(blog)).has("refused") && askWith(noActionToken, "site_cert_stop", named(blog)).has("refused")
                                && askWith(noActionToken, "acme_install", new JSONObject()).has("refused") && audit("ACME_STOPPED").size() == forwardedStops + 1);
            } finally {
                WorkOps.close(noActionToken);
            }
            // A GET's token may only read, a POST's of a route without actions may change (Access.changes): a site's
            // permissions asked (of a name that is no site's, so nothing is done either way).
            org.daemoxcp.web.webserver.Access permsAccess = FakeExchange.ACCESS.get(PERMISSIONS);
            String getToken = SSLWebServer.workToken(PERMISSIONS, permsAccess, new FakeExchange("GET", PERMISSIONS, null),
                    new org.daemoxcp.web.webserver.RootChannel.Request(PERMISSIONS, "GET", PERMISSIONS, "", java.util.Map.of(), fwdIp, "en", "s-fwd", null), who);
            String postToken = SSLWebServer.workToken(PERMISSIONS, permsAccess, new FakeExchange("POST", PERMISSIONS, "{}"),
                    new org.daemoxcp.web.webserver.RootChannel.Request(PERMISSIONS, "POST", PERMISSIONS, "", java.util.Map.of(), fwdIp, "en", "s-fwd", null), who);
            try {
                JSONObject byGet = askWith(getToken, "site_permissions", named(missing)), byPost = askWith(postToken, "site_permissions", named(missing));
                check("  a GET's token may only read, a POST's changes (" + byGet + ", " + byPost + ")", byGet.has("refused")
                        && !byPost.has("refused") && !byPost.optBoolean("exists", true));
            } finally {
                WorkOps.close(getToken);
                WorkOps.close(postToken);
            }
        } finally {
            AcmeSh.program = keepProgram;
            AcmeSh.home = keepHome;
        }
    }

    static void users() throws Exception {
        OUT.println("\n== /api/vhost_users: the sites' users and PHP, read and changed by root with its lines ==");
        org.daemoxcp.web.handlers.vhost.VhostUsers api = new org.daemoxcp.web.handlers.vhost.VhostUsers();
        String uri = "/api/vhost_users";
        java.util.function.Function<JSONObject, FakeExchange> send = b -> {
            try { return call(api, "POST", uri, b.toString(), csrf); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        FakeExchange state = call(api, "GET", uri, null, null);
        List<String> listed = new ArrayList<>();
        for (Object o : state.json().getJSONArray("sites")) listed.add(((JSONObject) o).getString("site"));
        check("each site's user and PHP: the sites the panel has (" + listed + ")", state.status == 200 && listed.equals(VirtualHost.inventory())
                && state.json().getInt("total") == listed.size());
        check("one site's PHP: a site the panel does not have, in capitals: 404; none: 400",
                refused(call(api, "GET", uri + "?action=php&site=missing.example.com", null, null), 404, "server.vhost.notFound")
                        && refused(call(api, "GET", uri + "?action=php", null, null), 400, "server.vhost.domainRequired")
                        && refused(call(api, "GET", uri + "?action=php&site=BLOG.example.com", null, null), 404, "server.vhost.notFound")
                        && refused(call(api, "GET", uri + "?action=php&site=missing.example.com&site=blog.example.com", null, null), 404,
                                "server.vhost.notFound"));
        FakeExchange php = call(api, "GET", uri + "?action=php&site=blog.example.com", null, null);
        check("  blog's: its choice, where it runs, the options (" + php.text() + ")", php.status == 200 && php.json().getBoolean("success")
                && php.json().has("choice") && php.json().has("placement") && php.json().has("options"));

        // The system's side replaced (SiteUser.os): it refuses everything, so nothing of the VM changes; what root asked is kept.
        SiteUser.OsAccess keepOs = SiteUser.os;
        List<String> asked = new ArrayList<>();
        String passwd = Files.readString(SiteUser.passwd);
        Path isoConf = VirtualHost.vhosts.resolve("iso.example.com.conf"), isoPool = SiteUser.pool.resolve("iso_example_com.conf");
        SiteUser.os = new SiteUser.OsAccess() {
            @Override public SiteUser.Outcome run(String... command) { asked.add(String.join(" ", command)); return new SiteUser.Outcome(false, "refused by the test"); }
            @Override public boolean socketReady(String path) { return false; }
            @Override public java.util.Optional<String> owner(Path p) {
                // iso.example.com's folder root's (with its user, pool and socket below: an isolated site); any other nobody's.
                return p.getFileName() != null && p.getFileName().toString().equals("iso.example.com") ? java.util.Optional.of("root") : java.util.Optional.empty();
            }
            @Override public SafeTree.Result files(String what, List<String> names, String owner, String mode) {
                asked.add(what + " " + names);
                return new SafeTree.Result(0, 0, 0, 0, List.of(), List.of(), List.of("refused by the test"));
            }
        };
        try {
            int lines = audit("SITE_ISOLATED").size();
            check("isolate a site the panel does not have: 404, nothing asked of the system, no line",
                    refused(send.apply(new JSONObject().put("action", "isolate").put("vhost", "missing.example.com")), 404, "server.vhost.notFound")
                            && asked.isEmpty() && audit("SITE_ISOLATED").size() == lines);
            check("  a name that is not a string, or none: 400, said, nothing asked",
                    refused(send.apply(new JSONObject().put("action", "isolate").put("vhost", 1)), 400, "server.vhost.domainRequired")
                            && refused(send.apply(new JSONObject().put("action", "isolate")), 400, "server.vhost.domainRequired")
                            && asked.isEmpty() && audit("SITE_ISOLATED").size() == lines);
            check("a body over 2,000 bytes: 413, said as too large, never read whole: nothing asked of the system, no line",
                    refused(send.apply(new JSONObject().put("action", "isolate").put("vhost", "blog.example.com").put("x", "a".repeat(3000))), 413,
                            "server.common.tooLarge") && asked.isEmpty() && audit("SITE_ISOLATED").size() == lines);
            java.time.Duration keepWait = FileJobs.waitFor;
            FileJobs.waitFor = java.time.Duration.ZERO;
            java.util.concurrent.CountDownLatch ends = new java.util.concurrent.CountDownLatch(1);
            FileJobs.run("blog.example.com", "Admin", "copy", () -> { ends.await(); return new JSONObject().put("success", true); });
            FakeExchange working = send.apply(new JSONObject().put("action", "isolate").put("vhost", "blog.example.com"));
            ends.countDown();
            for (int i = 0; i < 100 && FileJobs.working("blog.example.com"); i++) Thread.sleep(20);
            FileJobs.waitFor = keepWait;
            check("isolate a site whose files are being copied: refused, said, nothing asked of the system (" + working.text() + ")", !working.json().getBoolean("success")
                    && working.json().getString("error").equals(I18n.tr("server.w.fm.busy")) && asked.isEmpty());
            lines = audit("SITE_ISOLATED").size();
            FakeExchange one = send.apply(new JSONObject().put("action", "isolate").put("vhost", "blog.example.com"));
            check("isolate blog: root asks the system for its user, refused here: 500, said, its steps kept, not isolated (" + one.text() + ")",
                    one.status == 500 && !one.json().getBoolean("success") && !one.json().optString("error").isEmpty() && one.json().has("steps")
                            && !one.json().has("csrf_token") && asked.stream().anyMatch(x -> x.startsWith("/usr/sbin/pw useradd -n blog_example_com ")));
            check("  its line with the request's administrator and address", last("SITE_ISOLATED").equals("Admin|vhost=blog.example.com user= success=false|"
                    + FakeExchange.IP) && audit("SITE_ISOLATED").size() == lines + 1);
            // iso: a site isolated already (its user, its pool, its socket in its file, its folder root's): left as it is.
            String isoUser = "iso_example_com";
            Files.writeString(SiteUser.passwd, passwd + isoUser + ":*:2902:2902:" + SiteUser.COMMENT + "iso.example.com:"
                    + VirtualHost.sitesRoot().resolve("iso.example.com") + ":/usr/sbin/nologin\n");
            Files.writeString(isoPool, "[" + isoUser + "]\n");
            write(isoConf, "server {\n    server_name iso.example.com;\n    location ~ \\.php$ {\n        fastcgi_pass unix:"
                    + SiteUser.socketOf(isoUser) + ";\n    }\n}\n");
            check("  iso is isolated as the list reads it", SiteUser.stateOf("iso.example.com").getBoolean("isolated"));
            int before = audit("SITE_ISOLATED").size();
            FakeExchange all = send.apply(new JSONObject().put("action", "isolate_all"));
            int sites = VirtualHost.inventory().size();
            List<String> allLines = audit("SITE_ISOLATED").subList(before, audit("SITE_ISOLATED").size());
            check("isolate every site: each one not isolated tried, none done here, a line each; iso left alone (" + all.json().optInt("done", -1) + "/"
                    + sites + ")", all.status == 500 && !all.json().getBoolean("success") && all.json().getInt("done") == 0
                    && all.json().getString("error").equals(I18n.tr("server.site.partialAll", java.util.Map.of("done", 0, "total", sites - 1)))
                    && all.json().getJSONArray("results").length() == sites - 1 && allLines.size() == sites - 1
                    && allLines.stream().noneMatch(l -> l.contains("vhost=iso.example.com ")) && !asked.toString().contains(isoUser));
            FakeExchange badChoice = send.apply(new JSONObject().put("action", "php_version").put("vhost", "blog.example.com").put("phpChoice", "8.4; rm -rf /"));
            check("a PHP that is not one: 400, said, no job (until 06/12/2026 a 200)", refused(badChoice, 400, "server.sitePhp.badChoice")
                    && !badChoice.json().has("jobId"));
            // A number is no choice, even one that written as text would be (8.5): the values as the page typed them.
            boolean numbersRefused = true;
            for (Object n : new Object[] { 84, 8.5, 8.4 }) {
                FakeExchange numbered = send.apply(new JSONObject().put("action", "php_version").put("vhost", "blog.example.com").put("phpChoice", n));
                numbersRefused &= refused(numbered, 400, "server.sitePhp.badChoice") && !numbered.json().has("jobId");
            }
            check("  a choice that is not a string (84, 8.5, 8.4): 400, said, no job", numbersRefused);
            check("  for a site the panel does not have: 404",
                    refused(send.apply(new JSONObject().put("action", "php_version").put("vhost", "missing.example.com").put("phpChoice", "default")), 404, "server.vhost.notFound"));
            FakeExchange noJob = send.apply(new JSONObject().put("action", "php_version_status").put("jobId", "site-php-1"));
            check("a job that does not exist: 404, said (until 06/12/2026 a 200)", refused(noJob, 404, "server.php.ext.noJob")
                    && refused(send.apply(new JSONObject().put("action", "php_version_status").put("jobId", 1)), 404, "server.php.ext.noJob"));
            check("another action: 400", refused(send.apply(new JSONObject().put("action", "isolate_everything")), 400, "server.common.invalidAction")
                    && refused(send.apply(new JSONObject().put("action", 1)), 400, "server.common.invalidAction"));
            check("the token in the body, as until 06/12/2026: 403, nothing asked", refused(call(api, "POST", uri,
                    new JSONObject().put("action", "isolate_all").put("csrf_token", csrf).toString(), null), 403, "server.common.invalidToken")
                    && audit("SITE_ISOLATED").size() == before + sites - 1);
            check("no token: 403, nothing asked", refused(call(api, "POST", uri, new JSONObject().put("action", "isolate_all").toString(), null), 403,
                    "server.common.invalidToken") && audit("SITE_ISOLATED").size() == before + sites - 1);
            // A PHP moved: blog has no user of its own, so the job ends at once with nothing changed; its line written by root
            // with the request's administrator and address (SitePhpVersion).
            FakeExchange move = send.apply(new JSONObject().put("action", "php_version").put("vhost", "blog.example.com").put("phpChoice", "default"));
            String moveJob = move.json().optString("jobId", "");
            JSONObject moved = new JSONObject();
            for (int i = 0; i < 100 && !moved.optString("status").equals("error") && !moved.optString("status").equals("completed"); i++) {
                Thread.sleep(100);
                moved = send.apply(new JSONObject().put("action", "php_version_status").put("jobId", moveJob)).json().optJSONObject("job", new JSONObject());
            }
            check("a PHP moved for blog, which has no user: its job ends in an error, said (" + moved + ")", move.status == 200
                    && move.json().getBoolean("success") && !move.json().has("csrf_token") && moved.optString("status").equals("error"));
            check("  its line with the request's administrator and address (" + last("SITE_PHP_VERSION") + ")",
                    last("SITE_PHP_VERSION").equals("Admin|vhost=blog.example.com choice=default success=false|" + FakeExchange.IP));
        } finally {
            SiteUser.os = keepOs;
            Files.deleteIfExists(isoConf);
            Files.deleteIfExists(isoPool);
            Files.writeString(SiteUser.passwd, passwd);
        }
    }

    // ===================== the sites' checker =====================

    static void checker(Path base) throws Exception {
        OUT.println("\n== /api/vhost_checker: the sites' files read where the list is, its repairs audited ==");
        org.daemoxcp.web.handlers.vhost.VhostCheckerApi api = new org.daemoxcp.web.handlers.vhost.VhostCheckerApi();
        String uri = "/api/vhost_checker";
        Path keep = VirtualHost.vhosts;
        int[] reloads = {0};
        try {
            // A folder of sites of its own: noname, whose file lost its server_name, with its certificate and key.
            VirtualHost.vhosts = Files.createDirectories(base.resolve("checker-vhosts"));
            write(VirtualHost.vhosts.resolve("noname.example.com.conf"), "server {\n    listen 443 ssl;\n}\n");
            Path ssl = Files.createDirectories(base.resolve("noname.example.com/ssl"));
            VhostRoutesTest.selfSigned(ssl, "noname.example.com");
            SiteKeys.secureQuietly(base.resolve("noname.example.com"));
            NginxControl.reload = () -> { reloads[0]++; return RELOAD.getAsBoolean(); };
            FakeExchange found = call(api, "GET", uri, null, null);
            check("GET: the site's own file read, its missing server_name said (" + found.text() + ")", found.status == 200
                    && found.text().contains("\"missing_server_name\"") && found.text().contains("noname.example.com"));
            check("POST with a body that is not {}: 400", refused(post(api, uri, "{\"domain\":\"noname.example.com\"}"), 400, "server.common.badRequest"));
            check("POST without the token: 403", refused(call(api, "POST", uri, "{}", null), 403, "server.common.invalidToken"));
            check("PUT: 405 with Allow GET, POST", refused(call(api, "PUT", uri, "{}", csrf), 405, "server.common.methodNotAllowed")
                    && "GET, POST".equals(call(api, "PUT", uri, "{}", csrf).responseHeaders.getFirst("Allow")));
            FakeExchange fixed = post(api, uri, "{}");
            check("the repair: the file drawn again from its settings, nginx reloaded once, nothing left (" + fixed.text() + ")", fixed.status == 200
                    && fixed.json().getInt("failed_count") == 0 && fixed.json().getInt("fixed_count") >= 1 && fixed.json().getBoolean("nginx_reloaded")
                    && reloads[0] == 1 && Files.readString(VirtualHost.vhosts.resolve("noname.example.com.conf")).contains("server_name noname.example.com"));
            check("  its line: what was fixed, the site drawn, success (" + last("SITES_CHECKER_FIX") + ")", last("SITES_CHECKER_FIX").matches(
                    "Admin\\|fixed=[1-9][0-9]* failed=0 drawn=noname\\.example\\.com reloaded=true success=true\\|" + java.util.regex.Pattern.quote(FakeExchange.IP)));
            check("  and nothing to say about it any more", !call(api, "GET", uri, null, null).text().contains("missing_server_name"));
            // bare: a site without its certificate, which only a person can give: left, said, success=false.
            write(VirtualHost.vhosts.resolve("bare.example.com.conf"), "server {\n    server_name bare.example.com;\n}\n");
            Files.createDirectories(base.resolve("bare.example.com"));
            FakeExchange left = post(api, uri, "{}");
            check("a site without its certificate: left to a person, said; its line with success=false (" + last("SITES_CHECKER_FIX") + ")",
                    left.status == 200 && left.json().getInt("failed_count") >= 1 && left.text().contains("bare.example.com")
                            && last("SITES_CHECKER_FIX").matches("Admin\\|fixed=[0-9]+ failed=[1-9][0-9]* drawn=- reloaded=false success=false\\|.*"));
            VirtualHost.vhosts = base.resolve("no-such-vhosts");
            check("the sites' folder missing: 404, said, never its path (rule r19)", call(api, "GET", uri, null, null).json().optString("error")
                    .equals(I18n.tr("server.vhost.check.noDir")));
        } finally {
            VirtualHost.vhosts = keep;
            NginxControl.reload = RELOAD;
        }
    }
}
