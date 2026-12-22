package org.daemoxcp.web.security;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * Passwordless login: passkeys verified for real, one-time codes, encrypted data, the migration
 * of an old database.
 *
 * The passkeys come from SoftAuthenticator: a real P-256 key and real ES256 signatures, so the
 * Yubico library checks everything (signature, challenge, origin, rpId, user verification,
 * counter). The old login trusted any assertion that carried the right challenge: that attack is
 * in here, and must fail.
 *
 * Run it from an empty directory with "database/" inside (the SQLite path is relative):
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.security.LoginSecurityTest)
 */
public class LoginSecurityTest {

    private static int failures = 0;
    static final PrintStream OUT = System.out;
    static final String RP = "panel.example.test";
    static final String ORIGIN = "https://panel.example.test:2096";

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    interface Job { void run() throws Exception; }

    /** True if the job throws: what a refused ceremony must do. */
    static boolean refused(Job j) {
        try { j.run(); return false; } catch (Exception e) { return true; }
    }

    /** The sign-in's tables are in auth.db (AuthDatabase), the rest in the panel's database. */
    static Connection dbFor(String sql) {
        return org.daemoxcp.web.security.AuthDatabase.TABLES.stream().anyMatch(sql::contains)
                ? org.daemoxcp.web.security.AuthDatabase.connection() : Main.dbManager.get_connection();
    }

    static void sql(String s) throws Exception {
        try (Statement st = dbFor(s).createStatement()) { st.executeUpdate(s); }
    }

    static String one(String query) throws Exception {
        try (PreparedStatement p = dbFor(query).prepareStatement(query); ResultSet r = p.executeQuery()) {
            return r.next() ? r.getString(1) : null;
        }
    }

    static final String TLS_KEY = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANAAAAkiG9w0BAQEFAASC\n-----END PRIVATE KEY-----\n";

    public static void main(String[] args) throws Exception {
        // This test triggers the limits of LoginCodes, which write to the access log:
        // not to the system one. It does not go through FakeExchange, so that class's static
        // does not cover it and the call has to be added by hand.
        org.daemoxcp.web.system.FakeExchange.useTemporaryAuthLog();
        PanelSecrets.dir = Paths.get("config");
        PrintStream out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        System.setOut(out);

        SoftAuthenticator oldKey = new SoftAuthenticator();
        migration(oldKey);
        crypto();
        passkeys(oldKey);
        codes();
        OUT.println(failures == 0 ? "\nAll checks passed." : "\nFailed checks: " + failures);
        if (failures > 0) System.exit(1);
    }

    // ===================== Migration of an old database =====================

