package org.daemoxcp.web.webserver;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The closed list the root part checks before any handler (RootGate, stage 4 of PRIVILEGE-SEPARATION.md, 27/11/2026):
 * every root route with its methods, the shape of every value, the strict shape of what reaches a command, a path or a
 * configuration of root's. The requests the pages really send must pass (read from every handler and page), the rest not.
 *
 *   (D=$(mktemp -d) && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.webserver.RootGateTest)
 */
public class RootGateTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String CSRF = "Csrf-of-the-session-0123456789";

    static final String TOKEN = "Tk".repeat(40) + "0123456789";

    static RootChannel.Request req(String route, String method, String query, JSONObject body) {
        return new RootChannel.Request(route, method, route, query, Map.of("User-agent", "Mozilla/5.0"), "203.0.113.10", "en", TOKEN,
                body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8));
    }

    static String post(String route, JSONObject body) {
        return RootGate.check(req(route, "POST", null, body));
    }

    static String get(String route, String query) {
        return RootGate.check(req(route, "GET", query, null));
    }

    static final String CERT = "-----BEGIN CERTIFICATE-----\nMIIBszCCAVmgAwIBAgIUQ0FGRQ==\nAbCd+/=\n-----END CERTIFICATE-----\n";
    static final String KEY = "-----BEGIN PRIVATE KEY-----\nMIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQ==\n-----END PRIVATE KEY-----\n";

    public static void main(String[] args) {
        System.out.println("== 1. Every root route, and only those ==");
        Set<String> root = new TreeSet<>();
        for (Routes.Route r : Routes.all()) if (!SSLWebServer.WEB_PART_ROUTES.contains(r.path())) root.add(r.path());
        Set<String> listed = new TreeSet<>(RootGate.METHODS.keySet());
        Set<String> missing = new TreeSet<>(root); missing.removeAll(listed);
        Set<String> extra = new TreeSet<>(listed); extra.removeAll(root);
        check("the list has every route the root part serves (" + root.size() + "), and no other (missing " + missing + ", extra " + extra + ")",
                missing.isEmpty() && extra.isEmpty() && root.size() >= 45);
        check("a route that is not on it: refused", get("/nothing", "") != null);
        check("a method the route does not use: refused (GET on a POST route, POST on a GET route, HEAD, DELETE)",
                get("/system_api", "") != null && post("/stats", new JSONObject()) != null
                        && RootGate.check(req("/get_vhosts", "HEAD", null, null)) != null && RootGate.check(req("/cron_api", "DELETE", null, null)) != null);

        System.out.println("\n== 2. What the pages send passes ==");
        String phpIni = ("[PHP]\r\nengine = On\r\n\tmemory_limit = 256M ; tab and CRLF\r\n").repeat(2500);
        check("php.ini of " + phpIni.length() / 1024 + " KB, with tabs and Windows line ends", post("/php_config_api",
                new JSONObject().put("action", "save_ini").put("content", phpIni).put("csrf_token", CSRF)) == null);
        check("the quick parameters: php.ini's directives as keys, with dots", post("/php_config_api", new JSONObject().put("action", "save_params")
                .put("params", new JSONObject().put("opcache.enable", "1").put("opcache.jit", "tracing").put("memory_limit", "256M"))) == null);
        String odd = "line\fform feed\u001b[0m escape\u001a sub\u007f del\n";
        check("a site's file with control characters, 2 MB, and a name with one", post("/files_api", new JSONObject().put("action", "save")
                .put("site", "site1.example.net").put("path", "dir/a file\u0007.txt").put("content", odd + "x".repeat(2 * 1024 * 1024))) == null
                && post("/files_api", new JSONObject().put("action", "rename").put("site", "site1.example.net").put("path", "a\u0001b")
                .put("newName", "new\u0002name")) == null);
        check("the file manager's list, the path with a slash and a space", get("/files_api", "action=list&site=site1.example.net&path=a%2Fb%20c") == null);
        check("the database's deletion with its passkey (nested objects)", post("/delete_mysql_user", new JSONObject().put("action", "delete")
                .put("database", "shop_db").put("username", "shop_user").put("typed", "shop_db").put("token", "a".repeat(64)).put("copy", true)
                .put("passkeyRequest", "req-1").put("passkeyCredential", new JSONObject().put("type", "public-key").put("id", "AbC-_d").put("rawId", "AbC-_d")
                        .put("clientExtensionResults", new JSONObject()).put("response", new JSONObject().put("clientDataJSON", "eyJ0-_")
                                .put("authenticatorData", "SZYN").put("signature", "MEUC").put("userHandle", "dXNl")))) == null);
        check("  its assertion's texts are base64url: anything else refused", post("/delete_mysql_user", new JSONObject()
                .put("passkeyCredential", new JSONObject().put("response", new JSONObject().put("signature", "a b")))) != null
                && post("/delete_mysql_user", new JSONObject().put("passkeyCredential", new JSONObject().put("id", "x;y"))) != null
                && post("/delete_mysql_user", new JSONObject().put("passkeyCredential", new JSONObject().put("ids", new JSONArray().put("a")))) != null);
        check("a connector: a password with any character, table lists, a time zone with / and +", post("/kafka_api", new JSONObject()
                .put("action", "stream_start").put("streamAction", "createConnector").put("params", new JSONObject().put("name", "shop_cdc")
                        .put("dbHost", "localhost").put("dbPort", 3306).put("dbUser", "cdc_shop").put("dbPassword", "p@ss$w0rd!'\"<>{};")
                        .put("dbName", "shop").put("topicPrefix", "shop.cdc").put("tableIncludeList", "shop.orders,shop.items")
                        .put("connectionTimeZone", "Etc/GMT+1").put("includeSchemaChanges", true))) == null);
        check("a cron job: a shell command by design", post("/cron_api", new JSONObject().put("action", "save").put("user", "www")
                .put("version", "0".repeat(64)).put("job", new JSONObject().put("when", "*/5 * * * *")
                        .put("command", "cd /home/x && php artisan schedule:run >> /dev/null 2>&1").put("description", "Laravel"))) == null);
        check("a new site: certificate chain, key, no CA, aliases", post("/insert_vhost", new JSONObject().put("domain", "shop.example.net")
                .put("aliases", "www.shop.example.net, shop2.example.net").put("certificate", CERT + CERT).put("certificateKey", KEY)
                .put("caCertificate", "").put("cfAutoDns", true).put("cfAccountId", 1).put("cfCustomContent", "203.0.113.10")) == null);
        check("  a new site with Let's Encrypt and a PHP; what the form offers; the making followed by its id (VHOST-OVERHAUL.md stage 5)",
                post("/insert_vhost", new JSONObject().put("domain", "shop.example.net").put("aliases", "www").put("source", "letsencrypt")
                        .put("phpChoice", "8.5")) == null && post("/insert_vhost", new JSONObject().put("domain", "shop.example.net")
                        .put("source", "certificate").put("certificate", CERT).put("parentKeyFrom", "example.net").put("phpChoice", "default")) == null
                        && get("/insert_vhost", "form=1") == null && get("/insert_vhost", "jobId=site-make-1796485022633-1") == null);
        // (The gate tests a value's shape without the spaces at its edges, for every field: "letsencrypt " passes here and
        // CreateVhost refuses it, VhostRoutesTest.)
        check("  a source that is neither, a making's id with a path: refused at root's door",
                post("/insert_vhost", new JSONObject().put("domain", "shop.example.net").put("source", "acme")) != null
                        && post("/insert_vhost", new JSONObject().put("domain", "shop.example.net").put("source", "letsencryptx")) != null
                        && get("/insert_vhost", "jobId=../site-make-1") != null);
        check("  a site's change with the CA the page fills in when it is missing (\"File not found\")", post("/modify_virtualhost",
                new JSONObject().put("domain", "shop.example.net").put("aliases", "").put("certificate", CERT).put("certificateKey", KEY)
                        .put("caCertificate", "File not found")) == null);
        check("\"Update everything\" (a step's signature, a deferred one empty, a jail), a branch's change: their signatures",
                post("/system_api", new JSONObject().put("action", "update_everything").put("confirm", "UPDATE")
                        .put("steps", new org.json.JSONArray().put(new JSONObject().put("kind", "plain").put("signature", "0123456789abcdef"))
                                .put(new JSONObject().put("kind", "package").put("package", "nginx").put("signature", ""))
                                .put(new JSONObject().put("kind", "jail").put("phpVersion", "8.4")))
                        .put("approved", new org.json.JSONArray().put(new JSONObject().put("name", "nginx").put("to", "1.30.5")))) == null
                && post("/system_api", new JSONObject().put("action", "branch_change").put("to", "latest").put("confirm", "latest")
                .put("fingerprint", "fedcba9876543210")) == null);
        check("a jump of FreeBSD's version, and going on after it with no target", post("/system_api", new JSONObject().put("action", "os_prepare")
                .put("target", "15.1").put("confirm", "PREPARE")) == null
                && post("/system_api", new JSONObject().put("action", "jump_continue").put("target", "").put("confirm", "CONTINUE")) == null);
        check("the report's SMTP settings: a login with @, a password with anything", post("/system_api", new JSONObject().put("action", "report_save")
                .put("host", "smtp.example.net").put("port", "587").put("user", "panel@example.net").put("password", "a b'c\"d$e")
                .put("recipient", "admin@example.net").put("hour", "7")) == null);
        check("the files that come back from their lists: a backup, an export, a my.cnf copy, a cron version, a PHP backup",
                get("/api/website_backups/download", "file=site1_example_net_20261127_103051.zip") == null
                        && post("/mysql_config_api", new JSONObject().put("action", "restore_backup").put("filename", "my.cnf.20261124_163837.bak")) == null
                        && get("/cron_api", "action=version&user=root&file=20261002T000000000Z.txt") == null
                        && post("/php_config_api", new JSONObject().put("action", "restore_backup").put("backup_file", "php.ini.backup.1795700000000")
                        .put("file_type", "ini")) == null);
        check("MySQL's TLS: new certificates of the panel's CA made", post("/kafka_api", new JSONObject().put("action", "mysql_ssl_generate_selfsigned")) == null);
        check("  a client certificate revoked: a saved one by its row",
                post("/kafka_api", new JSONObject().put("action", "mysql_ssl_revoke_client_cert").put("certId", "123456789")) == null);
        check("a PHP version's jail: made, removed, its job followed", post("/php_config_api", new JSONObject().put("action", "jail_install").put("phpVersion", "8.5")) == null
                && post("/php_config_api", new JSONObject().put("action", "jail_remove").put("phpVersion", "8.10")) == null
                && post("/php_config_api", new JSONObject().put("action", "jail_job_status").put("jobId", "php-jail-1796048490539")) == null);
        check("a site's PHP version: the default, a version, the host's; its state by query", post("/api/vhost_users", new JSONObject().put("action", "php_version")
                .put("vhost", "site1.example.net").put("phpChoice", "default")) == null && post("/api/vhost_users", new JSONObject().put("action", "php_version")
                .put("vhost", "site1.example.net").put("phpChoice", "8.5")) == null && post("/api/vhost_users", new JSONObject().put("action", "php_version")
                .put("vhost", "site1.example.net").put("phpChoice", "host")) == null && get("/api/vhost_users", "action=php&site=site1.example.net") == null);
        check("a site's certificate: its state, the Sites list's, an order, its job followed by its id, renewals stopped, acme.sh's package",
                get("/api/vhost_certificate", "domain=site1.example.net") == null && get("/api/vhost_certificate", "all=1") == null
                        && post("/api/vhost_certificate", new JSONObject().put("action", "issue").put("domain", "site1.example.net")) == null
                        && get("/api/vhost_certificate", "jobId=acme-1796485022633") == null && get("/api/vhost_certificate", "jobId=acme-install-1796484877893") == null
                        && post("/api/vhost_certificate", new JSONObject().put("action", "stop").put("domain", "site1.example.net")) == null
                        && post("/api/vhost_certificate", new JSONObject().put("action", "install_acme")) == null);
        check("the FTP users: read, a job followed, the server on with its kind and name, a user added, changed, removed (24/12/2026)",
                get("/api/ftp", "") == null && get("/api/ftp", "jobId=ftp-on-1796485022633") == null
                        && post("/api/ftp", new JSONObject().put("action", "turn_on").put("kind", "acme").put("name", "ftp.example.net").put("publish", true)
                                .put("passive", "")) == null
                        && post("/api/ftp", new JSONObject().put("action", "add_user").put("domain", "site1.example.net").put("name", "designer")
                                .put("folder", "shop/images").put("addresses", new JSONArray().put(new JSONObject().put("address", "2001:db8:1::/64").put("label", "home")))) == null
                        && post("/api/ftp", new JSONObject().put("action", "change_user").put("domain", "site1.example.net").put("name", "designer").put("on", false)) == null
                        && post("/api/ftp", new JSONObject().put("action", "remove_user").put("domain", "../x").put("name", "designer")) != null);
        check("  a job's id under the name of a 64-hex token (job): refused", get("/api/vhost_certificate", "job=acme-1796485022633") != null);
        check("a body that is no body (the POSTs that read none)", RootGate.check(req("/api/fix_all_ssl_permissions", "POST", null, null)) == null);

        // The Updates page's button (PanelUpdate): the release in a field of its own, with the program's shape of a version.
        // The live round of 18/12/2026 found it sent as "version", which is a file's fingerprint here, and refused.
        check("the panel's update: the release to install passes, with a pre-release too", post("/system_api", new JSONObject()
                .put("action", "panel_update_start").put("release", "0.9.1").put("confirm", "INSTALL")) == null
                && post("/system_api", new JSONObject().put("action", "panel_update_start").put("release", "1.0.0-rc.2")) == null);
        check("  a release that is not one: refused before root", post("/system_api", new JSONObject().put("action", "panel_update_start")
                .put("release", "1.0.3<b>")) != null && post("/system_api", new JSONObject().put("release", "1.0")) != null
                && post("/system_api", new JSONObject().put("release", "../1.0.0")) != null);
        boolean same = true;
        for (String v : new String[] {"0.9.1", "10.20.30", "1.0.0-rc.2", "1.0.0-a.b.c.d.e", "1.0.0-a.b.c.d.e.f", "1.0", "1.0.0-", "v1.0.0",
                "1.0.0 ", "123456.0.0", "1.0.0-" + "x".repeat(19)})
            same &= (post("/system_api", new JSONObject().put("release", v)) == null) == org.daemoxcp.web.system.PanelUpdate.VERSION.matcher(v.trim()).matches();
        check("  the gate's shape is the program's (PanelUpdate.VERSION), sample by sample", same);

        System.out.println("\n== 3. The general shape ==");
        check("a field name with a dash, a space, a $ or a slash: refused", post("/system_api", new JSONObject().put("a-b", "x")) != null
                && post("/system_api", new JSONObject().put("a b", "x")) != null && post("/system_api", new JSONObject().put("a$", "x")) != null
                && get("/stats", "a%2Fb=1") != null);
        check("a control character in an ordinary field: refused", post("/system_api", new JSONObject().put("action", "report_save")
                .put("senderName", "a\u0001b")) != null && get("/stats", "x=a%01b") != null);
        check("  a NUL even in a site's file: refused", post("/files_api", new JSONObject().put("action", "save").put("content", "a\0b")) != null);
        check("a value over 1 MB outside the file manager: refused", post("/php_config_api", new JSONObject().put("action", "save_ini")
                .put("content", "x".repeat(RootGate.MAX_STRING + 1))) != null);
        JSONObject deep = new JSONObject().put("x", 1);
        for (int i = 0; i < 6; i++) deep = new JSONObject().put("a", deep);
        JSONArray many = new JSONArray();
        for (int i = 0; i <= RootGate.MAX_ITEMS; i++) many.put(i);
        check("too deep, too many items: refused", post("/kafka_api", deep) != null && post("/mysql_config_api", new JSONObject().put("ids", many)) != null);
        check("a query not well encoded, a body that is not JSON with control characters: refused", get("/stats", "a=%zz") != null
                && RootGate.check(new RootChannel.Request("/system_api", "POST", "/system_api", null, Map.of(), "203.0.113.10", "en", TOKEN,
                "a=\u0001".getBytes(StandardCharsets.UTF_8))) != null);

        System.out.println("\n== 4. The strict shapes ==");
        Object[][] bad = {
                {"/delete_vhost", "vhost", "../x"}, {"/files_api", "site", "a;b"}, {"/vhost_parent_certs", "domain", "-x.example.net"},
                {"/api/vhost_caching", "domain", "../vhosts/x"}, {"/system_api", "package", "-f"}, {"/api/sql/export/start", "database", "a b"},
                {"/api/truncate_database", "database", "x;drop"}, {"/kafka_api", "username", "-x"}, {"/kafka_api", "dbHost", "a b"},
                {"/kafka_api", "port", "3306x"}, {"/system_api", "backupId", "1;rm"}, {"/system_api", "signature", "zz"},
                {"/system_api", "target", "15.1;id"}, {"/kafka_api", "topic", "a b"}, {"/kafka_api", "connector", "a/b"},
                {"/kafka_api", "sessionId", "x/../../../etc/passwd"}, {"/cron_api", "version", "abc"}, {"/kafka_sse", "job", "x"},
                {"/api/sql/import/status", "jobId", "a b"}, {"/kafka_api", "dir", "/etc"}, {"/api/website_backups/download", "file", "../x.zip"},
                {"/api/website_backups/delete", "filename", "a/b.zip"}, {"/php_config_api", "backup_file", "..php.ini"},
                {"/kafka_api", "caCert", "-----BEGIN CERTIFICATE-----\n$(id)\n-----END CERTIFICATE-----"},
                {"/kafka_api", "serverKey", "not a key"}, {"/insert_vhost", "certificate", "-----BEGIN CERTIFICATE-----\nAAAA\n"},
                {"/modify_virtualhost", "caCertificate", "-----BEGIN CERTIFICATE-----\nAA AA\n-----END CERTIFICATE-----"},
                {"/kafka_api", "certId", "1 OR 1=1"}, {"/kafka_api", "certId", "1234567890"},
                {"/php_config_api", "phpVersion", "../8.5"}, {"/php_config_api", "phpVersion", "8.5;id"},
                {"/php_config_api", "phpVersion", "85"}, {"/api/vhost_users", "phpChoice", "8.5;id"}, {"/api/vhost_users", "phpChoice", "../8.5"},
                {"/api/vhost_users", "phpChoice", "defaults"}};
        int refused = 0;
        StringBuilder passed = new StringBuilder();
        for (Object[] b : bad) {
            String route = (String) b[0];
            // Each with a method of its route, so that the refusal is the shape's and not the method's.
            String why = RootGate.METHODS.get(route).contains("POST") ? post(route, new JSONObject().put((String) b[1], b[2]))
                    : get(route, b[1] + "=" + java.net.URLEncoder.encode((String) b[2], StandardCharsets.UTF_8));
            if (why != null && why.contains("does not have its shape")) refused++;
            else passed.append(b[1]).append(' ');
        }
        check("each of " + bad.length + " values without its shape: refused (" + passed + ")", refused == bad.length);
        check("  in the query too: ?site=../x, ?file=../x", get("/files_api", "site=..%2Fx") != null && get("/api/sql/export/download", "file=..%2Fx") != null);
        check("  never the value in the reason (only the field's name)", !post("/system_api", new JSONObject().put("target", "15.1;id")).contains(";id"));

        System.out.println("\n== 5. A PEM block ==");
        check("certificates and keys, a chain, the text exporters leave outside the blocks", RootGate.pem(CERT) && RootGate.pem(KEY)
                && RootGate.pem(CERT + CERT) && RootGate.pem("Bag Attributes\n    localKeyID: 01 02\n" + CERT)
                && RootGate.pem("-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----"));
        check("a block not closed, one inside another, a line with a space or a shell character, no block: refused",
                !RootGate.pem("-----BEGIN CERTIFICATE-----\nAAAA\n") && !RootGate.pem(CERT.replace("-----END CERTIFICATE-----", "") + CERT)
                        && !RootGate.pem("-----BEGIN CERTIFICATE-----\nAA AA\n-----END CERTIFICATE-----")
                        && !RootGate.pem("-----BEGIN CERTIFICATE-----\n$(id)\n-----END CERTIFICATE-----") && !RootGate.pem("hello") && !RootGate.pem(""));

        System.out.println("\n== 6. The sign-in, the account and the administrators (the root part's since stage 6) ==");
        JSONObject assertion = new JSONObject().put("type", "public-key").put("id", "AbC-_d").put("rawId", "AbC-_d")
                .put("clientExtensionResults", new JSONObject()).put("response", new JSONObject().put("clientDataJSON", "eyJ0-_")
                        .put("authenticatorData", "SZYN").put("signature", "MEUCIQ-_").put("userHandle", "dXNl"));
        JSONObject attestation = new JSONObject().put("type", "public-key").put("id", "AbC-_d").put("rawId", "AbC-_d")
                .put("clientExtensionResults", new JSONObject()).put("response", new JSONObject().put("clientDataJSON", "eyJ0-_")
                        .put("attestationObject", "o2NmbXRk"));
        check("the passkey's sign-in, a new passkey and a confirmation, as the pages send them (a signature inside)",
                post("/api/passkeys/authenticate-options", new JSONObject().put("csrf_token", CSRF)) == null
                        && post("/api/passkeys/authenticate", new JSONObject().put("request", "req-1").put("credential", assertion).put("csrf_token", CSRF)) == null
                        && post("/api/passkeys/register", new JSONObject().put("request", "req-2").put("credential", attestation).put("name", "My laptop")
                        .put("csrf_token", CSRF)) == null
                        && post("/api/stepup", new JSONObject().put("action", "passkey_verify").put("request", "req-3").put("credential", assertion)
                        .put("csrf_token", CSRF)) == null);
        check("  a passkey's answer with a space, a quote or a list inside: refused",
                post("/api/passkeys/authenticate", new JSONObject().put("credential", new JSONObject().put("id", "a b"))) != null
                        && post("/api/passkeys/authenticate", new JSONObject().put("credential", new JSONObject().put("response",
                        new JSONObject().put("signature", "x'y")))) != null
                        && post("/api/passkeys/register", new JSONObject().put("credential", new JSONObject().put("transports", new JSONArray().put("usb")))) != null);
        check("the codes, the language, the theme, the logout", post("/api/login/code/request", new JSONObject().put("email", "admin@example.net")
                .put("csrf_token", CSRF)) == null && post("/api/login/code/verify", new JSONObject().put("email", "admin@example.net").put("code", "123456")
                .put("csrf_token", CSRF)) == null && post("/api/login/console/verify", new JSONObject().put("code", "1234 5678").put("csrf_token", CSRF)) == null
                && post("/api/language", new JSONObject().put("language", "en").put("csrf_token", CSRF)) == null
                && post("/api/theme", new JSONObject().put("theme", "dark")) == null && get("/api/theme", null) == null
                && post("/logout", new JSONObject().put("csrf_token", CSRF)) == null && get("/api/account", null) == null);
        // Rule r4's profile username (PAGES-SHAPE.md section 16): a letter first, then letters, digits, _ and -.
        check("an administrator's name in /api/admins: its profile's, a letter first, a leading - refused (" + post("/api/admins",
                new JSONObject().put("action", "create").put("username", "-admin")) + ")",
                post("/api/admins", new JSONObject().put("action", "create").put("username", "-admin").put("email", "a@example.net").put("role", "viewer")) != null
                        && post("/api/admins", new JSONObject().put("action", "create").put("username", "Nina_2").put("role", "viewer")) == null
                        && post("/api/admins", new JSONObject().put("action", "create").put("username", "Nina-2").put("role", "viewer")) == null);
        check("  a name with a dot, a quote or a space there: refused (" + post("/api/admins", new JSONObject().put("username", "a.b")) + ")",
                post("/api/admins", new JSONObject().put("username", "a.b")) != null && post("/api/admins", new JSONObject().put("username", "a'b")) != null
                        && post("/api/admins", new JSONObject().put("username", "a b")) != null);
        check("  elsewhere username is still a MySQL user's: no leading -", post("/kafka_api", new JSONObject().put("username", "-admin")) != null);

        System.out.println("\n== 7. The handlers repeat the shapes they use ==");
        check("FreeBSD's target version: N.N only, never empty, an option, a command or a line end",
                org.daemoxcp.web.system.FreebsdRelease.validTarget("15.1") && org.daemoxcp.web.system.FreebsdRelease.validTarget("16.0")
                        && !org.daemoxcp.web.system.FreebsdRelease.validTarget("") && !org.daemoxcp.web.system.FreebsdRelease.validTarget(null)
                        && !org.daemoxcp.web.system.FreebsdRelease.validTarget("-r") && !org.daemoxcp.web.system.FreebsdRelease.validTarget("15.1;id")
                        && !org.daemoxcp.web.system.FreebsdRelease.validTarget("15.1\n") && !org.daemoxcp.web.system.FreebsdRelease.validTarget("15.1-RELEASE"));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
