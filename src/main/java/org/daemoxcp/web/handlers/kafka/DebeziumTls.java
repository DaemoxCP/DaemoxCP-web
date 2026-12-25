package org.daemoxcp.web.handlers.kafka;

import java.util.logging.Level;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.handlers.mysql.MysqlTlsFiles;
import org.json.JSONObject;

/**
 * Debezium's TLS: its own client certificate, keystore and truststore (root:kafka, their own password), and the
 * connectors of before moved to them at startup.
 *
 * <p>Split out of {@link KafkaEventStream} (CLASS-SPLIT.md, stage 3).
 */
public final class DebeziumTls {

    private DebeziumTls() {}


    /** Where Debezium's keystore and truststore live, root:kafka 0750 (ensureDebeziumJks). */
    static final String DEBEZIUM_TLS_DIR = "/usr/local/etc/kafka/debezium-ssl";
    public static final String DEBEZIUM_KEYSTORE = DEBEZIUM_TLS_DIR + "/debezium-keystore.jks";
    public static final String DEBEZIUM_TRUSTSTORE = DEBEZIUM_TLS_DIR + "/debezium-truststore.jks";

    /**
     * At startup, from KafkaAuth's start work, with the Kafka turn: the connectors that still use the keystore of before
     * (in MySQL's certificate folder, with the password written in the source) move to the new one, with the new
     * password. Once: after that, no connector names the old path. Until 19/12/2026 in a thread of its own, not counted
     * by StartWork and with no turn: it could write a connector's configuration over KafkaAuth's.
     */
    public static void migrateTls() {
        try {
            if (Main.dbManager == null || !Main.dbManager.isServiceInstalled("kafka")) return;
            // Connect not running: nothing to wait for with the Kafka turn held (KafkaConnectAtBoot looks at it, and takes the
            // turn to start it). Running, it is given ten minutes, and started again if it gives up meanwhile.
            if (!org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(20), "/usr/sbin/service", "kafka_connect", "status").success())
                return;
            java.util.List<String> names =
                    org.daemoxcp.web.system.KafkaConnectAtBoot.connectorsWithTurn(java.time.Duration.ofMinutes(10));
            if (names == null) return;
            String old = MysqlTlsFiles.MYSQL_SSL_DIR + "/debezium-keystore.jks";
            java.util.List<String> toMove = new java.util.ArrayList<>();
            for (String n : names)
                if (old.equals(org.daemoxcp.web.system.KafkaConnect.config(n).optString("database.ssl.keystore"))) toMove.add(n);
            if (toMove.isEmpty()) return;
            if (!ensureDebeziumJks()) {
                KafkaEventStream.LOGGER.warning("[DebeziumTls] the new keystore could not be made: the connectors keep the old one");
                return;
            }
            String pass = debeziumJksPassword();
            int moved = 0;
            for (String n : toMove) {
                JSONObject c = org.daemoxcp.web.system.KafkaConnect.config(n);
                c.put("database.ssl.keystore", DEBEZIUM_KEYSTORE).put("database.ssl.keystore.password", pass)
                 .put("database.ssl.keystore.key.password", pass)
                 .put("database.ssl.truststore", DEBEZIUM_TRUSTSTORE).put("database.ssl.truststore.password", pass);
                if (org.daemoxcp.web.system.KafkaConnect.putJson(org.daemoxcp.web.system.KafkaConnect.connectorPath(n, "/config"),
                        c.toString()).ok()) moved++;
                else KafkaEventStream.LOGGER.warning("[DebeziumTls] connector " + n + " not moved to the new keystore");
            }
            KafkaEventStream.LOGGER.info("[DebeziumTls] DONE: " + moved + " of " + toMove.size() + " connectors use the keystore in "
                    + DEBEZIUM_TLS_DIR + " (root:kafka, 0640, its own password)");
        } catch (Throwable e) {
            KafkaEventStream.LOGGER.warning("[DebeziumTls] not done at this start: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Debezium's keystore and truststore for a new connector, made if needed: their paths and password, the certificate's
     * subject and its CA's (what the connector's MySQL user requires, DebeziumUser.clause), or null when they could not be
     * made. Root's work (MySQL's CA key, root:kafka files): the work part asks root for it (WorkOps "debezium_keystore",
     * ROOT-REDUCTION.md stage 4b).
     */
    public static JSONObject keystore() {
        if (org.daemoxcp.web.util.Shell.inWorkPart()) {
            try {
                return org.daemoxcp.web.system.WorkOps.call("debezium_keystore", null);
            } catch (java.io.IOException e) {
                KafkaEventStream.LOGGER.warning("[DebeziumTls] the keystore not made by the root part: " + e.getMessage());
                return null;
            }
        }
        if (!ensureDebeziumJks()) return null;
        String issuer = org.daemoxcp.web.system.MysqlAccountCert.caSubject();
        if (issuer == null) {
            KafkaEventStream.LOGGER.warning("[DebeziumTls] the subject of MySQL's CA not read: no connector's user can require Debezium's certificate");
            return null;
        }
        return new JSONObject().put("keystore", DEBEZIUM_KEYSTORE).put("truststore", DEBEZIUM_TRUSTSTORE)
                .put("password", debeziumJksPassword()).put("subject", org.daemoxcp.web.system.DebeziumUser.CERT_SUBJECT)
                .put("issuer", issuer);
    }