    static void migration(SoftAuthenticator oldKey) throws Exception {
        OUT.println("== Migration: passwords and secrets out of the database ==");
        // What an old panel left behind: a password in config, a bcrypt hash and a TOTP secret,
        // backup codes, a passkey saved as a whole attestation object, plain secrets.
        sql("UPDATE config SET panel_username = 'Admin', panel_password = 'OldPassword1!', panel_mysql_password = 'Root-Pw-1', "
                + "panel_ssl_cert_key = '" + TLS_KEY + "'");
        sql("INSERT INTO panel_admin (username, password_hash, totp_secret, totp_enabled) VALUES ('Admin', '$2a$10$abcdefghijklmnopqrstuv', 'JBSWY3DPEHPK3PXP', 1)");
        sql("CREATE TABLE IF NOT EXISTS backup_codes (id INTEGER PRIMARY KEY, admin_id INTEGER, code_hash TEXT)");
        sql("INSERT INTO backup_codes (admin_id, code_hash) VALUES (1, '$2a$10$x')");
        String attestation = Base64.getEncoder().encodeToString(oldKey.attestationObject(RP));
        // sign_count 5: the old login added one to it at every sign-in, whatever the authenticator said
        try (PreparedStatement p = org.daemoxcp.web.security.AuthDatabase.connection().prepareStatement("INSERT INTO passkeys (admin_id, credential_id, public_key_cose, name, sign_count) VALUES (1, ?, ?, 'Old phone', 5)")) {
            p.setString(1, oldKey.credentialIdB64u());
            p.setString(2, attestation);
            p.executeUpdate();
        }
        sql("INSERT INTO passkeys (admin_id, credential_id, public_key_cose, name) VALUES (1, 'bm90LWEta2V5', 'not an attestation object', 'Broken')");
        sql("INSERT INTO mysql_users (username, password, database_name, description) VALUES ('u_shop', 'Shop-Pw-9', 'db_shop', '')");
        // kafka_presets as an older panel created it: since 29/11/2026 the root part never creates it (the work part's,
        // ROOT-REDUCTION.md stage 4), but an old database has it, and its passwords are encrypted before they move.
        sql("CREATE TABLE IF NOT EXISTS kafka_presets (id INTEGER PRIMARY KEY AUTOINCREMENT, preset_name TEXT NOT NULL UNIQUE,"
                + " description TEXT DEFAULT '', conn_type TEXT DEFAULT 'local', base_name TEXT DEFAULT '', db_host TEXT DEFAULT 'localhost',"
                + " db_port TEXT DEFAULT '3306', db_user TEXT DEFAULT '', db_password TEXT DEFAULT '', db_name TEXT DEFAULT '',"
                + " topic_prefix TEXT DEFAULT '', ssl_mode TEXT DEFAULT 'disabled', snapshot_mode TEXT DEFAULT 'initial',"
                + " max_request_size INTEGER DEFAULT 20971520, buffer_memory INTEGER DEFAULT 41943040, batch_size INTEGER DEFAULT 32768,"
                + " table_include_list TEXT DEFAULT '', table_exclude_list TEXT DEFAULT '', heartbeat_interval INTEGER DEFAULT 5000,"
                + " poll_interval INTEGER DEFAULT 100, include_schema_changes INTEGER DEFAULT 1, created_at DATETIME DEFAULT CURRENT_TIMESTAMP,"
                + " updated_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
        sql("INSERT INTO kafka_presets (preset_name, db_password) VALUES ('p1', 'Preset-Pw-3')");
        // cf_accounts as an older panel created it: since 29/11/2026 the root part never creates it (the accounts are the
        // work part's, ROOT-REDUCTION.md stage 1), but an old database has it, and its tokens are encrypted before they move.
        sql("CREATE TABLE IF NOT EXISTS cf_accounts (id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT NOT NULL, email TEXT DEFAULT '',"
                + " api_token TEXT NOT NULL, verified_at DATETIME, created_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
        sql("INSERT INTO cf_accounts (label, api_token) VALUES ('main', 'cf-token-123')");
        // The settings table as an old panel left it: its earlier name and columns (until 24/11/2026)
        sql("CREATE TABLE IF NOT EXISTS impostazioni (chiave TEXT PRIMARY KEY, valore TEXT DEFAULT '', aggiornato DATETIME DEFAULT CURRENT_TIMESTAMP)");
        sql("INSERT INTO impostazioni (chiave, valore) VALUES ('smtp_password', 'Smtp-Pw-7')");

        AuthStore.migrate();
        SecretsMigration.run();
        AuthStore.migrate();      // twice: every step checks first
        SecretsMigration.run();

        check("no password hash left: password_hash is empty", "".equals(one("SELECT password_hash FROM panel_admin WHERE username = 'Admin'")));
        check("no TOTP secret, app verification off", one("SELECT totp_secret FROM panel_admin WHERE username = 'Admin'") == null
                && "0".equals(one("SELECT totp_enabled FROM panel_admin WHERE username = 'Admin'")));
        check("backup codes table dropped", one("SELECT name FROM sqlite_master WHERE name = 'backup_codes'") == null);
        check("config password cleared", "".equals(one("SELECT panel_password FROM config")));
        check("MySQL root password: out of the database, into the secrets file",
                "".equals(one("SELECT panel_mysql_password FROM config")) && "Root-Pw-1".equals(PanelSecrets.mysqlRootPassword()));
        check("SMTP password: out of the database (the settings table with its earlier name too), into the secrets file",
                one("SELECT name FROM sqlite_master WHERE name = 'settings'") != null && one("SELECT value FROM settings WHERE name = 'smtp_password'") == null && "Smtp-Pw-7".equals(PanelSecrets.smtpPassword()));
        check("TLS private key: out of the database, into the secrets file (the PEM byte for byte)",
                "".equals(one("SELECT panel_ssl_cert_key FROM config")) && TLS_KEY.equals(PanelSecrets.panelTlsKey())
                && TLS_KEY.equals(Main.dbManager.panelTlsKey()));
        sql("UPDATE config SET panel_ssl_cert_key = '" + TLS_KEY.replace("AAAA", "BBBB") + "'");
        check("a key written later by an older version wins while it is in the column", TLS_KEY.replace("AAAA", "BBBB").equals(Main.dbManager.panelTlsKey()));
        SecretsMigration.run();
        check("and moves to the file at the next start", "".equals(one("SELECT panel_ssl_cert_key FROM config"))
                && TLS_KEY.replace("AAAA", "BBBB").equals(PanelSecrets.panelTlsKey()));
        Main.dbManager.update_config("127.0.0.1", "2096", "-----BEGIN CERTIFICATE-----\nx\n-----END CERTIFICATE-----\n", TLS_KEY, "", "daemoxcp-web-", "Admin");
        check("Edit Panel Configuration: the key goes to the file, never to the column",
                "".equals(one("SELECT panel_ssl_cert_key FROM config")) && TLS_KEY.equals(Main.dbManager.panelTlsKey())
                && one("SELECT panel_ssl_cert FROM config").contains("BEGIN CERTIFICATE"));
        check("database/ is rwx------ and daemoxcp-web.db rw-------",
                "rwx------".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(Paths.get("database"))))
                && "rw-------".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(Paths.get("database", "daemoxcp-web.db")))));
        Path file = PanelSecrets.dir.resolve("panel-secrets.properties");
        check("secrets file is rw------- and its directory rwx------",
                "rw-------".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
                && "rwx------".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(PanelSecrets.dir))));
        String stored = one("SELECT password FROM mysql_users WHERE username = 'u_shop'");
        check("MySQL user password encrypted in the database (" + stored.substring(0, 6) + "...)",
                DataCrypto.isEncrypted(stored) && !stored.contains("Shop-Pw-9")
                && "Shop-Pw-9".equals(Main.dbManager.mysqlUserPassword("u_shop", "db_shop")));
        check("Kafka preset password encrypted, readable by the server",
                DataCrypto.isEncrypted(one("SELECT db_password FROM kafka_presets"))
                && "Preset-Pw-3".equals(Main.dbManager.getKafkaPreset("p1").optString("dbPassword")));
        check("Cloudflare token encrypted", DataCrypto.isEncrypted(one("SELECT api_token FROM cf_accounts"))
                && one("SELECT api_token FROM cf_accounts").indexOf("cf-token") < 0);
        Optional<AuthStore.Admin> admin = AuthStore.adminByUsername("Admin");
        check("the old admin keeps the user handle the old passkeys carry (\"1\")",
                admin.isPresent() && "MQ".equals(admin.get().userHandle()));
        List<AuthStore.Passkey> keys = AuthStore.passkeysOf(admin.get().id());
        check("old passkey converted: the COSE key extracted from its attestation object", keys.size() == 1
                && keys.get(0).credentialId().equals(oldKey.credentialIdB64u())
                && keys.get(0).publicKeyCose().equals(SoftAuthenticator.b64u(oldKey.coseKey())));
        check("its counter, made up by the old login (5), restarts from 0, once (rp_id '')",
                "0".equals(one("SELECT sign_count FROM passkeys WHERE name = 'Old phone'")) && "".equals(one("SELECT rp_id FROM passkeys WHERE name = 'Old phone'")));
        check("the unreadable one removed", one("SELECT COUNT(*) FROM passkeys WHERE name = 'Broken'").equals("0"));
        check("no default credentials on a new install", "".equals(one("SELECT panel_password FROM config")));
        oldKey.userHandle = admin.get().userHandle();
    }

    // ===================== Encryption =====================

    static void crypto() throws Exception {
        OUT.println("\n== Encryption and blind index ==");
        String a = DataCrypto.encrypt("admin@example.org"), b = DataCrypto.encrypt("admin@example.org");
        check("same text, two encryptions, two different values (random nonce)", !a.equals(b));
        check("and both decrypt", "admin@example.org".equals(DataCrypto.decrypt(a)) && "admin@example.org".equals(DataCrypto.decrypt(b)));
        char[] t = a.toCharArray();
        t[10] = t[10] == 'A' ? 'B' : 'A';
        check("one character changed: decryption refuses (GCM tag)", refused(() -> DataCrypto.decrypt(new String(t))));
        check("blind index: same for upper case and spaces, different for another address",
                DataCrypto.emailIndex(" Admin@Example.org ").equals(DataCrypto.emailIndex("admin@example.org"))
                && !DataCrypto.emailIndex("admin@example.org").equals(DataCrypto.emailIndex("other@example.org")));
        check("a value still in plain text is returned as it is (reveal)", "legacy".equals(DataCrypto.reveal("legacy")));
        Path old = PanelSecrets.dir;
        PanelSecrets.dir = Files.createTempDirectory("other-secrets");
        PanelSecrets.reset();
        check("with another key the value does not decrypt", refused(() -> DataCrypto.decrypt(a)));
        PanelSecrets.dir = old;
        PanelSecrets.reset();
        check("back to the panel key: it decrypts again", "admin@example.org".equals(DataCrypto.decrypt(a)));
    }

    // ===================== Passkeys =====================

    static void passkeys(SoftAuthenticator oldKey) throws Exception {
        OUT.println("\n== Passkeys: registration ==");
        AuthStore.Admin admin = AuthStore.adminByUsername("Admin").orElseThrow();
        SoftAuthenticator phone = new SoftAuthenticator();
        PasskeyService.Started s = PasskeyService.startRegistration(admin, "session-1", RP, ORIGIN);
        String reg = phone.register(s.optionsJson(), ORIGIN);
        check("the options ask for a discoverable key with user verification",
                s.optionsJson().contains("\"residentKey\":\"required\"") && s.optionsJson().contains("\"userVerification\":\"required\""));
        check("another session cannot finish it", refused(() -> PasskeyService.finishRegistration(s.requestId(), "session-2", reg, "Phone")));
        PasskeyService.Started s2 = PasskeyService.startRegistration(admin, "session-1", RP, ORIGIN);
        SoftAuthenticator evil = new SoftAuthenticator();
        evil.originOverride = "https://evil.example";
        String evilReg = evil.register(s2.optionsJson(), ORIGIN);
        check("registration from another origin: refused", refused(() -> PasskeyService.finishRegistration(s2.requestId(), "session-1", evilReg, "Evil")));
        PasskeyService.Started s3 = PasskeyService.startRegistration(admin, "session-1", RP, ORIGIN);
        String reg3 = phone.register(s3.optionsJson(), ORIGIN);
        PasskeyService.finishRegistration(s3.requestId(), "session-1", reg3, "Phone");
        check("registration accepted: the admin has two passkeys (old one + phone)", AuthStore.passkeysOf(admin.id()).size() == 2);
        check("the same request a second time: refused", refused(() -> PasskeyService.finishRegistration(s3.requestId(), "session-1", reg3, "Phone")));
        PasskeyService.Started s4 = PasskeyService.startRegistration(admin, "session-1", RP, ORIGIN);
        String reg4 = phone.register(s4.optionsJson(), ORIGIN);
        check("the same key registered twice: refused", refused(() -> PasskeyService.finishRegistration(s4.requestId(), "session-1", reg4, "Phone")));

        OUT.println("\n== Passkeys: login ==");
        PasskeyService.Started l = PasskeyService.startLogin(RP, ORIGIN);
        check("login options carry no credential list (nothing to learn about accounts)", !l.optionsJson().contains("allowCredentials\":[{"));
        AuthStore.Admin who = PasskeyService.finishLogin(l.requestId(), phone.assertion(l.optionsJson(), ORIGIN));
        check("a valid signature logs in as the admin", who.id() == admin.id());
        // Apple and Google passkeys always send 0 as counter
        oldKey.counterOverride = 0L;
        PasskeyService.Started l2 = PasskeyService.startLogin(RP, ORIGIN);
        who = PasskeyService.finishLogin(l2.requestId(), oldKey.assertion(l2.optionsJson(), ORIGIN));
        check("the passkey converted from the old record logs in too, with counter 0 (Apple, Google)", who.id() == admin.id());
        PasskeyService.Started l2b = PasskeyService.startLogin(RP, ORIGIN);
        check("and again with 0", PasskeyService.finishLogin(l2b.requestId(), oldKey.assertion(l2b.optionsJson(), ORIGIN)).id() == admin.id());
        oldKey.counterOverride = 7L;
        PasskeyService.Started l2c = PasskeyService.startLogin(RP, ORIGIN);
        PasskeyService.finishLogin(l2c.requestId(), oldKey.assertion(l2c.optionsJson(), ORIGIN));
        AuthStore.migrate();
        check("a real counter (7) is kept: a later start does not reset it", "7".equals(one("SELECT sign_count FROM passkeys WHERE name = 'Old phone'")));
        oldKey.counterOverride = 3L;
        PasskeyService.Started l2d = PasskeyService.startLogin(RP, ORIGIN);
        check("and a real counter going backwards is still refused", refused(() -> PasskeyService.finishLogin(l2d.requestId(), oldKey.assertion(l2d.optionsJson(), ORIGIN))));
        oldKey.counterOverride = null;

        PasskeyService.Started l3 = PasskeyService.startLogin(RP, ORIGIN);
        String good = phone.assertion(l3.optionsJson(), ORIGIN);
        check("the same login request used twice: refused the second time",
                !refused(() -> PasskeyService.finishLogin(l3.requestId(), good)) && refused(() -> PasskeyService.finishLogin(l3.requestId(), good)));
        PasskeyService.Started l4 = PasskeyService.startLogin(RP, ORIGIN);
        check("an assertion signed for another challenge (replay): refused", refused(() -> PasskeyService.finishLogin(l4.requestId(), good)));

        // The old bypass: the attacker knows the credential id and the challenge, but has no key.
        SoftAuthenticator attacker = new SoftAuthenticator();
        System.arraycopy(phone.credentialId, 0, attacker.credentialId, 0, 16);
        attacker.userHandle = phone.userHandle;
        PasskeyService.Started l5 = PasskeyService.startLogin(RP, ORIGIN);
        check("right credential id and challenge, signed with another key (the old bypass): refused",
                refused(() -> PasskeyService.finishLogin(l5.requestId(), attacker.assertion(l5.optionsJson(), ORIGIN))));
        phone.breakSignature = true;
        PasskeyService.Started l6 = PasskeyService.startLogin(RP, ORIGIN);
        check("signature with one bit flipped: refused", refused(() -> PasskeyService.finishLogin(l6.requestId(), phone.assertion(l6.optionsJson(), ORIGIN))));
        phone.breakSignature = false;
        phone.originOverride = "https://evil.example";
        PasskeyService.Started l7 = PasskeyService.startLogin(RP, ORIGIN);
        check("signed for another origin: refused", refused(() -> PasskeyService.finishLogin(l7.requestId(), phone.assertion(l7.optionsJson(), ORIGIN))));
        phone.originOverride = null;
        phone.rpIdOverride = "evil.example";
        PasskeyService.Started l8 = PasskeyService.startLogin(RP, ORIGIN);
        check("signed for another rpId: refused", refused(() -> PasskeyService.finishLogin(l8.requestId(), phone.assertion(l8.optionsJson(), ORIGIN))));
        phone.rpIdOverride = null;
        phone.userVerified = false;
        PasskeyService.Started l9 = PasskeyService.startLogin(RP, ORIGIN);
        check("without user verification (no fingerprint/PIN): refused", refused(() -> PasskeyService.finishLogin(l9.requestId(), phone.assertion(l9.optionsJson(), ORIGIN))));
        phone.userVerified = true;
        phone.counterOverride = 1L;
        PasskeyService.Started l10 = PasskeyService.startLogin(RP, ORIGIN);
        check("signature counter going back (a cloned key): refused", refused(() -> PasskeyService.finishLogin(l10.requestId(), phone.assertion(l10.optionsJson(), ORIGIN))));
        phone.counterOverride = null;
        SoftAuthenticator unknown = new SoftAuthenticator();
        unknown.userHandle = phone.userHandle;
        PasskeyService.Started l11 = PasskeyService.startLogin(RP, ORIGIN);
        check("a key nobody registered: refused", refused(() -> PasskeyService.finishLogin(l11.requestId(), unknown.assertion(l11.optionsJson(), ORIGIN))));
        check("an invented request id: refused", refused(() -> PasskeyService.finishLogin("nope", good)));
        check("passkeys need a domain: rpId of an IP address is null, of a name is the name",
                PasskeyService.rpId("203.0.113.9:2096") == null && PasskeyService.rpId("[::1]:2096") == null
                && RP.equals(PasskeyService.rpId("Panel.Example.Test:2096")));
        long saved = PasskeyService.clock.getAsLong();
        PasskeyService.Started l12 = PasskeyService.startLogin(RP, ORIGIN);
        String late = phone.assertion(l12.optionsJson(), ORIGIN);
        PasskeyService.clock = () -> saved + 181_000;
        check("after three minutes the request has expired", refused(() -> PasskeyService.finishLogin(l12.requestId(), late)));
        PasskeyService.clock = System::currentTimeMillis;

        OUT.println("\n== Passkeys: confirming an operation (step-up) ==");
        long id2 = AuthStore.createAdmin("Second");
        AuthStore.Admin second = AuthStore.adminById(id2).orElseThrow();
        SoftAuthenticator secondKey = new SoftAuthenticator();
        PasskeyService.Started r2 = PasskeyService.startRegistration(second, "session-9", RP, ORIGIN);
        PasskeyService.finishRegistration(r2.requestId(), "session-9", secondKey.register(r2.optionsJson(), ORIGIN), "Second key");
        PasskeyService.Started u = PasskeyService.startStepUp(admin, "session-1", RP, ORIGIN);
        check("the step-up asks for this admin's passkeys only", u.optionsJson().contains(phone.credentialIdB64u())
                && !u.optionsJson().contains(secondKey.credentialIdB64u()));
        check("another admin's passkey cannot confirm it",
                refused(() -> PasskeyService.finishStepUp(u.requestId(), "session-1", admin.id(), secondKey.assertion(u.optionsJson(), ORIGIN))));
        PasskeyService.Started u2 = PasskeyService.startStepUp(admin, "session-1", RP, ORIGIN);
        String step = phone.assertion(u2.optionsJson(), ORIGIN);
        check("from another session: refused", refused(() -> PasskeyService.finishStepUp(u2.requestId(), "session-2", admin.id(), step)));
        PasskeyService.Started u3 = PasskeyService.startStepUp(admin, "session-1", RP, ORIGIN);
        check("the admin's own passkey, same session: confirmed",
                !refused(() -> PasskeyService.finishStepUp(u3.requestId(), "session-1", admin.id(), phone.assertion(u3.optionsJson(), ORIGIN))));

        // Security review 01/12/2026, F7: one pool of 500 for every kind, refusing once full, filled by anonymous requests.
        OUT.println("\n== Passkeys: anonymous requests cannot fill the ceremonies (F7) ==");
        PasskeyService.Started oldest = PasskeyService.startLogin(RP, ORIGIN);
        String oldestSigned = phone.assertion(oldest.optionsJson(), ORIGIN);
        PasskeyService.Started s8 = PasskeyService.startStepUp(admin, "session-8", RP, ORIGIN);
        int busy = 0;
        for (int i = 0; i < 600; i++) {
            try { PasskeyService.startLogin(RP, ORIGIN); } catch (PasskeyService.PasskeyException e) { busy++; }
        }
        check("600 anonymous sign-in requests in three minutes: none refused as busy (" + busy + ")", busy == 0);
        check("the oldest made room for them", refused(() -> PasskeyService.finishLogin(oldest.requestId(), oldestSigned)));
        PasskeyService.Started fresh = PasskeyService.startLogin(RP, ORIGIN);
        check("and a new sign-in works", !refused(() -> PasskeyService.finishLogin(fresh.requestId(), phone.assertion(fresh.optionsJson(), ORIGIN))));
        check("a confirmation started before them still completes: it is not in their pool",
                !refused(() -> PasskeyService.finishStepUp(s8.requestId(), "session-8", admin.id(), phone.assertion(s8.optionsJson(), ORIGIN))));
        PasskeyService.Started r7 = PasskeyService.startRegistration(admin, "session-7", RP, ORIGIN);
        String r7Done = new SoftAuthenticator().register(r7.optionsJson(), ORIGIN);
        PasskeyService.Started u7 = PasskeyService.startStepUp(admin, "session-7", RP, ORIGIN);
        String u7Signed = phone.assertion(u7.optionsJson(), ORIGIN);
        PasskeyService.Started u9 = PasskeyService.startStepUp(admin, "session-9", RP, ORIGIN);
        for (int i = 0; i < 5; i++) PasskeyService.startStepUp(admin, "session-7", RP, ORIGIN);
        check("one session keeps at most five confirmations: its oldest made room",
                refused(() -> PasskeyService.finishStepUp(u7.requestId(), "session-7", admin.id(), u7Signed)));
        check("another session's confirmation is not touched",
                !refused(() -> PasskeyService.finishStepUp(u9.requestId(), "session-9", admin.id(), phone.assertion(u9.optionsJson(), ORIGIN))));
        check("nor the same session's registration: its own pool",
                !refused(() -> PasskeyService.finishRegistration(r7.requestId(), "session-7", r7Done, "Spare")));
    }

    // ===================== One-time codes =====================

    static final List<String[]> MAIL = new ArrayList<>();

    static String lastCode() {
        String body = MAIL.get(MAIL.size() - 1)[2];
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b(\\d{6})\\b").matcher(body);
        return m.find() ? m.group(1) : null;
    }

    static void codes() throws Exception {
        OUT.println("\n== One-time codes by email ==");
        org.daemoxcp.web.i18n.I18n.setCurrent("en");
        LoginCodes.mailer = (to, m) -> MAIL.add(new String[]{to, m.subject(), m.text(), m.html()});
        LoginCodes.synchronousMail = true;
        LoginCodes.resetLimits();
        AuthStore.Admin admin = AuthStore.adminByUsername("Admin").orElseThrow();
        check("the email is saved encrypted with the sign-in's key, found by its blind index",
                AuthStore.setEmail(admin.id(), "admin@example.org")
                && DataCrypto.isSignIn(one("SELECT email_enc FROM panel_admin WHERE username = 'Admin'"))
                && one("SELECT email_enc FROM panel_admin WHERE username = 'Admin'").indexOf("example") < 0
                && AuthStore.adminByEmail("ADMIN@example.org").map(AuthStore.Admin::id).orElse(-1L) == admin.id());

        LoginCodes.requestEmailLogin("nobody@example.org", "198.51.100.1");
        check("an address that is nobody's: no email", MAIL.isEmpty());
        LoginCodes.requestEmailLogin("Admin@Example.org", "198.51.100.1");
        check("the admin's address (any case): one email, to the stored address", MAIL.size() == 1
                && MAIL.get(0)[0].equals("admin@example.org") && MAIL.get(0)[1].equals(org.daemoxcp.web.i18n.I18n.t("en", "mail.code.login.subject",
                        java.util.Map.of("server", org.daemoxcp.web.i18n.I18n.t("en", "mail.report.unnamedServer")))));
        // As DaemoxCP Mail's (REPORT-LIKE-MAIL.md, stage 1): text and HTML, the code in both, never in the subject.
        check("  text and HTML; the code in both and not in the subject", MAIL.get(0)[2].contains(lastCode())
                && MAIL.get(0)[3].contains(">" + lastCode() + "<") && !MAIL.get(0)[1].contains(lastCode()));
        check("  it says from which address it was asked", MAIL.get(0)[2].contains("198.51.100.1"));
        String code = lastCode();
        check("a 6-digit code, and the database holds only its HMAC", code != null
                && one("SELECT COUNT(*) FROM login_code_email WHERE code_hash LIKE '%" + code + "%'").equals("0")
                && one("SELECT code_hash FROM login_code_email ORDER BY id DESC LIMIT 1").matches("[0-9a-f]{64}"));
        String wrong = code.equals("000000") ? "111111" : "000000";
        check("wrong code: refused", LoginCodes.verifyEmailLogin("admin@example.org", wrong, "198.51.100.2").isEmpty());
        check("right code: the admin", LoginCodes.verifyEmailLogin("admin@example.org", code, "198.51.100.2").map(AuthStore.Admin::id).orElse(-1L) == admin.id());
        check("the same code again: refused (once only)", LoginCodes.verifyEmailLogin("admin@example.org", code, "198.51.100.2").isEmpty());
        check("letters, spaces, wrong length: refused before any comparison",
                LoginCodes.verifyEmailLogin("admin@example.org", "12a456", "198.51.100.3").isEmpty()
                && LoginCodes.verifyEmailLogin("admin@example.org", "12345", "198.51.100.3").isEmpty());

        LoginCodes.resetLimits();
        LoginCodes.requestEmailLogin("admin@example.org", "198.51.100.4");
        String c2 = lastCode();
        String w2 = c2.equals("000000") ? "111111" : "000000";
        for (int i = 0; i < LoginCodes.MAX_ATTEMPTS; i++) LoginCodes.verifyEmailLogin("admin@example.org", w2, "198.51.100." + (10 + i));
        check("after five wrong attempts the right code no longer works",
                LoginCodes.verifyEmailLogin("admin@example.org", c2, "198.51.100.20").isEmpty());

        LoginCodes.resetLimits();
        long now = System.currentTimeMillis();
        LoginCodes.clock = () -> now - 11 * 60_000L;
        LoginCodes.requestEmailLogin("admin@example.org", "198.51.100.5");
        LoginCodes.clock = System::currentTimeMillis;
        check("a code issued 11 minutes ago has expired", LoginCodes.verifyEmailLogin("admin@example.org", lastCode(), "198.51.100.21").isEmpty());

        LoginCodes.resetLimits();
        int before = MAIL.size();
        for (int i = 0; i < 4; i++) LoginCodes.requestEmailLogin("admin@example.org", "203.0.113." + (30 + i * 40));
        check("per recipient: three emails in 15 minutes, the fourth does not leave", MAIL.size() - before == 3);
        LoginCodes.resetLimits();
        before = MAIL.size();
        for (int i = 0; i < 6; i++) LoginCodes.requestEmailLogin(i % 2 == 0 ? "admin@example.org" : "x" + i + "@example.org", "192.0.2.7");
        check("per IP address: five requests in 15 minutes, then nothing", MAIL.size() - before == 3);
        LoginCodes.resetLimits();
        before = MAIL.size();
        for (int i = 0; i < 25; i++) LoginCodes.requestEmailLogin(i == 24 ? "admin@example.org" : "n" + i + "@example.org", "192.0.2." + (i % 254 + 1));
        check("per /24 subnet: twenty requests in an hour, then nothing", MAIL.size() - before == 0);
        // Security review 01/12/2026, F19: a request the requester's own limit refuses must not use up the address's.
        LoginCodes.resetLimits();
        for (String ip : List.of("198.18.1.9", "198.18.2.9", "198.18.3.9")) {
            for (int i = 0; i < 5; i++) LoginCodes.requestEmailLogin("filler" + i + "@example.org", ip);
            for (int i = 0; i < 4; i++) LoginCodes.requestEmailLogin("admin@example.org", ip);
        }
        before = MAIL.size();
        LoginCodes.requestEmailLogin("admin@example.org", "198.18.200.9");
        check("twelve requests for the admin refused by their senders' own limits: the admin's own request still gets a code (F19)",
                MAIL.size() - before == 1 && MAIL.get(MAIL.size() - 1)[0].equals("admin@example.org"));

        OUT.println("\n== One-time code from the server console ==");
        LoginCodes.resetLimits();
        String console = LoginCodes.issueConsoleCode(admin);
        check("twelve digits, shown in groups of four", console.matches("[0-9]{12}") && LoginCodes.grouped(console).matches("[0-9]{4} [0-9]{4} [0-9]{4}"));
        String wc = console.equals("000000000000") ? "111111111111" : "000000000000";
        check("wrong code: refused", LoginCodes.verifyConsoleCode(wc, "198.51.100.40").isEmpty());
        check("eight digits, the old length: refused", LoginCodes.verifyConsoleCode(console.substring(0, 8), "198.51.100.40").isEmpty());
        check("right code (in groups, as printed): the admin",
                LoginCodes.verifyConsoleCode(LoginCodes.grouped(console), "198.51.100.40").map(AuthStore.Admin::id).orElse(-1L) == admin.id());
        check("once only", LoginCodes.verifyConsoleCode(console, "198.51.100.40").isEmpty());
        // Security review 01/12/2026, F65: a wrong code from anyone used up an attempt of every valid code.
        LoginCodes.resetLimits();
        String c3 = LoginCodes.issueConsoleCode(admin);
        String w3 = c3.equals("000000000000") ? "111111111111" : "000000000000";
        for (int i = 0; i < 20; i++) LoginCodes.verifyConsoleCode(w3, "203.0." + (i + 1) + ".50");
        check("twenty wrong codes from twenty networks: the admin's code still works (F65)",
                LoginCodes.verifyConsoleCode(c3, "198.51.100.60").map(AuthStore.Admin::id).orElse(-1L) == admin.id());
        LoginCodes.resetLimits();
        String c4 = LoginCodes.issueConsoleCode(admin);
        String w4 = c4.equals("000000000000") ? "111111111111" : "000000000000";
        for (int i = 0; i < 10; i++) LoginCodes.verifyConsoleCode(w4, "192.0.2.80");
        check("ten wrong codes from one address: that address is refused even the right one",
                LoginCodes.verifyConsoleCode(c4, "192.0.2.80").isEmpty());
        for (int i = 0; i < 30; i++) LoginCodes.verifyConsoleCode(w4, "198.18.7." + (i % 200 + 1));
        check("thirty from one /24 network, from many addresses: that network is refused too",
                LoginCodes.verifyConsoleCode(c4, "198.18.7.250").isEmpty());
        check("and the code still works from elsewhere", LoginCodes.verifyConsoleCode(c4, "198.51.100.61").map(AuthStore.Admin::id).orElse(-1L) == admin.id());

        OUT.println("\n== Changing the sign-in email ==");
        LoginCodes.resetLimits();
        long other = AuthStore.createAdmin("Third");
        AuthStore.setEmail(other, "third@example.org");
        check("an address that is another admin's: TAKEN", LoginCodes.requestEmailChange(admin, "third@example.org", "198.51.100.70") == LoginCodes.ChangeResult.TAKEN);
        // Security review 01/12/2026, F52: "taken" answered before the limits, for any number of addresses.
        LoginCodes.resetLimits();
        int answered = 0;
        for (int i = 0; i < 10; i++)
            if (LoginCodes.requestEmailChange(admin, "third@example.org", "198.51.100.71") != LoginCodes.ChangeResult.LIMIT) answered++;
        check("asked ten times whether an address is taken: answered only within the limits (" + answered + " of 10, F52)", answered == 3);
        LoginCodes.resetLimits();
        check("an invalid address (non-ASCII): INVALID", LoginCodes.requestEmailChange(admin, "admìn@example.org", "198.51.100.70") == LoginCodes.ChangeResult.INVALID);
        check("a new address: SENT, the code goes to the new address",
                LoginCodes.requestEmailChange(admin, "new@example.org", "198.51.100.70") == LoginCodes.ChangeResult.SENT
                && MAIL.get(MAIL.size() - 1)[0].equals("new@example.org"));
        // It goes to whoever was typed in the form: never the address of whoever typed it (CodeMail).
        check("  the email-change code does not say from which address it was asked",
                !MAIL.get(MAIL.size() - 1)[2].contains("198.51.100.70") && !MAIL.get(MAIL.size() - 1)[3].contains("198.51.100.70"));
        String cc = lastCode();
        check("until the code comes back, the email is still the old one", AuthStore.adminById(admin.id()).orElseThrow().email().equals("admin@example.org"));
        check("wrong code: not changed", !LoginCodes.confirmEmailChange(admin, cc.equals("000000") ? "111111" : "000000"));
        check("right code: changed", LoginCodes.confirmEmailChange(admin, cc)
                && AuthStore.adminById(admin.id()).orElseThrow().email().equals("new@example.org")
                && AuthStore.adminByEmail("admin@example.org").isEmpty());
    }
}
