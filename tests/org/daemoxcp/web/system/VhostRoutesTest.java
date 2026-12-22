package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.daemoxcp.web.handlers.vhost.DeleteVhost;
import org.daemoxcp.web.handlers.vhost.EditVhostPage;
import org.daemoxcp.web.handlers.vhost.ListVhosts;
import org.daemoxcp.web.handlers.vhost.UpdateVhost;
import org.daemoxcp.web.handlers.vhost.VhostCloudflareSync;

/**
 * The virtual host routes, with the real handlers: session, CSRF, names.
 *
 * Before, /delete_vhost, /modify_virtualhost and /get_vhosts answered anyone: without a
 * session you could delete a site (with its folder), rewrite its configuration and
 * certificates, read the list of sites. /mod_vhost put into the page the name taken from the
 * link, as it was. Here the requests go through the SSLWebServer handlers with a temporary
 * SQLite database and a real session; the deletion logic works in a temporary folder.
 *
 * Run it from an empty folder containing "database/" (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.VhostRoutesTest)
 */
public class VhostRoutesTest {

    private static int failed = 0;

    /** A self-signed certificate and its key for the name only, in the folder, as a site's ssl/ holds them. */
    static void selfSigned(Path dir, String name) throws Exception {
        Process p = new ProcessBuilder("/usr/bin/openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                "-days", "30", "-keyout", dir.resolve(name + ".key").toString(), "-out", dir.resolve(name + ".crt").toString(),
                "-subj", "/CN=" + name, "-addext", "subjectAltName=DNS:" + name).redirectErrorStream(true).start();
        String said = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new IllegalStateException("openssl: " + said);
    }

