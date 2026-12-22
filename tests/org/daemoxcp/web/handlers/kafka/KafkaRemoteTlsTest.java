package org.daemoxcp.web.handlers.kafka;

import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.security.TestHooks;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Statement;
import java.util.HexFormat;

/**
 * A connector to another machine's MySQL, before it is made (security review 01/12/2026, F11). The panel's own look at
 * that MySQL went over TLS with no check of the certificate, whatever mode the administrator chose, and with
 * allowPublicKeyRetrieval: someone in the middle answered with a certificate of his own and got the replication user's
 * password, verify_ca chosen or not. And a preset saved for this machine with a site's user got that user's password
 * from the server; saved again with another machine's host it kept it, and the connector sent it there.
 *
 * <p>1. The look's URL for each mode. 2. A preset's password goes only to the host, port and user it was typed for, a
 * preset for this machine keeps none (and the page is told so with "local", so it asks for none), and the presets saved
 * before lose theirs at the next start. 3. On the VM, against
 * its MySQL over TCP (a certificate of the panel's own CA, which Java does not trust), with a wrong password: with
 * required the server checks the password (it was sent); with verify_ca and verify_identity the TLS handshake stops
 * first and the password never leaves. With the panel's CA trusted (a JVM of its own), verify_ca goes through to the
 * password, and verify_identity stops at a name the certificate does not have (one the child JVM finds at 127.0.0.1 in
 * a hosts file of its own, jdk.net.hosts.file; verify_ca to it goes through, the control): the check is real. To
 * 127.0.0.1 it goes as the certificate says (the panel's self-signed ones name it since MysqlSslDir.subjectAltName).
 * 4. In the sources.
 *
 * Run it from the project's folder (section 3 on the VM, as root):
 *   java -cp tests:daemoxcp-web.jar org.daemoxcp.web.handlers.kafka.KafkaRemoteTlsTest
 */