    /**
     * A connector's configuration giving Debezium's certificate on this machine's MySQL, and checking MySQL's with the
     * panel's CA (verify_ca: the name is not checked, the connector connects to 127.0.0.1): a copy, the keystore's answer
     * in it. Pure.
     */
    public static JSONObject withKeystore(JSONObject config, JSONObject ks) {
        String pass = ks.getString("password");
        return new JSONObject(config.toString()).put("database.ssl.mode", "verify_ca")
                .put("database.ssl.keystore", ks.getString("keystore")).put("database.ssl.keystore.password", pass)
                .put("database.ssl.keystore.key.password", pass)
                .put("database.ssl.truststore", ks.getString("truststore")).put("database.ssl.truststore.password", pass);
    }

    /** Whether a configuration already gives Debezium's keystore and truststore with their password, MySQL checked. Pure. */
    public static boolean presents(JSONObject config, String password) {
        String mode = config.optString("database.ssl.mode");
        return password != null && !password.isEmpty() && ("verify_ca".equals(mode) || "verify_identity".equals(mode))
                && DEBEZIUM_KEYSTORE.equals(config.optString("database.ssl.keystore"))
                && DEBEZIUM_TRUSTSTORE.equals(config.optString("database.ssl.truststore"))
                && password.equals(config.optString("database.ssl.keystore.password"))
                && password.equals(config.optString("database.ssl.keystore.key.password"))
                && password.equals(config.optString("database.ssl.truststore.password"));
    }

    // ---------- The CA in use (30/11/2026) ----------
    //
    // ensureDebeziumJks remade Debezium's certificate only when a connector was created: a new CA from the SSL page left
    // Debezium's certificate and truststore of the old CA, and MySQL refused it (measured on the VM: "Lost connection"
    // with clients/debezium's certificate after the CA was made again, until a connector was created). Now at every
    // change of the CA (MysqlTlsActions.configureMysqlSsl) and at every start: when Debezium has a keystore (it connects
    // with TLS) and its certificate is not of the CA in use, it is made again with the keystore and the truststore, and
    // the connectors that use them restarted, so that they connect again with them.

    /** Where the keystore and MySQL's certificates are looked for; a test points them elsewhere. */
    static String keystoreFile = DEBEZIUM_KEYSTORE;
    static String sslDir = MysqlTlsFiles.MYSQL_SSL_DIR;
    /** The connectors (null when Connect does not answer), a connector's configuration, its restart; tests replace them. */
    static java.util.function.Supplier<java.util.List<String>> connectorNames = org.daemoxcp.web.system.KafkaConnect::connectors;
    static java.util.function.Function<String, JSONObject> connectorConfig = org.daemoxcp.web.system.KafkaConnect::config;
    static java.util.function.Predicate<String> restartConnector = n -> org.daemoxcp.web.system.KafkaConnect.post(
            org.daemoxcp.web.system.KafkaConnect.connectorPath(n, "/restart?includeTasks=true"), "").ok();
    static java.util.function.BooleanSupplier remake = DebeziumTls::ensureDebeziumJks;
    static java.util.function.BooleanSupplier ourCa = org.daemoxcp.web.system.MysqlCrl::ourCa;
    static java.time.Duration pause = java.time.Duration.ofSeconds(3);