    /** A static field of a handler, for a test that fills it as the handler does. */
    static Object field(Class<?> c, String name) throws ReflectiveOperationException {
        java.lang.reflect.Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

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

    // The handlers print debug lines: they go elsewhere, here only the results are shown.
    static final PrintStream OUT = System.out;

    static void write(Path p, String t) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, t);
    }

    static final class FakeNginx implements VirtualHost.Nginx {
        int probes = 0;
        /** nginx -t refusing the configuration without the site's file: the deletion put back. */
        boolean refuse = false;
        @Override public VirtualHost.Outcome probe() { probes++; return new VirtualHost.Outcome(!refuse, refuse ? "nginx: [emerg] refused" : "ok"); }
        @Override public VirtualHost.Outcome reload() { return new VirtualHost.Outcome(true, ""); }
    }

    /** A refusal in the pages' shape: the status, {"success": false, "error": text}, no "message", never a CSRF token. */
    static boolean refusedWith(FakeExchange e, int status, String text) {
        JSONObject j = e.json();
        return e.status == status && Boolean.FALSE.equals(j.opt("success")) && text.equals(j.optString("error"))
                && !j.has("message") && !j.has("csrf_token");
    }

    public static void main(String[] args) throws Exception {
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        // The audit lines go to the panel's database, in the table the sign-in's start makes (AuthStore): the same one here.
        try (java.sql.Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS audit_log (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at DATETIME NOT NULL,"
                    + " actor TEXT NOT NULL, action TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '', ip TEXT NOT NULL DEFAULT '')");
        }
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        FakeExchange.cookie = prefix + "=" + sid;
        String csrf = Main.sessionsManager.getCsrfToken(sid);

        Path base = Files.createTempDirectory("vhost-routes-test");
        VirtualHost.vhosts = base.resolve("vhosts");
        VirtualHost.archive = base.resolve("vhosts_deleted");
        VirtualHost.sites = base;
        // The site's user (none here) and its folder closed at the deletion (VHOST-OVERHAUL.md stage 5): the test's, never the server's.
        SiteUser.sites = base;
        SiteUser.passwd = Files.writeString(base.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n");
        // newsyslog's file for the sites' logs (SiteLogs, written after a site is made or deleted): the test's, never the server's.
        SiteLogs.conf = base.resolve("newsyslog-sites.conf");
        SiteLogs.siteConfs = base.resolve("site-logs");
        SiteLogs.cronFile = base.resolve("cron.d/daemoxcp-site-logs");
        write(VirtualHost.vhosts.resolve("blog.example.com.conf"), "server {\n    server_name blog.example.com;\n}\n");
        write(VirtualHost.vhosts.resolve("shop.example.com.conf"), "server {\n    server_name shop.example.com;\n}\n");
        write(base.resolve("blog.example.com/public_html/index.php"), "<?php echo 'site';\n");
        FakeNginx nginx = new FakeNginx();
        VirtualHost.nginx = nginx;
        CloudflareDns.localAddresses = java.util.Set::of;
        Path conf = VirtualHost.vhosts.resolve("blog.example.com.conf");

        DeleteVhost del = new DeleteVhost();

        OUT.println("\n== /vhost_parent_certs: the parent's certificate, never its key ==");
        write(base.resolve("blog.example.com/ssl/blog.example.com.crt"), "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n");
        write(base.resolve("blog.example.com/ssl/blog.example.com.key"), "-----BEGIN PRIVATE KEY-----\nSECRETKEY\n-----END PRIVATE KEY-----\n");
        FakeExchange parent = FakeExchange.run(new org.daemoxcp.web.handlers.vhost.VhostParentCertificates(),
                new FakeExchange("GET", "/vhost_parent_certs?domain=shop.blog.example.com", null).withCookie());
        check("found: the certificate, the key stays on the server", parent.status == 200 && parent.json().getBoolean("found")
                && parent.json().getString("certificate").contains("BEGIN CERTIFICATE") && parent.json().optBoolean("keyOnServer"));
        check("... never the private key in the answer", !parent.text().contains("PRIVATE KEY") && !parent.text().contains("SECRETKEY")
                && !parent.json().has("certificateKey"));
        check("the route needs sites.manage (the viewer role read every parent's key)", "sites.manage".equals(
                org.daemoxcp.web.webserver.Routes.all().stream().filter(r -> r.path().equals("/vhost_parent_certs")).findFirst().orElseThrow().access().readPermission()));

        OUT.println("\n== /insert_vhost: refused before anything is written ==");
        org.daemoxcp.web.handlers.vhost.CreateVhost create = new org.daemoxcp.web.handlers.vhost.CreateVhost();
        String crt = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----";
        String insertCsrf = csrf;
        java.util.function.Function<JSONObject, FakeExchange> insert = b -> {
            try {
                return FakeExchange.run(create, new FakeExchange("POST", "/insert_vhost", b.toString()).withCookie().withToken(insertCsrf));
            } catch (Exception e) { throw new RuntimeException(e); }
        };
        FakeExchange again = insert.apply(new JSONObject().put("domain", "blog.example.com").put("certificate", crt)
                .put("certificateKey", "-----BEGIN PRIVATE KEY-----\nNEW\n-----END PRIVATE KEY-----"));
        check("a site that exists: 409, its key untouched (it was written over before the script refused)", again.status == 409
                && Files.readString(base.resolve("blog.example.com/ssl/blog.example.com.key")).contains("SECRETKEY"));
        FakeExchange hugeMaking = insert.apply(new JSONObject().put("domain", "huge.example.com").put("certificate", crt).put("x", "a".repeat(100_001)));
        check("a body over 100,000 bytes: 413, said as too large, never read whole, nothing made (" + hugeMaking.status + ")",
                hugeMaking.status == 413 && hugeMaking.text().contains(I18n.tr("server.common.tooLarge")) && !VirtualHost.exists("huge.example.com"));
        // The session's CSRF token, compared in constant time (rule r14): without it or with another, 403 and nothing made.
        for (String token : new String[] { null, "x", csrf + "x" }) {
            JSONObject b = new JSONObject().put("domain", "notoken.example.com").put("certificate", crt);
            FakeExchange sent = new FakeExchange("POST", "/insert_vhost", b.toString()).withCookie();
            if (token != null) sent.withToken(token);
            FakeExchange noToken = FakeExchange.run(create, sent);
            check("a making " + (token == null ? "without the token" : "with another token") + ": 403, nothing made (" + noToken.status + ")",
                    noToken.status == 403 && !VirtualHost.exists("notoken.example.com"));
        }
        // The token is asked before the body: without it, a body over the bound or not JSON is never read (403, not 413 or 400).
        for (String unread : new String[] { new JSONObject().put("domain", "notoken.example.com").put("x", "a".repeat(100_001)).toString(), "not json" }) {
            FakeExchange first = FakeExchange.run(create, new FakeExchange("POST", "/insert_vhost", unread).withCookie());
            check("a making without the token, its body " + (unread.length() > 100 ? "over the bound" : "not JSON")
                    + ": 403, the token asked first, the body never read (" + first.status + ")", first.status == 403 && !VirtualHost.exists("notoken.example.com"));
        }
        FakeExchange inBody = FakeExchange.run(create, new FakeExchange("POST", "/insert_vhost", new JSONObject().put("domain", "notoken.example.com")
                .put("certificate", crt).put("csrf_token", csrf).toString()).withCookie());
        check("the token in the body, as until 06/12/2026: 403, nothing made (the header is the pages' one way, PAGES-SHAPE.md)",
                inBody.status == 403 && !VirtualHost.exists("notoken.example.com"));
        check("the parent's key for a domain it is not the parent of: 400", insert.apply(new JSONObject().put("domain", "a.shop.example.com")
                .put("certificate", crt).put("parentKeyFrom", "blog.example.com")).status == 400);
        check("the parent's key of a name that is not a site: 400", insert.apply(new JSONObject().put("domain", "a.other.example.org")
                .put("certificate", crt).put("parentKeyFrom", "other.example.org")).status == 400);
        // A folder with a key where no site is served (a site deleted, its folder kept): the key is not handed on either.
        write(base.resolve("gone.example.org/ssl/gone.example.org.key"), "-----BEGIN PRIVATE KEY-----\nGONE\n-----END PRIVATE KEY-----\n");
        check("the parent's key of a folder with a key that is no site of the panel: 400", insert.apply(new JSONObject()
                .put("domain", "a.gone.example.org").put("certificate", crt).put("parentKeyFrom", "gone.example.org")).status == 400
                && !Files.exists(base.resolve("a.gone.example.org")));
        check("the parent's key of a path: 400", insert.apply(new JSONObject().put("domain", "a.blog.example.com")
                .put("certificate", crt).put("parentKeyFrom", "../config")).status == 400);
        FakeExchange spaced = insert.apply(new JSONObject().put("domain", "a.blog.example.com").put("certificate", crt).put("parentKeyFrom", " blog.example.com"));
        FakeExchange asIs = insert.apply(new JSONObject().put("domain", "a.blog.example.com").put("certificate", crt).put("parentKeyFrom", "blog.example.com"));
        check("the parent's name with a space at its edge: refused as no parent's, never cleaned (rule r4; until stage 5 it was trimmed);"
                        + " as it is, its key taken (here the certificate refused next): " + asIs.json().optString("error"),
                spaced.status == 400 && spaced.json().optString("error").equals(I18n.tr("server.vhost.parentKeyInvalid"))
                        && asIs.status == 400 && !asIs.json().optString("error").equals(I18n.tr("server.vhost.parentKeyInvalid"))
                        && !Files.exists(base.resolve("a.blog.example.com")));
        check("no key and no parent: 400", insert.apply(new JSONObject().put("domain", "new.example.org").put("certificate", crt)).status == 400);
        // A site's folder is /home/panel/<name>, next to the panel's own entries (found reading the code, 01/12/2026).
        String newKey = "-----BEGIN PRIVATE KEY-----\nNEW\n-----END PRIVATE KEY-----";
        for (String n : java.util.List.of("config", "work", "work-config", "database", "daemoxcp-web.jar", "install_scripts", "localhost", "example.123"))
            check("a new site named \"" + n + "\" (one of the panel's entries, or not a full domain name): 400, nothing made",
                    insert.apply(new JSONObject().put("domain", n).put("certificate", crt).put("certificateKey", newKey)).status == 400 && !Files.exists(base.resolve(n + "/ssl")));
        check("names a new site may take: a domain, a subdomain, an IDN", VirtualHost.newSiteName("example.org") && VirtualHost.newSiteName("shop.example.co.uk")
                && VirtualHost.newSiteName("xn--80ak6aa92e.xn--p1ai") && VirtualHost.newSiteName("Shop.Example.COM"));
        check("names it may not: no dot, a label of digits for the top level, a label that starts or ends with -, too long",
                !VirtualHost.newSiteName("intranet") && !VirtualHost.newSiteName("a.b.123") && !VirtualHost.newSiteName("-a.example.org")
                        && !VirtualHost.newSiteName("a-.example.org") && !VirtualHost.newSiteName("a".repeat(64) + ".example.org") && !VirtualHost.newSiteName(null));

        OUT.println("\n== /insert_vhost: the source, the aliases, acme.sh, the PHP, a name being made (VHOST-OVERHAUL.md stage 5) ==");
        // The PHPs the form offers, the test's: the server's 8.4 (pkg), 8.5's jail, the sites moved to the jails, Default 8.4.
        Path jailConf = Files.createDirectories(base.resolve("jail.conf.d"));
        PhpJails.confDir = jailConf.toString();
        Files.writeString(jailConf.resolve("daemoxcp_php85.conf"), "daemoxcp_php85 {}\n");
        PhpJails.runner = (t, env, cmd) -> new org.daemoxcp.web.util.Shell.Result(0,
                String.join(" ", cmd).equals("/usr/sbin/pkg query %n") ? "php84\nphp84-gd\nnginx\n" : "", false, java.util.List.of());
        java.util.Map<String, String> phpSettings = new java.util.HashMap<>(java.util.Map.of(SitesToJails.DEFAULT, "8.4", SitesToJails.MOVED, "1"));
        SitePhp.settings = new SitePhp.Settings() {
            @Override public String get(String k) { return phpSettings.getOrDefault(k, ""); }
            @Override public void set(String k, String v) { phpSettings.put(k, v); }
        };
        // acme.sh "installed": a program there, a home of acme's; nothing of it runs (every request below is refused first).
        Path acmeHome = Files.createDirectories(base.resolve("acme-home"));
        Files.setOwner(acmeHome, acmeUser(acmeHome));
        Path acmeProgram = Files.writeString(base.resolve("acme.sh"), "#!/bin/sh\nexit 1\n");
        AcmeSh.home = acmeHome;
        AcmeSh.program = base.resolve("no-acme.sh");
        FakeExchange source = insert.apply(new JSONObject().put("domain", "new.example.org").put("source", "acme")
                .put("certificate", crt).put("certificateKey", newKey));
        FakeExchange spacedSource = insert.apply(new JSONObject().put("domain", "new.example.org").put("source", "letsencrypt ")
                .put("certificate", crt).put("certificateKey", newKey));
        // Refused for its source, not for what follows: taken as a pasted certificate, the request would be refused all the
        // same (the test's certificate is not one), with other words.
        check("a source that is neither \"certificate\" nor \"letsencrypt\" (one with a space at its edge too: never cleaned): 400 for it, nothing made",
                source.status == 400 && spacedSource.status == 400 && !Files.exists(base.resolve("new.example.org"))
                        && I18n.tr("server.common.badRequest").equals(source.json().optString("error"))
                        && I18n.tr("server.common.badRequest").equals(spacedSource.json().optString("error")));
        FakeExchange alias = insert.apply(new JSONObject().put("domain", "new.example.org").put("aliases", "www, -bad")
                .put("certificate", crt).put("certificateKey", newKey));
        check("an alias that is not a host name: 400, said with it, nothing made (until stage 5 it was dropped in silence)",
                alias.status == 400 && alias.json().optString("error").equals(I18n.tr("server.vhost.aliasInvalid", java.util.Map.of("alias", "-bad")))
                        && !Files.exists(base.resolve("new.example.org")));
        FakeExchange accent = insert.apply(new JSONObject().put("domain", "new.example.org").put("aliases", "caf\u00e9")
                .put("certificate", crt).put("certificateKey", newKey));
        check("  one with a letter outside ASCII: refused, shown with ? in its place, never echoed as it came",
                accent.status == 400 && accent.json().optString("error").contains("caf?") && !accent.text().contains("\u00e9")
                        && !accent.text().contains("\\u00e9"));
        check("  one with a path in it: refused", insert.apply(new JSONObject().put("domain", "new.example.org").put("aliases", "www.example.org/x")
                .put("certificate", crt).put("certificateKey", newKey)).status == 400);
        // Each of the two rules refuses what the other lets through: the characters and the whole length (isValidDomain),
        // the labels (PemTls.dnsName: none empty, none with a hyphen at its edge, not an address).
        String longAlias = String.join(".", java.util.Collections.nCopies(5, "a".repeat(60)));
        for (String bad : new String[] { "a..example.org", "a-.example.org", "www.-a.example.org", "192.0.2.1", longAlias })
            check("  the alias " + (bad.length() > 40 ? bad.substring(0, 20) + "... (" + bad.length() + " characters)" : bad) + ": refused, said with it",
                    bad.equals(VirtualHost.aliases("new.example.org", "www, " + bad).refused()));
        check("  host names taken, each lowercase and once, \"www\" under the site, never the site's own name",
                VirtualHost.aliases("new.example.org", "WWW, A.Example.org, a-b.example.org a.example.ORG,New.Example.Org")
                        .names().equals(java.util.List.of("www.new.example.org", "a.example.org", "a-b.example.org")));
        FakeExchange noAcme = insert.apply(new JSONObject().put("domain", "new.example.org").put("source", "letsencrypt"));
        check("Let's Encrypt without acme.sh: 400, said, nothing made", noAcme.status == 400
                && noAcme.json().optString("error").equals(I18n.tr("server.acme.notInstalled")) && !Files.exists(base.resolve("new.example.org")));
        AcmeSh.program = acmeProgram;
        check("  (acme.sh \"installed\" from here on)", AcmeSh.installed());
        for (String ip : java.util.List.of(" 8.8.8.8", "8.8.8.8 ", "10.0.0.5", "", "example.com")) {
            FakeExchange badIp = insert.apply(new JSONObject().put("domain", "new.example.org").put("source", "letsencrypt").put("cfAutoDns", true)
                    .put("cfAccountId", 1).put("cfSameIp", false).put("cfCustomContent", ip));
            check("Cloudflare's record for the address \"" + ip + "\" (not a public one written as it is): 400 before anything is made",
                    badIp.status == 400 && badIp.json().optString("error").equals(I18n.tr("server.vhost.cf.badIpRefused"))
                            && !Files.exists(base.resolve("new.example.org")));
        }
        FakeExchange sameIp = insert.apply(new JSONObject().put("domain", "new.example.org").put("source", "letsencrypt").put("cfAutoDns", true)
                .put("cfAccountId", 1).put("cfSameIp", true).put("cfCustomContent", " x").put("phpChoice", "9.9"));
        check("  the parent's address asked: the custom one not read (here the PHP refused next)", sameIp.status == 400
                && sameIp.json().optString("error").equals(I18n.tr("server.sitePhp.badChoice")));
        FakeExchange goodIp = insert.apply(new JSONObject().put("domain", "new.example.org").put("source", "letsencrypt").put("cfAutoDns", true)
                .put("cfAccountId", 1).put("cfSameIp", false).put("cfCustomContent", "8.8.8.8").put("phpChoice", "9.9"));
        check("  a public address: taken (here the PHP refused next)", goodIp.status == 400
                && goodIp.json().optString("error").equals(I18n.tr("server.sitePhp.badChoice")));
        String longName = "a".repeat(60) + ".example.org";
        FakeExchange tooLong = insert.apply(new JSONObject().put("domain", longName).put("source", "letsencrypt"));
        check("Let's Encrypt for a single name over 64 characters: 400, said, nothing made", tooLong.status == 400
                && tooLong.json().optString("error").equals(I18n.tr("server.acme.longSingleName", java.util.Map.of("site", longName)))
                && !Files.exists(base.resolve(longName)));
        java.util.function.Function<String, FakeExchange> php = c -> insert.apply(new JSONObject().put("domain", "new.example.org")
                .put("source", "letsencrypt").put("phpChoice", c));
        for (String c : java.util.List.of("9.9", "8.4", "host", "8.5; rm", "", "default"))
            check("the PHP \"" + c + "\" (" + (c.equals("default") ? "Default is 8.4, which has no jail" : c.equals("host")
                    ? "the sites are in the jails" : "not offered") + "): 400, said, nothing made", php.apply(c).status == 400
                    && php.apply(c).json().optString("error").equals(I18n.tr("server.sitePhp.badChoice")) && !Files.exists(base.resolve("new.example.org")));
        // A name being made: refused before a second job starts (the first one's set, filled as a making does).
        @SuppressWarnings("unchecked")
        java.util.Set<String> making = (java.util.Set<String>) field(org.daemoxcp.web.system.SiteMaking.class, "making");
        @SuppressWarnings("unchecked")
        java.util.Map<String, ?> jobs = (java.util.Map<String, ?>) field(org.daemoxcp.web.system.SiteMaking.class, "jobs");
        making.add("busy.example.org");
        FakeExchange busy = insert.apply(new JSONObject().put("domain", "busy.example.org").put("source", "letsencrypt").put("phpChoice", "8.5"));
        check("a name being made: 409, said, no second job", busy.status == 409
                && busy.json().optString("error").equals(I18n.tr("server.vhost.busy")) && jobs.isEmpty() && !Files.exists(base.resolve("busy.example.org")));
        phpSettings.put(SitesToJails.DEFAULT, "8.5");
        FakeExchange busyDefault = insert.apply(new JSONObject().put("domain", "busy.example.org").put("source", "letsencrypt"));
        check("  with no PHP asked: Default, 8.5 now, offered, so the same 409", busyDefault.status == 409 && jobs.isEmpty());
        making.remove("busy.example.org");

        OUT.println("\n== a making's job: its end, the name free again, the audit ==");
        Class<?> createClass = org.daemoxcp.web.system.SiteMaking.class;
        Class<?> askedClass = Class.forName(createClass.getName() + "$Asked");
        java.lang.reflect.Constructor<?> newAsked = askedClass.getDeclaredConstructors()[0];
        newAsked.setAccessible(true);
        java.lang.reflect.Method runJob = createClass.getDeclaredMethod("run", askedClass, org.daemoxcp.web.handlers.kafka.KafkaJob.class);
        runJob.setAccessible(true);
        java.lang.reflect.Field makerField = createClass.getDeclaredField("maker");
        makerField.setAccessible(true);
        Object realMaker = makerField.get(null);
        // The making replaced by one that ends as asked (an answer, or an exception), the job run as the handler starts it.
        java.util.function.BiFunction<Boolean, Object, org.daemoxcp.web.handlers.kafka.KafkaJob> runAs = (le, outcome) -> {
            try {
                makerField.set(null, java.lang.reflect.Proxy.newProxyInstance(createClass.getClassLoader(),
                        new Class<?>[] { Class.forName(createClass.getName() + "$Maker") }, (proxy, m, given) -> {
                            if (outcome instanceof Exception e) throw e;
                            return outcome;
                        }));
                org.daemoxcp.web.handlers.kafka.KafkaJob j = new org.daemoxcp.web.handlers.kafka.KafkaJob("site-make-1-1", "site_make", "test");
                making.add("done.example.org");
                runJob.invoke(null, newAsked.newInstance("done.example.org", "", le, "", "", "", "default", new JSONObject(), "tester", "203.0.113.7"), j);
                return j;
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            } finally {
                try { makerField.set(null, realMaker); } catch (IllegalAccessException e) { throw new RuntimeException(e); }
            }
        };
        java.util.function.Supplier<String> lastAudit = () -> {
            try (var st = Main.dbManager.get_connection().createStatement();
                 var rs = st.executeQuery("SELECT actor, detail, ip FROM audit_log WHERE action = 'SITE_CREATED' ORDER BY id DESC LIMIT 1")) {
                return rs.next() ? rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3) : "";
            } catch (java.sql.SQLException e) {
                return e.toString();
            }
        };
        org.daemoxcp.web.handlers.kafka.KafkaJob ended = runAs.apply(true, new JSONObject().put("success", true).put("message", "made"));
        check("made: the job completed with the making's answer, the name free again, the audit with the source and the PHP (" + lastAudit.get() + ")",
                "completed".equals(ended.status) && "made".equals(ended.result.optString("message")) && ended.errorMessage == null && ended.endTime > 0
                        && !making.contains("done.example.org")
                        && lastAudit.get().equals("tester|site=done.example.org certificate=letsencrypt php=default success=true|203.0.113.7"));
        ended = runAs.apply(false, new JSONObject().put("success", false).put("message", "not made"));
        check("not made: the job in error with the making's words, the name free again, the audit says so (" + lastAudit.get() + ")",
                "error".equals(ended.status) && "not made".equals(ended.errorMessage) && !making.contains("done.example.org")
                        && lastAudit.get().equals("tester|site=done.example.org certificate=given php=default success=false|203.0.113.7"));
        ended = runAs.apply(false, new java.io.IOException("the disk is full"));
        check("an exception of the making: the job in error, said by its kind, its words only in the log (rule r19), the name free again ("
                + ended.errorMessage + ")", "error".equals(ended.status) && I18n.tr("server.vhost.createFailed", java.util.Map.of("output", "IOException")).equals(ended.errorMessage)
                        && !making.contains("done.example.org") && lastAudit.get().endsWith("success=false|203.0.113.7"));
        ended = runAs.apply(false, new IllegalStateException());
        check("  one without words: said by its kind, never \"null\" (" + ended.errorMessage + ")", "error".equals(ended.status)
                && I18n.tr("server.vhost.createFailed", java.util.Map.of("output", "IllegalStateException")).equals(ended.errorMessage)
                && !making.contains("done.example.org"));

        // The real making, its files refused (a file where the ssl/ folder goes): said by the error's kind, never its words,
        // which name the site's folder (rule r19); the folder there before kept as it was.
        Path filesSite = Files.createDirectories(base.resolve("files.example.org"));
        Files.writeString(filesSite.resolve("ssl"), "not a folder\n");
        java.lang.reflect.Method realMake = createClass.getDeclaredMethod("make", askedClass, org.daemoxcp.web.handlers.kafka.KafkaJob.class);
        realMake.setAccessible(true);
        JSONObject filesFailed = (JSONObject) realMake.invoke(null, newAsked.newInstance("files.example.org", "", false,
                "certificate", "key", "", "default", new JSONObject(), "tester", "203.0.113.7"),
                new org.daemoxcp.web.handlers.kafka.KafkaJob("site-make-2-1", "site_make", "test"));
        check("the real making, its files refused: not made, said by the error's kind, no path on the page, the folder kept ("
                + filesFailed + ")", !filesFailed.optBoolean("success")
                && I18n.tr("server.vhost.createFailed", java.util.Map.of("output", "FileAlreadyExistsException")).equals(filesFailed.optString("message"))
                && !filesFailed.toString().contains(base.toString()) && Files.readString(filesSite.resolve("ssl")).equals("not a folder\n"));
        // The Cloudflare record's failure: said by the error's kind, never its words (rule r19).
        java.lang.reflect.Method cfRecord = createClass.getDeclaredMethod("maybeCreateCloudflareRecord", JSONObject.class, String.class);
        cfRecord.setAccessible(true);
        // Since stage 6b the work part makes the record (CloudflareDns.ask): an error of its, with a path in its words, and
        // a work part that does not answer.
        CloudflareDns.Work cfBefore = CloudflareDns.work;
        String cfSaid, cfSilent;
        try {
            CloudflareDns.work = (cfArgs, seconds) -> {
                throw new java.io.UncheckedIOException(new java.io.IOException(base + "/secret: refused"));
            };
            cfSaid = (String) cfRecord.invoke(null, new JSONObject().put("cfAutoDns", true).put("cfAccountId", 1), "www.blog.example.com");
            CloudflareDns.work = (cfArgs, seconds) -> {
                throw new java.io.IOException(base + "/secret: no answer");
            };
            cfSilent = (String) cfRecord.invoke(null, new JSONObject().put("cfAutoDns", true).put("cfAccountId", 1), "www.blog.example.com");
        } finally {
            CloudflareDns.work = cfBefore;
        }
        check("Cloudflare's record not made: said by the error's kind, none of its words on the page (" + cfSaid + ")",
                I18n.tr("server.vhost.cf.error", java.util.Map.of("error", "UncheckedIOException")).equals(cfSaid));
        check("  the work part not answering: said as such, none of the error's words (" + cfSilent + ")",
                I18n.tr("server.vhost.cf.error", java.util.Map.of("error", I18n.tr("server.work.noAnswer"))).equals(cfSilent));

        OUT.println("\n== /insert_vhost GET: what the form offers, a making followed ==");
        java.util.function.Function<String, FakeExchange> ask = q -> {
            try {
                return FakeExchange.run(create, new FakeExchange("GET", "/insert_vhost" + q, null).withCookie());
            } catch (Exception e) { throw new RuntimeException(e); }
        };
        JSONObject form = ask.apply("?form=1").json();
        check("the form: Default first (8.5), then 8.5's jail; no \"server's PHP\" once the sites are in the jails; acme.sh installed: " + form,
                form.optBoolean("success") && form.getJSONArray("php").length() == 2
                        && form.getJSONArray("php").getJSONObject(0).getString("value").equals("default")
                        && form.getJSONArray("php").getJSONObject(0).getString("version").equals("8.5")
                        && form.getJSONArray("php").getJSONObject(0).getBoolean("ready")
                        && form.getJSONArray("php").getJSONObject(1).getString("value").equals("8.5")
                        && form.getString("defaultPhp").equals("8.5") && form.getBoolean("acmeInstalled"));
        phpSettings.remove(SitesToJails.MOVED);
        phpSettings.put(SitesToJails.DEFAULT, "8.4");
        form = ask.apply("?form=1").json();
        check("  before the move: the server's PHP first, Default 8.4 shown not ready (no 8.4 jail): " + form,
                form.getJSONArray("php").length() == 3 && form.getJSONArray("php").getJSONObject(0).getString("value").equals("host")
                        && form.getJSONArray("php").getJSONObject(0).getString("version").equals("8.4")
                        && !form.getJSONArray("php").getJSONObject(1).getBoolean("ready"));
        AcmeSh.program = base.resolve("no-acme.sh");
        check("  acme.sh not installed: said to the form", !ask.apply("?form=1").json().getBoolean("acmeInstalled"));
        FakeExchange noJob = ask.apply("?jobId=site-make-1");
        check("a making the panel does not know: 404, said", noJob.status == 404
                && noJob.json().optString("error").equals(I18n.tr("server.vhost.noJob")));
        check("a GET asking nothing: 400", ask.apply("").status == 400 && ask.apply("?form=2").status == 400);
        check("a GET without a session: 401", FakeExchange.run(create, new FakeExchange("GET", "/insert_vhost?form=1", null)).status == 401);
        check("PUT: 405", FakeExchange.run(create, new FakeExchange("PUT", "/insert_vhost", "").withCookie()).status == 405);

        OUT.println("\n== /delete_vhost without a session: nothing ==");
        check("GET without a cookie: 401", FakeExchange.run(del, new FakeExchange("GET", "/delete_vhost?vhostname=blog.example.com", null)).status == 401);
        FakeExchange otherUa = new FakeExchange("GET", "/delete_vhost?vhostname=blog.example.com", null).withCookie();
        otherUa.requestHeaders.set("User-Agent", "Other");
        check("GET with the cookie but from another browser: 401", FakeExchange.run(del, otherUa).status == 401);
        // The cookie and the token in another browser. (Another address alone goes on: rule r14, since 26/11/2026.)
        FakeExchange otherBrowser = new FakeExchange("POST", "/delete_vhost", new JSONObject().put("vhost", "blog.example.com").toString()).withCookie().withToken(csrf);
        otherBrowser.requestHeaders.set("User-Agent", "Other/2.0");
        check("POST with the cookie and the token but from another browser: 401", FakeExchange.run(del, otherBrowser).status == 401);
        check("POST without a cookie: 401", FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "blog.example.com").toString())).status == 401);
        check("... and the configuration is still there", Files.exists(conf) && nginx.probes == 0);

        OUT.println("\n== /delete_vhost with the session ==");
        FakeExchange wrong = FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "blog.example.com").toString()).withCookie().withToken("wrong"));
        check("wrong CSRF token: 403", wrong.status == 403 && Files.exists(conf));
        check("missing CSRF token: 403", FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "blog.example.com").toString()).withCookie()).status == 403);
        check("body that is not JSON: 400", FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost", "vhostname=blog.example.com").withCookie().withToken(csrf)).status == 400);
        check("huge body: 413", FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost", "x".repeat(30000)).withCookie().withToken(csrf)).status == 413);
        check("a name that is not a string: 400, said, nothing moved (never made into one, rule r4)",
                refusedWith(FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost", "{\"vhost\": 1}").withCookie().withToken(csrf)), 400,
                        I18n.tr("server.vhost.domainRequired")) && Files.exists(conf));
        check("a list of records sent by the page does not count: the server decides (here: 404 for the name)",
                FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost", new JSONObject().put("vhost", "missing.example.com")
                        .put("record", new JSONArray().put("../zones")).toString()).withCookie().withToken(csrf)).status == 404);
        for (String no : new String[] { "..", "../..", "../../home", "blog.example.com/..", "missing.example.com" }) {
            check("vhost \"" + no + "\": 404", FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost",
                    new JSONObject().put("vhost", no).toString()).withCookie().withToken(csrf)).status == 404);
        }
        check("PUT method: 405 with Allow", "GET, POST".equals(FakeExchange.run(del, new FakeExchange("PUT", "/delete_vhost", "").withCookie()).responseHeaders.getFirst("Allow")));
        // One making or deletion of a name at a time (VirtualHost.busy, the review of 05/12/2026): a deletion while the name
        // is being made, or deleted by another request, is refused before anything moves; the name free after a deletion.
        // The name put where the making puts it: the two share the list.
        @SuppressWarnings("unchecked")
        java.util.Set<String> beingMade = (java.util.Set<String>) field(org.daemoxcp.web.system.SiteMaking.class, "making");
        beingMade.add("blog.example.com");
        FakeExchange whileBusy = FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "Blog.example.com").toString()).withCookie().withToken(csrf));
        beingMade.remove("blog.example.com");
        check("a site being made or deleted: 409, said, nothing moved (its name in any case)", whileBusy.status == 409
                && whileBusy.json().optString("error").equals(I18n.tr("server.vhost.busy")) && Files.exists(conf) && VirtualHost.busy.isEmpty());
        FakeExchange missingDel = FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "missing.example.com").toString()).withCookie().withToken(csrf));
        check("  a deletion that ends (here 404): the name free again", missingDel.status == 404 && VirtualHost.busy.isEmpty());
        FakeExchange host = new FakeExchange("GET", "/delete_vhost?vhostname=blog.example.com", null).withCookie();
        host.requestHeaders.set("Host", "evil.example.net");
        FakeExchange.run(del, host);
        check("wrong Host: closed without an answer", host.closed && host.status == -1);

        FakeExchange preview = FakeExchange.run(del, new FakeExchange("GET", "/delete_vhost?vhostname=blog.example.com", null).withCookie());
        check("preview: 200, the site's folder shown, no Cloudflare account",
                preview.status == 200 && preview.json().getBoolean("success")
                && preview.json().getString("folder").endsWith("/blog.example.com") && preview.json().getJSONObject("dns").getInt("account") == 0);
        check("preview: no-store, JSON", "no-store".equals(preview.responseHeaders.getFirst("Cache-Control"))
                && preview.responseHeaders.getFirst("Content-Type").startsWith("application/json"));
        check("the page's old GET is now only a preview",
                FakeExchange.run(del, new FakeExchange("GET", "/delete_vhost?vhostname=shop.example.com", null).withCookie()).status == 200
                && Files.exists(VirtualHost.vhosts.resolve("shop.example.com.conf")));

        // Root makes, changes and deletes once per administrator's request (SITES-OUT-OF-ROOT.md stage 6c): a work part
        // taken over, with one request in flight, cannot go on to every site. Each first call ends before anything moves.
        for (String[] once : new String[][] { { "/delete_vhost", "site_delete", "{\"vhost\": \"missing.example.com\"}", "404" },
                { "/insert_vhost", "site_make", "{\"domain\": \"new.example.org\", \"source\": \"other\"}", "400" },
                { "/modify_virtualhost", "site_update", "{\"domain\": \"missing.example.com\"}", "404" } }) {
            String token = WorkOps.open(once[0], true, "Admin", "once-" + once[1], FakeExchange.IP, "panel.example.net");
            try {
                JSONObject first = WorkOps.run(token, once[1], new JSONObject(once[2])), second = WorkOps.run(token, once[1], new JSONObject(once[2]));
                String other = WorkOps.open(once[0], true, "Admin", "once-" + once[1] + "-2", FakeExchange.IP, "panel.example.net");
                JSONObject third = WorkOps.run(other, once[1], new JSONObject(once[2]));
                WorkOps.close(other);
                check(once[1] + ": once per request, the second refused, another request served (" + first + "; " + second + "; " + third + ")",
                        String.valueOf(first.optInt("status")).equals(once[3]) && second.optString("refused").contains("already ran")
                                && String.valueOf(third.optInt("status")).equals(once[3]) && VirtualHost.busy.isEmpty());
            } finally {
                WorkOps.close(token);
            }
        }

        OUT.println("\n== /vhost_cf_sync: syncing the deletion with Cloudflare, site by site ==");
        VhostCloudflareSync sync = new VhostCloudflareSync();
        check("GET without a cookie: 401", FakeExchange.run(sync, new FakeExchange("GET", "/vhost_cf_sync", null)).status == 401);
        FakeExchange states = FakeExchange.run(sync, new FakeExchange("GET", "/vhost_cf_sync", null).withCookie());
        check("GET: on for all, it is the default", states.status == 200
                && states.json().getJSONObject("cloudflareSync").getBoolean("blog.example.com")
                && states.json().getJSONObject("cloudflareSync").getBoolean("shop.example.com"));
        check("POST without a token: 403", FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                new JSONObject().put("vhost", "blog.example.com").put("enabled", false).toString()).withCookie()).status == 403);
        check("POST for a name that does not exist: 404", FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                new JSONObject().put("vhost", "../../etc").put("enabled", false).toString()).withCookie().withToken(csrf)).status == 404);
        check("POST with \"enabled\" that is not true or false: 400", FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                new JSONObject().put("vhost", "blog.example.com").put("enabled", "no").toString()).withCookie().withToken(csrf)).status == 400);
        FakeExchange off = FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                new JSONObject().put("vhost", "blog.example.com").put("enabled", false).toString()).withCookie().withToken(csrf));
        // One CSRF token per session, for as long as it lives (r14): the page keeps the one it has, no answer gives it back
        // (until 06/12/2026 each did, PAGES-SHAPE.md section 17).
        check("POST: off for blog, no token in the answer", off.status == 200 && !off.json().optBoolean("enabled", true)
                && off.json().getBoolean("success") && !off.json().has("csrf_token"));
        check("POST for a name that does not exist: said in the pages' shape", refusedWith(FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                new JSONObject().put("vhost", "missing.example.com").put("enabled", false).toString()).withCookie().withToken(csrf)), 404, I18n.tr("server.vhost.notFound")));
        check("POST with a name that is not a string: 400, said", refusedWith(FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                "{\"vhost\": 1, \"enabled\": false}").withCookie().withToken(csrf)), 400, I18n.tr("server.vhost.domainRequired")));
        check("POST with the token in the body, as until 06/12/2026: 403", FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                new JSONObject().put("vhost", "blog.example.com").put("enabled", true).put("csrf_token", csrf).toString()).withCookie()).status == 403);
        // Root's answer "not saved" (the settings' table refused it, 6c): said as not saved with a 500, never a 200.
        WorkOps.transport = (route, b) -> new JSONObject().put("exists", true).put("saved", false);
        String own = WorkOps.open("/vhost_cf_sync", true, "Admin", "s-own", FakeExchange.IP, "127.0.0.1:2096");
        WorkOps.setCurrent(own);
        FakeExchange notSaved;
        try {
            notSaved = FakeExchange.run(sync, new FakeExchange("POST", "/vhost_cf_sync",
                    new JSONObject().put("vhost", "blog.example.com").put("enabled", false).toString()).withCookie().withToken(csrf));
        } finally {
            WorkOps.setCurrent(null);
            WorkOps.close(own);
            WorkOps.transport = FakeExchange.IN_PROCESS;
        }
        check("POST that root could not save: 500, said as not saved (" + notSaved.status + ")",
                refusedWith(notSaved, 500, I18n.tr("server.vhost.syncNotSaved")));
        states = FakeExchange.run(sync, new FakeExchange("GET", "/vhost_cf_sync", null).withCookie());
        check("GET: blog off, shop still on", !states.json().getJSONObject("cloudflareSync").getBoolean("blog.example.com")
                && states.json().getJSONObject("cloudflareSync").getBoolean("shop.example.com"));
        check("the deletion preview reads it from the server", !FakeExchange.run(del, new FakeExchange("GET", "/delete_vhost?vhostname=blog.example.com", null)
                .withCookie()).json().getBoolean("cloudflareSync"));
        FakeExchange putSync = FakeExchange.run(sync, new FakeExchange("PUT", "/vhost_cf_sync", "").withCookie());
        check("PUT method: 405 with Allow, said", refusedWith(putSync, 405, I18n.tr("server.common.methodNotAllowed"))
                && "GET, POST".equals(putSync.responseHeaders.getFirst("Allow")));

        // A deletion that fails changes nothing: the site's "sync with Cloudflare" setting stays as it was.
        nginx.refuse = true;
        FakeExchange refused = FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "blog.example.com").toString()).withCookie().withToken(csrf));
        nginx.refuse = false;
        check("a deletion nginx -t refuses: 409, said, the site there, its setting (sync off) kept", refused.status == 409 && !refused.json().optBoolean("success")
                && !refused.json().optString("error").isEmpty() && !refused.json().has("message")
                && Files.exists(conf) && Main.dbManager.setting(VirtualHost.SYNC_KEY + "blog.example.com", "absent").equals("0"));
        FakeExchange ok = FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "blog.example.com").toString()).withCookie().withToken(csrf));
        JSONObject r = ok.json();
        check("deletion: 200, success", ok.status == 200 && r.optBoolean("success"));
        check("configuration removed, site intact", !Files.exists(conf) && Files.exists(base.resolve("blog.example.com/public_html/index.php")));
        check("  its folder closed to everyone but root (VHOST-OVERHAUL.md stage 5), no user to remove, nothing said", "rwx------".equals(
                java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(base.resolve("blog.example.com"), java.nio.file.LinkOption.NOFOLLOW_LINKS)))
                && "root".equals(Files.getOwner(base.resolve("blog.example.com"), java.nio.file.LinkOption.NOFOLLOW_LINKS).getName())
                && r.optString("userNote").isEmpty() && r.optString("userRemoved").isEmpty());
        check("no CSRF token in the answer: the session's stays the same", !r.has("csrf_token") && csrf.equals(Main.sessionsManager.getCsrfToken(sid)));
        check("with sync off: Cloudflare not touched, and it says so", !r.optBoolean("cloudflareSync", true));
        check("the deleted site's setting goes away: a site created again starts with sync on",
                Main.dbManager.setting(VirtualHost.SYNC_KEY + "blog.example.com", "absent").equals("absent"));
        check("  and still valid for the next change (a site that is not there: 404, not 403)", FakeExchange.run(del, new FakeExchange("POST", "/delete_vhost",
                new JSONObject().put("vhost", "missing.example.com").toString()).withCookie().withToken(csrf)).status == 404);

        OUT.println("\n== /get_vhosts ==");
        ListVhosts get = new ListVhosts();
        check("without a cookie: 401", FakeExchange.run(get, new FakeExchange("GET", "/get_vhosts", null)).status == 401);
        FakeExchange list = FakeExchange.run(get, new FakeExchange("GET", "/get_vhosts", null).withCookie());
        check("with the session: 200, {success, sites}: the sites the panel has (" + list.text() + ")", list.status == 200 && list.json().getBoolean("success")
                && list.json().getJSONArray("sites").toList().equals(java.util.List.of("shop.example.com")) && list.json().length() == 2);
        FakeExchange postList = FakeExchange.run(get, new FakeExchange("POST", "/get_vhosts", "{}").withCookie());
        check("  another method: 405 with Allow GET, said", refusedWith(postList, 405, I18n.tr("server.common.methodNotAllowed"))
                && "GET".equals(postList.responseHeaders.getFirst("Allow")));
        check("  another method without a session: 401 (the session asked first)",
                FakeExchange.run(get, new FakeExchange("POST", "/get_vhosts", "{}")).status == 401);

        OUT.println("\n== /modify_virtualhost ==");
        UpdateVhost mod = new UpdateVhost();
        String pem = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----";
        String key = "-----BEGIN PRIVATE KEY-----\nMIIE\n-----END PRIVATE KEY-----";
        JSONObject body = new JSONObject().put("domain", "shop.example.com").put("certificate", pem).put("certificateKey", key).put("caCertificate", "").put("aliases", "");
        check("without a cookie: 401", FakeExchange.run(mod, new FakeExchange("POST", "/modify_virtualhost", body.toString())).status == 401);
        check("wrong token: 403", FakeExchange.run(mod, new FakeExchange("POST", "/modify_virtualhost", new JSONObject(body.toString()).toString()).withCookie().withToken("x")).status == 403);
        for (String no : new String[] { "../../etc/x", "missing.example.com", "shop.example.com/../../tmp" }) {
            check("domain \"" + no + "\": 404", FakeExchange.run(mod, new FakeExchange("POST", "/modify_virtualhost",
                    new JSONObject(body.toString()).put("domain", no).toString()).withCookie().withToken(csrf)).status == 404);
        }
        check("certificate not PEM: 400", FakeExchange.run(mod, new FakeExchange("POST", "/modify_virtualhost",
                new JSONObject(body.toString()).put("certificate", "File not found").toString()).withCookie().withToken(csrf)).status == 400);
        check("key not PEM: 400", FakeExchange.run(mod, new FakeExchange("POST", "/modify_virtualhost",
                new JSONObject(body.toString()).put("certificateKey", "hello").toString()).withCookie().withToken(csrf)).status == 400);
        check("missing fields: 400, not an exception", FakeExchange.run(mod, new FakeExchange("POST", "/modify_virtualhost",
                new JSONObject().put("domain", "shop.example.com").toString()).withCookie().withToken(csrf)).status == 400);
        check("GET: 405", FakeExchange.run(mod, new FakeExchange("GET", "/modify_virtualhost", null).withCookie()).status == 405);
        FakeExchange hugeUpdate = FakeExchange.run(mod, new FakeExchange("POST", "/modify_virtualhost",
                new JSONObject(body.toString()).put("x", "a".repeat(100_001)).toString()).withCookie().withToken(csrf));
        check("a body over 100,000 bytes: 413, said as too large, never read whole (" + hugeUpdate.status + ")", hugeUpdate.status == 413
                && hugeUpdate.text().contains(I18n.tr("server.common.tooLarge")));
        for (String unread : new String[] { new JSONObject(body.toString()).put("x", "a".repeat(100_001)).toString(), "not json" }) {
            FakeExchange first = FakeExchange.run(mod, new FakeExchange("POST", "/modify_virtualhost", unread).withCookie());
            check("a change without the token, its body " + (unread.length() > 100 ? "over the bound" : "not JSON")
                    + ": 403, the token asked first, the body never read (" + first.status + ")", first.status == 403);
        }

        OUT.println("\n== /modify_virtualhost: a new alias on a site Let's Encrypt renews (VHOST-OVERHAUL.md stage 5) ==");
        // Its certificate (for its name only, as Let's Encrypt gave it), sent back by the form as it is, with a new alias:
        // until stage 5 refused ("does not cover the alias"), so a Let's Encrypt site could never get one.
        Path shopSsl = Files.createDirectories(base.resolve("shop.example.com/ssl"));
        selfSigned(shopSsl, "shop.example.com");
        String shopCrt = Files.readString(shopSsl.resolve("shop.example.com.crt")), shopKey = Files.readString(shopSsl.resolve("shop.example.com.key"));
        String shopConf = Files.readString(VirtualHost.vhosts.resolve("shop.example.com.conf"));
        SiteAcme.save("shop.example.com", new SiteAcme.State(true, "2026-12-05T00:00:00Z", true, null, false));
        java.util.function.Function<JSONObject, FakeExchange> modify = b -> {
            try {
                return FakeExchange.run(mod, new FakeExchange("POST", "/modify_virtualhost", b.toString()).withCookie().withToken(insertCsrf));
            } catch (Exception e) { throw new RuntimeException(e); }
        };
        JSONObject newAlias = new JSONObject().put("domain", "shop.example.com").put("certificate", shopCrt).put("certificateKey", shopKey)
                .put("caCertificate", "File not found").put("aliases", "www");
        AcmeSh.program = base.resolve("no-acme.sh");
        FakeExchange noAcme2 = modify.apply(new JSONObject(newAlias.toString()));
        check("its certificate sent back with a new alias: Let's Encrypt asked for the names; without acme.sh, 409, said",
                noAcme2.status == 409 && noAcme2.json().optString("error").equals(I18n.tr("server.acme.notInstalled")));
        AcmeSh.program = acmeProgram;
        java.lang.reflect.Field running = SiteAcme.class.getDeclaredField("running");
        running.setAccessible(true);
        running.set(null, "other.example.org");
        FakeExchange busy2 = modify.apply(new JSONObject(newAlias.toString()));
        running.set(null, null);
        check("  another order running: 409, said with the other site", busy2.status == 409
                && busy2.json().optString("error").equals(I18n.tr("server.acme.busy", java.util.Map.of("site", "other.example.org"))));
        check("  either way the site as it was: its file, its certificate", Files.readString(VirtualHost.vhosts.resolve("shop.example.com.conf")).equals(shopConf)
                && Files.readString(shopSsl.resolve("shop.example.com.crt")).equals(shopCrt));
        Path otherSsl = Files.createDirectories(base.resolve("other-cert"));
        selfSigned(otherSsl, "shop.example.com");
        FakeExchange pastedOther = modify.apply(new JSONObject(newAlias.toString()).put("certificate", Files.readString(otherSsl.resolve("shop.example.com.crt")))
                .put("certificateKey", Files.readString(otherSsl.resolve("shop.example.com.key"))));
        check("another certificate pasted that does not cover the alias: 400, the certificate does not fit (no order)",
                pastedOther.status == 400 && pastedOther.json().optString("error").startsWith(I18n.tr("server.vhost.certNotFit", java.util.Map.of("why", "WHY")).split("WHY")[0]));
        FakeExchange badAlias = modify.apply(new JSONObject(newAlias.toString()).put("aliases", "www -bad"));
        check("an alias that is not a name: 400, said with it, nothing ordered nor written (" + badAlias.text() + ")", badAlias.status == 400
                && badAlias.json().optString("error").equals(I18n.tr("server.vhost.aliasInvalid", java.util.Map.of("alias", "-bad")))
                && Files.readString(VirtualHost.vhosts.resolve("shop.example.com.conf")).equals(shopConf));
        // Its certificate did not cover the site's aliases already before this change (here an alias of before, not in
        // it): no order for the new names, the certificate does not fit, as for any site.
        String keepShop = SiteConfig.store.get(SiteConfig.KEY + "shop.example.com");
        SiteConfig.store.set(SiteConfig.KEY + "shop.example.com", new SiteConfig.Settings("old.shop.example.com", 0, "production", null).json().toString());
        AcmeSh.program = base.resolve("no-acme.sh");
        FakeExchange notBefore = modify.apply(new JSONObject(newAlias.toString()).put("aliases", "old www"));
        AcmeSh.program = acmeProgram;
        SiteConfig.store.set(SiteConfig.KEY + "shop.example.com", keepShop == null ? "" : keepShop);
        check("its certificate did not fit the site's aliases before either: 400, the certificate does not fit, no order (" + notBefore.text() + ")",
                notBefore.status == 400 && notBefore.json().optString("error").startsWith(I18n.tr("server.vhost.certNotFit", java.util.Map.of("why", "WHY")).split("WHY")[0])
                        && Files.readString(VirtualHost.vhosts.resolve("shop.example.com.conf")).equals(shopConf));
        SiteAcme.stop("shop.example.com");
        FakeExchange notLe = modify.apply(new JSONObject(newAlias.toString()));
        check("a site Let's Encrypt does not renew: its certificate must cover the alias, 400 as before", notLe.status == 400
                && notLe.json().optString("error").startsWith(I18n.tr("server.vhost.certNotFit", java.util.Map.of("why", "WHY")).split("WHY")[0])
                && Files.readString(VirtualHost.vhosts.resolve("shop.example.com.conf")).equals(shopConf));
        SiteAcme.save("shop.example.com", null);

        OUT.println("\n== /api/vhost_https?all=1: the Sites list's HTTPS column ==");
        org.daemoxcp.web.handlers.vhost.VhostHttpsApi https = new org.daemoxcp.web.handlers.vhost.VhostHttpsApi();
        FakeExchange allHttps = FakeExchange.run(https, new FakeExchange("GET", "/api/vhost_https?all=1", null).withCookie());
        check("every site with its HSTS preload, off unless asked: " + allHttps.text(), allHttps.status == 200
                && allHttps.json().getJSONObject("sites").keySet().equals(new java.util.HashSet<>(VirtualHost.inventory()))
                && !allHttps.json().getJSONObject("sites").getJSONObject("shop.example.com").getBoolean("hstsPreload"));
        SiteConfig.store.set(SiteConfig.KEY + "shop.example.com", new SiteConfig.Settings("", 0, "production", null,
                new SiteConfig.Headers(true, true, true, true)).json().toString());
        check("  asked for a site: on for it", FakeExchange.run(https, new FakeExchange("GET", "/api/vhost_https?all=1", null).withCookie())
                .json().getJSONObject("sites").getJSONObject("shop.example.com").getBoolean("hstsPreload"));
        check("  without a session: 401", FakeExchange.run(https, new FakeExchange("GET", "/api/vhost_https?all=1", null)).status == 401);

        OUT.println("\n== /mod_vhost (edit page) ==");
        EditVhostPage page = new EditVhostPage();
        for (String no : new String[] { "%3Cscript%3Ealert(1)%3C%2Fscript%3E", "..%2F..%2Fetc", "missing.example.com", "" }) {
            FakeExchange s = FakeExchange.run(page, new FakeExchange("GET", "/mod_vhost?vhostname=" + no, null).withCookie());
            check("vhostname \"" + no + "\": redirects to the list", s.status == 302 && "/virtualhosts".equals(s.responseHeaders.getFirst("Location")) && !s.text().contains("script"));
        }
        FakeExchange noParameter = FakeExchange.run(page, new FakeExchange("GET", "/mod_vhost", null).withCookie());
        check("without the parameter: redirects to the list (before: an exception)", noParameter.status == 302);
        // The page of a site that exists: from its file in the jar (CLASS-SPLIT.md stage 2, no admin_pages/), with the
        // site's name in the HTML; it carries the private key, so never kept by the browser, and under the strict policy.
        FakeExchange shop = FakeExchange.run(page, new FakeExchange("GET", "/mod_vhost?vhostname=shop.example.com", null).withCookie());
        String html = shop.text();
        check("an existing site: its page (" + shop.status + "), its name in it, nothing to run or to style written in it", shop.status == 200
                && html.contains("value=\"shop.example.com\"") && !html.contains("{vhost}")
                && !java.util.regex.Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>|<[^>]*\\s(on[a-z]+|style)\\s*=").matcher(html).find());
        check("  served with the strict policy, never kept, with its charset",
                org.daemoxcp.web.webserver.Responses.STRICT_CSP.equals(shop.responseHeaders.getFirst("Content-Security-Policy"))
                        && "no-store".equals(shop.responseHeaders.getFirst("Cache-Control"))
                        && "text/html; charset=UTF-8".equals(shop.responseHeaders.getFirst("Content-Type")));
        check("  with the headers every page has: HSTS, nosniff, no framing, the referrer policy (it had only the policy)",
                shop.responseHeaders.getFirst("Strict-Transport-Security") != null
                        && "nosniff".equals(shop.responseHeaders.getFirst("X-Content-Type-Options"))
                        && "DENY".equals(shop.responseHeaders.getFirst("X-Frame-Options"))
                        && "strict-origin-when-cross-origin".equals(shop.responseHeaders.getFirst("Referrer-Policy")));

        OUT.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed > 0 ? 1 : 0);
    }
}
