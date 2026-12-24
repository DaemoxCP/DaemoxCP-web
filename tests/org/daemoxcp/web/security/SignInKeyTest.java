package org.daemoxcp.web.security;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.WebConfig;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

/**
 * Stage 1b-i of PRIVILEGE-SEPARATION.md (27/11/2026), in one process, in a temporary folder:
 *
 * <ol>
 *   <li>The sign-in's key: its own prefix, a key different from the data key; the values of before still read.</li>
 *   <li>The re-encryption at start: the administrators' e-mails and an e-mail change waiting for its code, from the
 *       data key to the sign-in's key; the blind index the same; a value that does not decrypt left as it is; the
 *       second start does nothing.</li>
 *   <li>Without the data key, as in the web part: the e-mails still read, the codes still check.</li>
 *   <li>WebConfig: the values the web part needs, no secret among them; another source (the root part, in 1b-ii)
 *       followed.</li>
 *   <li>In the sources: the code that will run in the web part reads no panel's database.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && mkdir $D/database && ln -s $PWD/src $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.security.SignInKeyTest)
 */
public class SignInKeyTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Connection auth() { return AuthDatabase.connection(); }

    static String one(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement(); ResultSet r = st.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    static boolean throwsOn(Runnable r) {
        try {
            r.run();
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    public static void main(String[] args) throws Exception {
        PanelSecrets.dir = Paths.get("config");
        PanelSecrets.reset();
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();

        System.out.println("== 1. The sign-in's key ==");
        String s = DataCrypto.encryptSignIn("admin@example.net");
        check("its own prefix, s1:", s.startsWith("s1:") && DataCrypto.isSignIn(s));
        check("  back to clear text", "admin@example.net".equals(DataCrypto.decryptSignIn(s)));
        check("  a key of its own, never the data key", !PanelSecrets.get(PanelSecrets.SIGN_IN_KEY).isEmpty()
                && !PanelSecrets.get(PanelSecrets.SIGN_IN_KEY).equals(PanelSecrets.get(PanelSecrets.DATA_KEY)));
        check("  the data key does not open it", throwsOn(() -> DataCrypto.decrypt(s)));
        String v1 = DataCrypto.encrypt("old@example.net");
        check("a value of before (v1:, the data key) still reads", "old@example.net".equals(DataCrypto.decryptSignIn(v1)));
        check("  two encryptions of the same value differ (a nonce each time)", !s.equals(DataCrypto.encryptSignIn("admin@example.net")));

        System.out.println("\n== 2. The re-encryption at start ==");
        String index = DataCrypto.emailIndex("nina@example.net");
        try (PreparedStatement p = auth().prepareStatement(
                "INSERT INTO panel_admin (username, password_hash, email_enc, email_index, user_handle, role) VALUES (?, '', ?, ?, ?, 'viewer')")) {
            p.setString(1, "Nina"); p.setString(2, DataCrypto.encrypt("nina@example.net")); p.setString(3, index); p.setString(4, "h-nina");
            p.executeUpdate();
            p.setString(1, "Broken"); p.setString(2, "v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"); p.setString(3, "idx-broken"); p.setString(4, "h-broken");
            p.executeUpdate();
        }
        long nina = AuthStore.adminByUsername("Nina").get().id();
        try (PreparedStatement p = auth().prepareStatement("INSERT INTO email_change_code (admin_id, code_hash, target_enc, target_index, created_at, expires_at) VALUES (?, 'h', ?, 'i', '2026-11-27 10:00:00', '2099-01-01 00:00:00')")) {
            p.setLong(1, nina); p.setString(2, DataCrypto.encrypt("nina.new@example.net"));
            p.executeUpdate();
        }
        int n = AuthStore.reencryptSignIn();
        String ninaEnc = one(auth(), "SELECT email_enc FROM panel_admin WHERE username = 'Nina'");
        check("the e-mail and the waiting change re-encrypted (" + n + ")", n == 2 && DataCrypto.isSignIn(ninaEnc)
                && DataCrypto.isSignIn(one(auth(), "SELECT target_enc FROM email_change_code WHERE admin_id = " + nina)));
        check("  the same e-mail in clear text", "nina@example.net".equals(AuthStore.adminByUsername("Nina").get().email()));
        check("  the blind index unchanged: the administrator is still found by e-mail", index.equals(one(auth(), "SELECT email_index FROM panel_admin WHERE username = 'Nina'"))
                && AuthStore.adminByEmail("nina@example.net").map(a -> a.id() == nina).orElse(false));
        check("  a value that does not decrypt: left as it is", "v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA".equals(one(auth(), "SELECT email_enc FROM panel_admin WHERE username = 'Broken'")));
        check("the second start does nothing", AuthStore.reencryptSignIn() == 0 && ninaEnc.equals(one(auth(), "SELECT email_enc FROM panel_admin WHERE username = 'Nina'")));
        try (Statement st = auth().createStatement()) { st.executeUpdate("DELETE FROM panel_admin WHERE username = 'Broken'"); }
        check("AuthStore.migrate runs it: a v1 e-mail written by an earlier version is s1 after the next start", reencryptedByMigrate(nina));
        AuthStore.Admin leo = AuthStore.adminByUsername("Nina").get();
        check("an e-mail saved now (setEmail) is written with the sign-in's key", AuthStore.setEmail(leo.id(), "nina@example.net")
                && DataCrypto.isSignIn(one(auth(), "SELECT email_enc FROM panel_admin WHERE id = " + leo.id())));

        System.out.println("\n== 3. Without the data key, as in the web part ==");
        String data = PanelSecrets.get(PanelSecrets.DATA_KEY);
        PanelSecrets.set(PanelSecrets.DATA_KEY, java.util.Base64.getEncoder().encodeToString(new byte[32]));
        try {
            check("the e-mail still reads with the sign-in's key alone", "nina@example.net".equals(AuthStore.adminByUsername("Nina").get().email()));
            check("  found by e-mail", AuthStore.adminByEmail("nina@example.net").isPresent());
            check("  the e-mail change confirmed with its code", LoginCodes.confirmEmailChange(AuthStore.adminByUsername("Nina").get(), "000000") == false
                    && "nina.new@example.net".equals(DataCrypto.decryptSignIn(one(auth(), "SELECT target_enc FROM email_change_code WHERE admin_id = " + nina))));
            check("  a value of the root part (data key) no longer opens: the web part cannot read it",
                    throwsOn(() -> DataCrypto.decrypt(v1)));
        } finally {
            PanelSecrets.set(PanelSecrets.DATA_KEY, data);
        }

        System.out.println("\n== 4. WebConfig ==");
        try (Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("UPDATE config SET panel_ip = 'panel.example.net', panel_port = '2096', panel_sessions_prefix = 'DaemoxCP_test', "
                    + "panel_ssl_origin_cert = '-----BEGIN CERTIFICATE-----', panel_username = 'Admin'");
        }
        Main.dbManager.saveSetting("smtp_host", "smtp.example.net");
        Main.dbManager.saveSetting("smtp_user", "panel@example.net");
        PanelSecrets.setSmtpPassword("Smtp-Pw-9");
        JSONObject c = WebConfig.fromDatabase();
        check("the values: cookie, name, port, origin certificate, the old administrator", "DaemoxCP_test".equals(WebConfig.cookieName())
                && "panel.example.net".equals(WebConfig.panelHost()) && "2096".equals(WebConfig.panelPort())
                && WebConfig.originCertificate().startsWith("-----BEGIN") && "Admin".equals(WebConfig.legacyUsername()) && WebConfig.configured());
        check("  the SMTP server, with the defaults of a setting never saved (port 587, starttls)", "smtp.example.net".equals(WebConfig.smtp().host)
                && WebConfig.smtp().port == 587 && "starttls".equals(WebConfig.smtp().security) && "panel@example.net".equals(WebConfig.smtp().user));
        check("  the SMTP password from the secrets file, never in the values", "Smtp-Pw-9".equals(WebConfig.smtp().password) && !c.toString().contains("Smtp-Pw-9"));
        check("  no secret among the values: only the keys the web part needs",
                c.keySet().equals(java.util.Set.of("cookie_name", "panel_host", "panel_port", "origin_certificate", "certificate", "legacy_username",
                        "passkey_names", "installed", "smtp"))
                        && !c.toString().contains("PRIVATE KEY") && !c.toString().contains("mysql_root") && !c.toString().contains("password"));
        check("  the installed services: only names of the menu's services (" + c.optJSONArray("installed") + ")",
                c.getJSONArray("installed").toList().stream().allMatch(name -> java.util.List.of("nginx", "php", "mysql", "kafka").contains(name)));
        check("  as the report reads them (PeriodicReport.smtpSettings)", sameSmtp(WebConfig.smtp(), org.daemoxcp.web.system.PeriodicReport.smtpSettings()));
        int[] reads = {0};
        java.util.function.Supplier<JSONObject> counting = WebConfig.useSource(() -> { reads[0]++; return WebConfig.fromDatabase(); });
        WebConfig.Panel panel = WebConfig.panel();
        int forPanel = reads[0];
        WebConfig.useSource(counting);
        check("the Host check's values from one read (" + forPanel + ")", forPanel == 1 && panel.configured() && "panel.example.net".equals(panel.host()));
        java.util.function.Supplier<JSONObject> saved = WebConfig.useSource(() -> new JSONObject().put("cookie_name", "FromRoot")
                .put("panel_host", "root.example.net").put("panel_port", "2097").put("smtp", new JSONObject().put("smtp_host", "mx.example.net")));
        try {
            check("another source (the root part over the socket, in 1b-ii) is followed", "FromRoot".equals(WebConfig.cookieName())
                    && "root.example.net".equals(WebConfig.panelHost()) && "mx.example.net".equals(WebConfig.smtp().host));
            check("  the session made with it carries that cookie's name", "FromRoot".equals(new org.daemoxcp.web.webserver.Session().prefix));
        } finally {
            WebConfig.useSource(saved);
        }
        WebConfig.useSource(JSONObject::new);
        try {
            check("no configuration: the cookie of before (Web_Java), not configured", "Web_Java".equals(WebConfig.cookieName()) && !WebConfig.configured());
        } finally {
            WebConfig.useSource(saved);
        }

        sources();
        Main.dbManager.closeAll();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static boolean reencryptedByMigrate(long nina) throws Exception {
        try (PreparedStatement p = auth().prepareStatement("UPDATE panel_admin SET email_enc = ? WHERE id = ?")) {
            p.setString(1, DataCrypto.encrypt("nina@example.net"));
            p.setLong(2, nina);
            p.executeUpdate();
        }
        AuthStore.migrate();
        return DataCrypto.isSignIn(one(auth(), "SELECT email_enc FROM panel_admin WHERE id = " + nina));
    }

    static boolean sameSmtp(org.daemoxcp.web.system.SmtpClient.Settings a, org.daemoxcp.web.system.SmtpClient.Settings b) {
        return a.host.equals(b.host) && a.port == b.port && a.security.equals(b.security) && a.user.equals(b.user)
                && a.password.equals(b.password) && a.sender.equals(b.sender) && a.senderName.equals(b.senderName);
    }

    static void sources() throws Exception {
        System.out.println("\n== 5. In the sources ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web");
        if (!Files.isDirectory(src)) {
            check("the sources are here (run from the folder with src/)", false);
            return;
        }
        for (String f : List.of("webserver/Session.java", "webserver/AuthHandlers.java", "security/LoginCodes.java", "security/PasskeyService.java")) {
            String code = Files.readString(src.resolve(f));
            check(f + ": no panel's database, no report's settings", !code.contains("get_data_config") && !code.contains("dbManager.setting(")
                    && !code.contains("PeriodicReport.smtpSettings"));
        }
        String pr = Files.readString(src.resolve("webserver/PageRenderer.java"));
        check("PageRenderer: the cookie and the old administrator from WebConfig", !pr.contains("get_data_config"));
        // Each handler in its own file since CLASS-SPLIT.md stage 1: a file that is not there stops the test.
        for (String f : List.of("handlers/account/Login.java", "handlers/account/Logout.java", "handlers/account/ThemeApi.java")) {
            String code = Files.readString(src.resolve(f));
            check(f + ": no panel's database for the cookie", code.contains(" implements HttpHandler {") && !code.contains("get_data_config"));
        }
        // The Host check lives in HostCheck since CLASS-SPLIT.md stage 3d.
        String web = Files.readString(src.resolve("webserver/HostCheck.java"));
        int h = web.indexOf("public static boolean check_host("), he = web.indexOf("\n    }\n", h);
        check("check_host: the name and port from WebConfig, one read per request", h > 0 && !web.substring(h, he).contains("get_data_config")
                && web.substring(h, he).split("WebConfig\\.panel\\(\\)", -1).length == 2
                && !web.substring(h, he).contains("WebConfig.panelHost(") && !web.substring(h, he).contains("WebConfig.panelPort(")
                && !web.substring(h, he).contains("WebConfig.configured("));
        String as = Files.readString(src.resolve("security/AuthStore.java"));
        check("the e-mails written with the sign-in's key only", !as.contains("DataCrypto.encrypt(") && as.contains("DataCrypto.encryptSignIn("));
        String lc = Files.readString(src.resolve("security/LoginCodes.java"));
        check("  the address of an e-mail change too", !lc.contains("DataCrypto.encrypt(") && !lc.contains("DataCrypto.decrypt("));
    }
}
