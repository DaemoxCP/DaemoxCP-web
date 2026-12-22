package org.daemoxcp.web.security;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.SSLWebServer;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.regex.Pattern;
import org.daemoxcp.web.webserver.HealthCheck;

/**
 * The two secrets the panel used to demand already written: the MySQL root password and
 * the certificate it presents itself with.
 *
 * What has to be tested here, and that compiling would not tell:
 *  - the first password is GENERATED, and once generated it never changes again: if it changed
 *    at every start, the one written in the file and the one set in MySQL would no longer be
 *    the same and the panel could no longer open the database;
 *  - the generated password contains no characters that would break it where it really ends
 *    up: inside IDENTIFIED BY '...' in the installation script, and inside the menu form,
 *    which has its own whitelist (r4). A password that the generator produces and the form
 *    rejects is a panel that cannot be saved;
 *  - the generated certificate is not "a file that looks like a PEM": the real panel must
 *    load it and a real TLS connection must be made with it. Here an SSLWebServer starts with
 *    that pair and the test talks to it, trusting only that certificate and with the name
 *    check on;
 *  - the SAN is checked separately, inside the certificate. The connection is not enough: when
 *    we tried removing it, the connection still succeeded, because Java's verifier falls back
 *    on the CN. A modern browser does not: without a SAN it refuses, and we would be back to a
 *    panel unreachable for another reason. Two checks because they are two different things.
 *
 * It is run from any empty folder (it creates its own database/ and config/):
 *   java -cp "tests:&lt;dir&gt;/daemoxcp-web.jar" org.daemoxcp.web.security.FirstSecretsTest
 */
public class FirstSecretsTest {

    static int failed = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /**
     * The whitelist of the "Modify Data" form (ModifyData.PASSWORD_PATTERN), copied here on
     *  purpose: if one of the two changes without the other, this test says so.
     */
    static final Pattern FORM = Pattern.compile("^[a-zA-Z0-9!@#$%^&*()_+\\-=\\[\\]{}|;:,.?]{4,128}$");

    /** The file's identity on its file system (device and inode): a file put in place over it has another. */
    static Object fileKey(Path p) throws java.io.IOException {
        return Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
    }