    /**
     * True when Debezium has a keystore and its certificate is missing, not of the CA in use, of another subject than
     * the one the connectors' users require, or revoked.
     */
    static boolean staleCa() {
        if (!java.nio.file.Files.isRegularFile(java.nio.file.Path.of(keystoreFile), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
        java.nio.file.Path ssl = java.nio.file.Path.of(sslDir);
        java.nio.file.Path cert = ssl.resolve("clients/debezium/debezium-cert.pem");
        if (!java.nio.file.Files.isRegularFile(cert, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return true;
        return !opensslVerifyCert(ssl.resolve("ca-cert.pem").toString(), cert.toString())
                || !org.daemoxcp.web.system.DebeziumUser.CERT_SUBJECT.equals(subjectOf(cert.toString()))
                || org.daemoxcp.web.system.MysqlCrl.revoked().contains(org.daemoxcp.web.system.MysqlCrl.serialOf(cert));
    }

    /**
     * Debezium's certificate, keystore and truststore of the CA in use, and its connectors restarted with them: what was
     * done, or null when there was nothing to do. Only with the panel's own CA, whose key signs the certificate.
     */
    public static String ensureCurrentCa() throws InterruptedException {
        if (!staleCa()) return null;
        if (!ourCa.getAsBoolean())
            return "NOT remade: Debezium's certificate is not of the CA in use, and the CA was imported (its key is not here to sign one)";
        if (!remake.getAsBoolean()) return "NOT remade: Debezium's certificate could not be made with the CA in use (see the warning above)";
        return "DONE: Debezium's client certificate, keystore and truststore made with the CA in use; " + restartConnectors();
    }

    /** The connectors that use Debezium's keystore restarted, with the Kafka turn; what was done. */
    static String restartConnectors() throws InterruptedException {
        java.util.List<String> names = connectorNames.get();
        if (names == null) return "Kafka Connect not answering: its connectors read the new keystore when they connect again";
        java.util.List<String> using = new java.util.ArrayList<>();
        for (String n : names) if (DEBEZIUM_KEYSTORE.equals(connectorConfig.apply(n).optString("database.ssl.keystore"))) using.add(n);
        if (using.isEmpty()) return "no connector uses it";
        String turn = "debezium-ca-" + System.nanoTime();
        boolean taken = false;
        for (int i = 0; i < 40 && !(taken = org.daemoxcp.web.system.KafkaOperation.take(turn,
                org.daemoxcp.web.i18n.I18n.tr("server.kafka.turn.debeziumCa")) == null); i++)
            Thread.sleep(Math.max(1, pause.toMillis()));
        if (!taken) return "connectors NOT restarted, another Kafka operation kept the turn (restart them: " + String.join(", ", using) + ")";
        try {
            java.util.List<String> failed = new java.util.ArrayList<>();
            for (String n : using) if (!restartConnector.test(n)) failed.add(n);
            return failed.isEmpty() ? "connectors restarted: " + String.join(", ", using)
                    : "connectors restarted: " + (using.size() - failed.size()) + " of " + using.size() + ", NOT " + String.join(", ", failed);
        } finally {
            org.daemoxcp.web.system.KafkaOperation.release(turn);
        }
    }

    /** ensureCurrentCa in its own thread, its outcome in the log (after a new CA from the SSL page, and at every start). */
    public static void ensureCurrentCaInBackground(String when) {
        org.daemoxcp.web.system.StartWork.start("debezium-ca", () -> {
            try {
                String r = ensureCurrentCa();
                if (r == null) return;
                if (r.startsWith("NOT") || r.contains("NOT ")) KafkaEventStream.LOGGER.warning("[DebeziumTls] " + when + ": " + r);
                else KafkaEventStream.LOGGER.info("[DebeziumTls] " + when + ": " + r);
            } catch (Throwable e) {
                KafkaEventStream.LOGGER.warning("[DebeziumTls] " + when + ": the CA not checked: " + e.getClass().getSimpleName());
            }
        });
    }

    /** Their password: random, in the panel's secrets file (it was the constant "debezium-panel-ssl"). */
    public static String debeziumJksPassword() { return org.daemoxcp.web.security.PanelSecrets.debeziumTlsPassword(); }

    /** How long each step of the stores (install, openssl pkcs12, keytool, chown, chmod) may run. */
    private static final java.time.Duration STEP = java.time.Duration.ofSeconds(30);

    /** The one-line subject of a certificate, as OpenSSL (and MySQL) print it; null when it cannot be read. */
    private static String subjectOf(String certPath) {
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(15), "/usr/bin/openssl", "x509",
                "-noout", "-subject", "-nameopt", "compat", "-in", certPath);
        return r.success() ? r.outputTrim().replaceFirst("^subject=\\s*", "") : null;
    }

    /** true if the certificate can be verified with the given CA (openssl verify). */
    private static boolean opensslVerifyCert(String caPath, String certPath) {
        return org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(15), "/usr/bin/openssl", "verify", "-CAfile", caPath, certPath).success();
    }

    /**
     * Ensures Debezium JKS keystore and truststore exist.
     * Generates a dedicated "debezium" client cert if needed, converts PEM→JKS.
     * Static on purpose: KafkaApi also uses it when it creates a connector from the preset. Synchronized: a connector's
     * creation and a new CA (ensureCurrentCa) may both make the files at once.
     */
    static synchronized boolean ensureDebeziumJks() {
        String sslDir = MysqlTlsFiles.MYSQL_SSL_DIR;
        String clientDir = sslDir + "/clients/debezium";
        String keyPath   = clientDir + "/debezium-key.pem";
        String reqPath   = clientDir + "/debezium-req.pem";
        String certPath  = clientDir + "/debezium-cert.pem";
        // The keystore and truststore in a folder of their own, root:kafka 0750 with files 0640: Kafka Connect
        // (user kafka) reads them, nobody else. Until 26/11/2026 they were 0644 in MySQL's certificate folder,
        // opened to everyone with o+x, with a password written in the source: any local user could take the
        // client key.
        String p12Path   = DEBEZIUM_TLS_DIR + "/debezium-client.p12";
        String ksPath    = DEBEZIUM_KEYSTORE;
        String tsPath    = DEBEZIUM_TRUSTSTORE;
        String caPath    = sslDir + "/ca-cert.pem";
        String jksPass   = org.daemoxcp.web.security.PanelSecrets.debeziumTlsPassword();
        // The password goes to openssl and keytool in a file only root reads (in the clients' folder, 0700), never on
        // their command line, which every user of the machine can read with ps (root inventory of 28/11/2026).
        java.nio.file.Path passFile = java.nio.file.Path.of(clientDir, "debezium-store.pass");
        // Root writes in MySQL's folder only once nobody else can write there (MysqlSslDir, as the SSL page's writers do).
        if (!org.daemoxcp.web.system.MysqlSslDir.secureQuietly()) return false;
        try {
            // 1. (Re)generates the Debezium client cert if it is MISSING or if it can no longer be
            //    verified with the CURRENT CA. Typical case: the CA was regenerated → a cert signed by the
            //    old CA makes the TLS handshake fail on the server side ("Communications link failure").
            //    Regenerating it from the current CA, the JKS are then rebuilt (steps 2-4) consistently.
            // Since 19/12/2026 also its subject, which the connectors' users require (a certificate of before, or of the
            // old panel, may name another), and not revoked: either way MySQL would refuse it.
            boolean certValid = new java.io.File(certPath).exists() && new java.io.File(keyPath).exists()
                    && opensslVerifyCert(caPath, certPath) && org.daemoxcp.web.system.DebeziumUser.CERT_SUBJECT.equals(subjectOf(certPath))
                    && !org.daemoxcp.web.system.MysqlCrl.revoked().contains(org.daemoxcp.web.system.MysqlCrl.serialOf(java.nio.file.Path.of(certPath)));
            if (!certValid) {
                new java.io.File(clientDir).mkdirs();
                // 128 random bits (MysqlCerts.newSerial): a CRL revokes by serial, and a user's certificate must not share it.
                String serial = org.daemoxcp.web.system.MysqlCerts.newSerial();
                String[][] cmds = {
                    {"/usr/bin/openssl","genrsa","-out",keyPath,"4096"},
                    {"/usr/bin/openssl","req","-new","-key",keyPath,"-out",reqPath,"-subj",org.daemoxcp.web.system.DebeziumUser.CERT_SUBJECT},
                    {"/usr/bin/openssl","x509","-req","-in",reqPath,"-days",MysqlTlsFiles.CERT_VALIDITY_DAYS,
                        "-CA",caPath,"-CAkey",sslDir+"/ca-key.pem",
                        "-set_serial",serial,"-out",certPath}
                };
                for (String[] cmd : cmds) {
                    if (!org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(60), cmd).success()) {
                        KafkaEventStream.LOGGER.warning("ensureDebeziumJks: cert generation failed at: " + cmd[0] + " " + cmd[1]);
                        return false;
                    }
                }
                new java.io.File(reqPath).delete();
                KafkaEventStream.LOGGER.info("Debezium client cert generated");
            }
            new java.io.File(clientDir).mkdirs();
            java.nio.file.Files.deleteIfExists(passFile);
            java.nio.file.Files.createFile(passFile, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
            java.nio.file.Files.writeString(passFile, jksPass);
            // 2. PEM → PKCS12
            if (!org.daemoxcp.web.util.Shell.run(STEP, "install", "-d", "-o", "root", "-g", "kafka", "-m", "750", DEBEZIUM_TLS_DIR).success()) {
                KafkaEventStream.LOGGER.warning("ensureDebeziumJks: " + DEBEZIUM_TLS_DIR + " not created");
                return false;
            }
            if (!org.daemoxcp.web.util.Shell.run(STEP, "/usr/bin/openssl","pkcs12","-export",
                "-in",certPath,"-inkey",keyPath,"-out",p12Path,
                "-name","debezium-client","-passout","file:"+passFile).success()) {
                KafkaEventStream.LOGGER.warning("ensureDebeziumJks: pkcs12 export failed");
                return false;
            }
            // 3. PKCS12 → JKS keystore
            new java.io.File(ksPath).delete();
            if (!org.daemoxcp.web.util.Shell.run(STEP, "keytool","-importkeystore",
                "-srckeystore",p12Path,"-srcstoretype","PKCS12","-srcstorepass:file",passFile.toString(),
                "-destkeystore",ksPath,"-deststorepass:file",passFile.toString(),"-noprompt").success()) {
                KafkaEventStream.LOGGER.warning("ensureDebeziumJks: keytool importkeystore failed");
                return false;
            }
            // 4. Truststore with CA
            new java.io.File(tsPath).delete();
            if (!org.daemoxcp.web.util.Shell.run(STEP, "keytool","-importcert","-alias","mysql-ca",
                "-file",caPath,"-keystore",tsPath,"-storepass:file",passFile.toString(),"-noprompt").success()) {
                KafkaEventStream.LOGGER.warning("ensureDebeziumJks: keytool importcert failed");
                return false;
            }
            new java.io.File(p12Path).delete();
            // Kafka Connect (group kafka) reads them, nobody else.
            // Their answers read: until 18/12/2026 nobody looked, and they had no time limit.
            if (!org.daemoxcp.web.util.Shell.run(STEP, "chown", "root:kafka", ksPath, tsPath).success()
                    || !org.daemoxcp.web.util.Shell.run(STEP, "chmod", "640", ksPath, tsPath).success()) {
                KafkaEventStream.LOGGER.warning("ensureDebeziumJks: the stores' owner or rights not set");
                return false;
            }
            // The copies of before, in MySQL's folder, go. The folder's own rights are MysqlSslDir's: until 30/11/2026
            // this removed o+x from it every time, which the owner's choice on the SSL page gives (the client bundle for
            // every local user), and the SQL import no longer found the client certificate (seen on the VM, stage 4b).
            new java.io.File(sslDir + "/debezium-keystore.jks").delete();
            new java.io.File(sslDir + "/debezium-truststore.jks").delete();
            new java.io.File(sslDir + "/debezium-client.p12").delete();
            KafkaEventStream.LOGGER.info("Debezium JKS keystore/truststore ready in " + DEBEZIUM_TLS_DIR);
            return true;
        } catch (Exception e) {
            KafkaEventStream.LOGGER.log(Level.WARNING, "ensureDebeziumJks error", e);
            return false;
        } finally {
            try { java.nio.file.Files.deleteIfExists(passFile); } catch (java.io.IOException ignored) { }
        }
    }
}