public class KafkaRemoteTlsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("child")) {
            System.out.println("RESULT " + attempt(args[1], args[2]));
            return;
        }
        urls();
        presets();
        live();
        sources();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void urls() {
        System.out.println("\n== 1. The look's URL, for each mode ==");
        for (String[] c : new String[][]{{"required", "REQUIRED"}, {"verify_ca", "VERIFY_CA"}, {"verify_identity", "VERIFY_IDENTITY"}}) {
            String u = ConnectorMysql.remoteUrl("db.example.net", 3306, "shop", c[0]);
            check(c[0] + ": sslMode=" + c[1] + ", no public key fetched, nothing that turns the check off: " + u,
                    u != null && u.startsWith("jdbc:mysql://db.example.net:3306/shop?") && u.contains("sslMode=" + c[1] + "&")
                            && u.contains("allowPublicKeyRetrieval=false") && !u.contains("allowPublicKeyRetrieval=true")
                            && !u.contains("verifyServerCertificate") && !u.contains("useSSL") && !u.contains("trustCertificateKeyStore"));
        }
        for (String m : new String[]{"disabled", "preferred", "", "VERIFY_CA", "verify_ca&sslMode=DISABLED"})
            check("'" + m + "': no URL, never in clear", ConnectorMysql.remoteUrl("db.example.net", 3306, "shop", m) == null);
        check("null: no URL", ConnectorMysql.remoteUrl("db.example.net", 3306, "shop", null) == null);
        check("an IPv6 address in brackets", String.valueOf(ConnectorMysql.remoteUrl("2001:db8::7", 3306, "shop", "verify_ca"))
                .startsWith("jdbc:mysql://[2001:db8::7]:3306/shop?"));
    }

    static JSONObject preset(String host, String port, String user, String password) {
        return new JSONObject().put("presetName", "remote shop").put("dbHost", host).put("dbPort", port).put("dbUser", user)
                .put("dbName", "shop").put("sslMode", "verify_identity").put("dbPassword", password);
    }

    static void presets() throws Exception {
        System.out.println("\n== 2. A preset's password ==");
        Path dir = Files.createTempDirectory("kafka-remote-tls-test-");
        Files.createDirectories(dir.resolve("config"));
        TestHooks.secretsIn(dir.resolve("config"));
        String url = "jdbc:sqlite:" + dir.resolve("work.db");
        DatabaseManager db = new DatabaseManager(url);
        db.saveKafkaPreset(preset("db.example.net", "3306", "repl", "Remote-Pw-1"));
        check("typed for another machine: kept", "Remote-Pw-1".equals(db.getKafkaPreset("remote shop").optString("dbPassword")));
        db.saveKafkaPreset(preset("db.example.net", "3306", "repl", "").put("description", "edited"));
        JSONObject same = db.getKafkaPreset("remote shop");
        check("  saved again for the same host, port and user without it: still there",
                "Remote-Pw-1".equals(same.optString("dbPassword")) && "edited".equals(same.optString("description")));
        String[][] moves = {{"another host", "evil.example.org", "3306", "repl"}, {"another port", "db.example.net", "3307", "repl"},
                {"another user", "db.example.net", "3306", "root"}, {"this machine", "localhost", "3306", "repl"}};
        for (String[] m : moves) {
            db.saveKafkaPreset(preset("db.example.net", "3306", "repl", "Remote-Pw-1"));
            db.saveKafkaPreset(preset(m[1], m[2], m[3], ""));
            JSONObject p = db.getKafkaPreset("remote shop");
            check("  saved again for " + m[0] + " without a password: the old one is not sent there",
                    m[1].equals(p.optString("dbHost")) && "".equals(p.optString("dbPassword")) && !p.optBoolean("hasPassword"));
        }
        db.saveKafkaPreset(preset("db.example.net", "3306", "repl", "").put("dbPassword", "Other-Pw-4").put("dbHost", "other.example.org"));
        check("a password typed for a new host: kept for that host",
                "Other-Pw-4".equals(db.getKafkaPreset("remote shop").optString("dbPassword")));
        // The page asks for a password only when "local" is false (05/12/2026: it asked for one this machine never needs).
        check("  and the page is told it is another machine's", !db.getKafkaPreset("remote shop").optBoolean("local", true)
                && !listed(db, "remote shop").optBoolean("local", true));
        for (String h : new String[]{"localhost", "127.0.0.1", "::1", "[::1]"}) {
            db.saveKafkaPreset(preset(h, "3306", "u_shop", "Site-Pw-2"));
            check("for this machine (" + h + ") with a password typed: none kept (its connector has a user of its own)",
                    "".equals(db.getKafkaPreset("remote shop").optString("dbPassword")));
            check("  and the page is told it is this machine's, so it asks for none",
                    db.getKafkaPreset("remote shop").optBoolean("local") && listed(db, "remote shop").optBoolean("local"));
        }
        // A new preset, not one saved again: the INSERT, not the update of an existing name.
        db.saveKafkaPreset(preset("localhost", "3306", "u_shop", "Site-Pw-5").put("presetName", "new local"));
        check("a new preset for this machine with a password typed: none kept either",
                "".equals(db.getKafkaPreset("new local").optString("dbPassword")) && !db.getKafkaPreset("new local").optBoolean("hasPassword"));
        // A row an earlier version wrote that reaches this database after the start's clearing ran (the work part's tables
        // move over from root's): saved again for the same machine, port and user with no password typed, it keeps none.
        try (Statement st = db.get_connection().createStatement()) {
            st.executeUpdate("INSERT INTO kafka_presets (preset_name, db_host, db_port, db_user, db_password, db_name, ssl_mode) "
                    + "VALUES ('moved local', 'localhost', '3306', 'u_shop', 'Site-Pw-6', 'shop', 'verify_identity')");
        }
        db.saveKafkaPreset(preset("localhost", "3306", "u_shop", "").put("presetName", "moved local"));
        check("an earlier preset for this machine saved again without a password: its old one is not kept",
                "".equals(db.getKafkaPreset("moved local").optString("dbPassword")) && !db.getKafkaPreset("moved local").optBoolean("hasPassword"));
        // Saved by an earlier version: a preset for this machine with a site user's password, and one for another machine.
        try (Statement st = db.get_connection().createStatement()) {
            st.executeUpdate("INSERT INTO kafka_presets (preset_name, db_host, db_user, db_password) VALUES "
                    + "('old local', '127.0.0.1', 'u_shop', 'Site-Pw-2'), ('old remote', 'db.example.net', 'repl', 'Remote-Pw-3')");
        }
        DatabaseManager next = new DatabaseManager(url);
        check("the next start: the earlier preset for this machine loses its password",
                "".equals(next.getKafkaPreset("old local").optString("dbPassword")));
        check("  the one for another machine keeps it", "Remote-Pw-3".equals(next.getKafkaPreset("old remote").optString("dbPassword")));
        new ProcessBuilder("rm", "-rf", dir.toString()).start().waitFor();
    }

    /** A preset as the page's list gets it (list_presets), or an empty one. */
    static JSONObject listed(DatabaseManager db, String name) {
        for (Object o : db.listKafkaPresets())
            if (name.equals(((JSONObject) o).optString("presetName"))) return (JSONObject) o;
        return new JSONObject();
    }

    /** A connection to the VM's MySQL over TCP with a wrong password and the mode's URL: what stopped it. */
    static String attempt(String mode) {
        return attempt(mode, "127.0.0.1");
    }

    static String attempt(String mode, String host) {
        String url = ConnectorMysql.remoteUrl(host, 3306, "mysql", mode);
        try (java.sql.Connection c = java.sql.DriverManager.getConnection(url, "f11_nobody", "Wrong-Pw-0")) {
            return "CONNECTED";
        } catch (java.sql.SQLException e) {
            StringBuilder b = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause()) b.append(t.getClass().getSimpleName()).append(": ").append(t.getMessage()).append(" | ");
            return b.toString().replace('\n', ' ');
        }
    }

    static boolean passwordChecked(String r) { return r.contains("Access denied for user 'f11_nobody'"); }

    static boolean stoppedByTls(String r) {
        return !passwordChecked(r) && !r.equals("CONNECTED")
                && (r.contains("SSLHandshakeException") || r.contains("PKIX") || r.contains("certificat") || r.contains("identity"));
    }

    /** A name no certificate of the panel's has: the child JVM finds it at 127.0.0.1 in a hosts file of its own. */
    static final String OTHER_NAME = "not-in-the-certificate.test";

    static String child(Path jks, String pass, String mode) throws Exception {
        return child(jks, pass, mode, "127.0.0.1");
    }

    static String child(Path jks, String pass, String mode, String host) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path hosts = jks.resolveSibling("hosts");
        Files.writeString(hosts, "127.0.0.1 " + OTHER_NAME + "\n", StandardCharsets.UTF_8);
        Process p = new ProcessBuilder(java, "-Djavax.net.ssl.trustStore=" + jks, "-Djavax.net.ssl.trustStorePassword=" + pass,
                "-Djdk.net.hosts.file=" + hosts, "-cp", System.getProperty("java.class.path"), KafkaRemoteTlsTest.class.getName(),
                "child", mode, host)
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        int i = out.indexOf("RESULT ");
        return i < 0 ? out : out.substring(i + 7).trim();
    }

    static void live() throws Exception {
        System.out.println("\n== 3. Against the VM's MySQL over TCP, with a wrong password ==");
        Path ca = Path.of(org.daemoxcp.web.handlers.mysql.MysqlTlsFiles.MYSQL_SSL_DIR, "ca-cert.pem");
        if (!Files.isReadable(ca)) {
            System.out.println("  (no MySQL with the panel's TLS here: this part runs on the VM)");
            return;
        }
        String required = attempt("required");
        check("required: TLS with no check, and the password reaches the server (it says access denied): " + cut(required),
                passwordChecked(required));
        for (String m : new String[]{"verify_ca", "verify_identity"}) {
            String r = attempt(m);
            check(m + ", a CA Java does not trust: stopped at the handshake, the password never sent: " + cut(r), stoppedByTls(r));
        }
        Path dir = Files.createTempDirectory("kafka-remote-tls-trust-");
        try {
            Path jks = dir.resolve("trust.jks");
            byte[] rnd = new byte[12];
            new SecureRandom().nextBytes(rnd);
            String pass = HexFormat.of().formatHex(rnd);
            String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
            int k = new ProcessBuilder(keytool, "-importcert", "-noprompt", "-alias", "panelca", "-file", ca.toString(),
                    "-keystore", jks.toString(), "-storepass", pass, "-storetype", "JKS")
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
            check("a trust store with the panel's CA, for a JVM of its own", k == 0 && Files.isRegularFile(jks));
            String ca1 = child(jks, pass, "verify_ca");
            check("verify_ca with the CA trusted: past the handshake to the password (the check is the CA's): " + cut(ca1),
                    passwordChecked(ca1));
            // The name check, whatever certificate the VM has (the panel's self-signed ones name 127.0.0.1, ::1 and
            // localhost since MysqlSslDir.subjectAltName; one made before did not): a name it does not have, which
            // reaches the same MySQL, is refused at the handshake; 127.0.0.1 as the certificate says.
            String other = child(jks, pass, "verify_ca", OTHER_NAME);
            check("  the control: " + OTHER_NAME + " reaches the same MySQL (verify_ca: past the handshake): " + cut(other),
                    passwordChecked(other));
            String id2 = child(jks, pass, "verify_identity", OTHER_NAME);
            check("verify_identity with the CA trusted, to a name the certificate does not have: stopped at the handshake: " + cut(id2),
                    stoppedByTls(id2));
            boolean names = servedSan().contains("IP Address:127.0.0.1");
            String id1 = child(jks, pass, "verify_identity");
            check("verify_identity to 127.0.0.1, which the certificate " + (names ? "names: past the handshake" : "does not name: stopped")
                    + ": " + cut(id1), names ? passwordChecked(id1) : stoppedByTls(id1));
        } finally {
            new ProcessBuilder("rm", "-rf", dir.toString()).start().waitFor();
        }
    }

    /** The subjectAltName of the certificate MySQL serves on 3306 (openssl's STARTTLS for MySQL). */
    static String servedSan() throws Exception {
        Process p = new ProcessBuilder("/bin/sh", "-c", "echo | /usr/bin/openssl s_client -starttls mysql -connect 127.0.0.1:3306 2>/dev/null"
                + " | /usr/bin/openssl x509 -noout -ext subjectAltName 2>/dev/null").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out;
    }

    static String cut(String s) { return s.length() > 160 ? s.substring(0, 160) + "..." : s; }

    static void sources() throws Exception {
        System.out.println("\n== 4. In the sources ==");
        String k = "src/main/java/org/daemoxcp/web/handlers/kafka/";
        String api = Files.readString(Path.of(k + "KafkaApi.java")), jobs = Files.readString(Path.of(k + "KafkaJobs.java"));
        check("no site user's password added to a request any more", !api.contains("fillPanelUserPassword")
                && !jobs.contains("fillPanelUserPassword") && !api.contains("mysqlUserPassword(") && !jobs.contains("mysqlUserPassword("));
        String creation = Files.readString(Path.of(k + "ConnectorCreation.java"));
        int localAt = creation.indexOf("if (local) {\n            ks = DebeziumTls.keystore();"), userAt = creation.indexOf("DebeziumUser.create(name, database, ks.optString(\"issuer\", \"\"))"),
                givenAt = creation.indexOf("if (local) config = DebeziumTls.withKeystore(config, ks);");
        check("the panel's own CA and keystore only for this machine's MySQL (never verify_ca over the administrator's mode elsewhere),"
                + " always there (its own user requires Debezium's certificate): the keystore first, the user requiring its CA, then the configuration",
                creation.contains("boolean local = DebeziumUser.isLocal(host);") && localAt > 0 && userAt > localAt && givenAt > userAt
                        && !creation.contains("requireClient") && creation.indexOf("DebeziumTls.keystore()", userAt) < 0
                        && creation.indexOf("withKeystore(", givenAt + 40) < 0 && creation.indexOf("withKeystore(") == givenAt + 32);
        check("the connector's creation looks at the MySQL with the mode chosen, for the requirements and the tables",
                creation.contains("ConnectorMysql.checkMysqlRequirements(t.host(), t.port(), t.user(), t.password(), t.database(), t.sslMode());")
                        && creation.contains("ConnectorMysql.getTablesWithPrimaryKey(t.host(), t.port(), t.user(), t.password(), t.database(), t.sslMode());")
                        && creation.contains("Target target = new Target(host, port, user, password, database, sslMode);"));
        String mysql = Files.readString(Path.of(k + "ConnectorMysql.java"));
        check("the look uses the mode chosen, and nothing turns the check off",
                mysql.contains("String url = remoteUrl(host, port, database, sslMode);") && !mysql.contains("verifyServerCertificate=false")
                        && !mysql.contains("allowPublicKeyRetrieval=true"));
        String page = Files.readString(Path.of("src/main/resources/pages/kafka.html"));
        int r = page.indexOf("id=\"remoteSslMode\""), end = page.indexOf("</select>", r);
        String remote = r < 0 ? "" : page.substring(r, end);
        check("the page: another machine offers verify_identity (first), verify_ca, required, and no mode in clear",
                remote.indexOf("value=\"verify_identity\" selected") > 0 && remote.contains("value=\"verify_ca\"")
                        && remote.contains("value=\"required\"") && !remote.contains("value=\"disabled\"") && !remote.contains("value=\"preferred\""));
        check("  and says what each checks", page.contains("aria-describedby=\"remoteSslHelp\"") && page.contains("{{t:kafka.conn.sslRemoteHelp}}"));
    }
}