    public static void main(String[] args) throws Exception {
        // The console texts in English: the hidden-arguments line below is compared by its key.
        org.daemoxcp.web.i18n.I18n.setProcessLanguage("en");
        Path dir = Files.createTempDirectory("secrets");
        PanelSecrets.dir = dir.resolve("config");
        PanelCertificate.dir = dir.resolve("config");
        PanelSecrets.reset();

        OUT.println("\n== The first MySQL root password ==");
        check("at the start it is not there", PanelSecrets.mysqlRootPassword().isEmpty());
        String generated = PanelSecrets.ensureMysqlRootPassword();
        check("afterwards it is there and is 28 long", generated.length() == 28);
        check("the second call returns THE SAME one, not a new one",
                generated.equals(PanelSecrets.ensureMysqlRootPassword()));
        PanelSecrets.reset();
        check("read again from the file it is still that one", generated.equals(PanelSecrets.mysqlRootPassword()));
        check("a password written by hand is not replaced", written());
        check("the file is readable only by root",
                permissionsOf(PanelSecrets.dir.resolve("panel-secrets.properties")).equals("rw-------"));

        OUT.println("\n== A value that changes nothing leaves the file as it is ==");
        // Every write puts a new file in place (a temporary one, moved over the old): the same file afterwards is no
        // write. Until 18/12/2026 the same value, or the removal of one that was not there, wrote it again.
        Path secretsFile = PanelSecrets.dir.resolve("panel-secrets.properties");
        Object before = fileKey(secretsFile);
        String root = PanelSecrets.mysqlRootPassword();
        PanelSecrets.setMysqlRootPassword(root);
        check("the same value again: the file not written again", before.equals(fileKey(secretsFile)));
        PanelSecrets.setSmtpPassword("");
        check("the removal of a value that is not there: the file not written again",
                before.equals(fileKey(secretsFile)));
        PanelSecrets.setSmtpPassword("Smtp-test-1");
        Object afterSet = fileKey(secretsFile);
        check("a new value: the file written, the value there", !before.equals(afterSet)
                && "Smtp-test-1".equals(PanelSecrets.smtpPassword()));
        PanelSecrets.setSmtpPassword("");
        check("and its removal: the file written again, the value gone", !afterSet.equals(fileKey(secretsFile))
                && PanelSecrets.smtpPassword().isEmpty());
        PanelSecrets.reset();
        check("read again from the file: the root password the same, no SMTP password",
                root.equals(PanelSecrets.mysqlRootPassword()) && PanelSecrets.smtpPassword().isEmpty());

        OUT.println("\n== The password does not break where it ends up ==");
        // A thousand draws, not one: a character that comes out rarely and breaks everything only
        // shows on the day it comes out.
        boolean quotes = false, slashes = false, spaces = false, outsideSet = false, distinct = false;
        String first = PanelSecrets.newPassword(28);
        for (int i = 0; i < 1000; i++) {
            String p = PanelSecrets.newPassword(28);
            if (p.indexOf('\'') >= 0 || p.indexOf('"') >= 0 || p.indexOf('`') >= 0) quotes = true;
            if (p.indexOf('\\') >= 0) slashes = true;
            if (p.chars().anyMatch(Character::isWhitespace)) spaces = true;
            if (!FORM.matcher(p).matches()) outsideSet = true;
            if (!p.equals(first)) distinct = true;
        }
        check("never single quotes, double quotes or backticks: they do not break IDENTIFIED BY '...'", !quotes);
        check("never the backslash: MySQL would take it for an escape", !slashes);
        check("never spaces", !spaces);
        check("always accepted by the form whitelist (r4)", !outsideSet);
        check("it is not always the same", distinct);

        OUT.println("\n== The password does not end up on standard output ==");
        // executeScript printed "Arguments: ..." with the MySQL root password inside, which
        // is the first argument of the installation script. Started by the service, that
        // standard output is a file: the database password ended up written on disk.
        Path script = dir.resolve("nothing.sh");
        Files.writeString(script, "#!/bin/sh\nexit 0\n");
        script.toFile().setExecutable(true);
        String secret = "Secret-Not-To-Print-9";
        java.util.Map<String, String> secrets = java.util.Map.of("DAEMOXCP_TEST_SECRET", secret);
        check("with executeScriptWithSecrets the password does not appear",
                !printedBy(() -> Main.executeScriptWithSecrets(script.toString(), "test", secrets)).contains(secret));
        check("and it says there is a secret, in the environment",
                printedBy(() -> Main.executeScriptWithSecrets(script.toString(), "test", secrets))
                        .contains(org.daemoxcp.web.i18n.I18n.tr("console.run.secretsHidden", java.util.Map.of("n", "1")).trim()));
        // Until 29/11/2026 the secret was the script's first argument, which ps shows to every user (L1).
        Path seen = dir.resolve("seen.txt");
        Path tell = dir.resolve("tell.sh");
        Files.writeString(tell, "#!/bin/sh\nprintf '%s|%s' \"$#\" \"${DAEMOXCP_TEST_SECRET}\" > '" + seen + "'\n");
        printedBy(() -> Main.executeScriptWithSecrets(tell.toString(), "test", secrets));
        check("the script gets the secret in its environment and no argument at all",
                Files.exists(seen) && Files.readString(seen).equals("0|" + secret));
        check("the arguments that are not secrets are still shown",
                printedBy(() -> Main.executeScript(script.toString(), "test", "/home/panel/admin_pages/")).contains("/home/panel/admin_pages/"));

        OUT.println("\n== The certificate's alternative name (SAN) ==");
        check("an IP address goes as IP:", PanelCertificate.san("192.0.2.10").startsWith("IP:192.0.2.10"));
        check("a name goes as DNS:", PanelCertificate.san("panel.example.com").startsWith("DNS:panel.example.com"));
        check("localhost is always there, because that is how one connects from the machine",
                PanelCertificate.san("panel.example.com").contains("DNS:localhost")
                && PanelCertificate.san("panel.example.com").contains("IP:127.0.0.1"));
        check("localhost is not repeated", PanelCertificate.san("localhost").indexOf("localhost")
                == PanelCertificate.san("localhost").lastIndexOf("localhost"));

        OUT.println("\n== The generated certificate, loaded by the real panel ==");
        PanelCertificate.Pair pair = PanelCertificate.generate("localhost");
        if (pair == null) {
            check("openssl generated the pair", false);
        } else {
            check("it is a certificate", pair.certificate().contains("-----BEGIN CERTIFICATE-----"));
            check("and a PKCS#8 private key", pair.key().contains("-----BEGIN PRIVATE KEY-----"));
            X509Certificate x = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new java.io.ByteArrayInputStream(pair.certificate().getBytes(StandardCharsets.UTF_8)));
            check("valid for " + PanelCertificate.DAYS + " days, not already expired",
                    x.getNotAfter().after(new java.util.Date()));
            check("the SAN is really inside the certificate",
                    x.getSubjectAlternativeNames() != null && !x.getSubjectAlternativeNames().isEmpty());
            check("the key does not stay on disk in clear",
                    Files.list(PanelCertificate.dir).noneMatch(f -> f.getFileName().toString().startsWith("panel-tls-")));

            // The panel loads it and the test talks to it over TLS, trusting only this
            // certificate and without turning off the name check. Careful: this
            // connection does NOT test the SAN — measured, Java falls back on the CN and passes
            // anyway. The SAN is tested by the check above.
            Main.dbManager = new DatabaseManager();
            if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
            int port = freePort();
            SSLWebServer server = null;
            PrintStream out = System.out;
            try {
                System.setOut(new PrintStream(java.io.OutputStream.nullOutputStream()));
                server = new SSLWebServer(port, pair.certificate(), pair.key());
                server.addContext("/health", org.daemoxcp.web.webserver.Access.PUBLIC, new HealthCheck());
                server.start();
            } finally {
                System.setOut(out);
            }
            check("the panel accepts the pair and starts listening", server != null);

            HttpsURLConnection c = (HttpsURLConnection) URI.create("https://localhost:" + port + "/health").toURL().openConnection();
            c.setSSLSocketFactory(trusting(x).getSocketFactory());   // no hostname verifier turned off
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            String response = new String(c.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            check("TLS connection succeeded with the name check on: " + response.substring(0, Math.min(30, response.length())),
                    c.getResponseCode() == 200 && response.contains("\"status\":\"ok\""));
            c.disconnect();
            server.stop(0);
        }

        OUT.println(failed == 0 ? "\nALL GREEN" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /** A password set by hand must not be replaced by a generated one. */
    static boolean written() {
        PanelSecrets.setMysqlRootPassword("ChosenByMe-1");
        return "ChosenByMe-1".equals(PanelSecrets.ensureMysqlRootPassword());
    }

    /** A TLS context that trusts only that certificate: the name is really checked. */
    static SSLContext trusting(X509Certificate cert) throws Exception {
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setCertificateEntry("panel", cert);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /** What a piece of code writes to System.out, so that we can look inside it. */
    static String printedBy(Runnable r) {
        PrintStream realOut = System.out;
        java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            r.run();
        } finally {
            System.setOut(realOut);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    static String permissionsOf(Path p) {
        try {
            return java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
        } catch (Exception e) {
            return "";
        }
    }
}
