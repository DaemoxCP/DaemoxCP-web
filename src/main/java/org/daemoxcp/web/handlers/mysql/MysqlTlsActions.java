package org.daemoxcp.web.handlers.mysql;

import java.nio.charset.StandardCharsets;
import java.util.logging.Level;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.handlers.kafka.KafkaApi;
import org.daemoxcp.web.handlers.kafka.KafkaCall;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * MySQL's TLS, the MySQL SSL page's actions: the configuration and its options, and what the parts share (the
 * configuration written to my.cnf and to the users, a certificate's expiry and its check against the CA). The parts:
 * {@link MysqlTlsServerCert} (the server's certificate, always the panel's CA's), {@link MysqlTlsClientCert} (the client's certificate and its rights),
 * {@link MysqlTlsDiagnostics}. Answered on /kafka_api, where the page has always sent them, with the same permissions
 * as the page.
 *
 * <p>Actions of {@link org.daemoxcp.web.handlers.kafka.KafkaApi}, answered from its table (CLASS-SPLIT.md, stages 3
 * and 4).
 */
public final class MysqlTlsActions {

    private MysqlTlsActions() {}

    /** The modes the page offers: TLS required on the network, or offered. */
    static final java.util.Set<String> MODES = java.util.Set.of("required", "optional");

    /**
     * What putting the TLS settings in use did: whether MySQL restarted (answered 0), and how many users were left without
     * the client certificate's requirement asked (-1: not looked at, MySQL's root password not read or MySQL not reached).
     */
    public record Applied(boolean restarted, int usersLeft) {}

    /** Puts the TLS settings in use (configureMysqlSsl). */
    interface Apply { Applied run(String sslMode, int verifyServer, int requireClient); }

    /** configureMysqlSsl, or a test's in its place: a test never restarts the VM's MySQL or changes its users. */
    static volatile Apply apply = MysqlTlsActions::configureMysqlSsl;

    /**
     * The action "get_mysql_ssl_config": the settings, the certificates' paths and their expiry ("" when not known), and
     * the CA's certificate, which clients from outside check MySQL with (a public certificate; "" when not read).
     */
    public static JSONObject actionGetMysqlSslConfig(KafkaCall call) throws Exception {
        JSONObject sslCfg = Main.dbManager.getMysqlSslConfigDb();
        String dir = MysqlTlsFiles.sslDir();
        sslCfg.put("caCertPath", dir + "/ca-cert.pem");
        sslCfg.put("serverCertPath", dir + "/server-cert.pem");
        sslCfg.put("caExpiry", expiry(java.nio.file.Path.of(dir, "ca-cert.pem")));
        sslCfg.put("serverExpiry", expiry(java.nio.file.Path.of(dir, "server-cert.pem")));
        sslCfg.put("caPem", caPem(java.nio.file.Path.of(dir, "ca-cert.pem")));
        return sslCfg.put("success", true);
    }

    /**
     * The CA's certificate as the page gives it, its first certificate only, normalized: "" when it is not there, is a
     * link, is larger than a PEM file or is not a certificate (nothing else in the file, a key above all, ever goes out).
     */
    static String caPem(java.nio.file.Path p) {
        try {
            if (!java.nio.file.Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || java.nio.file.Files.size(p) > org.daemoxcp.web.security.PemTls.MAX_FILE)
                return "";
            String text = java.nio.file.Files.readString(p, StandardCharsets.UTF_8);
            int b = text.indexOf("-----BEGIN CERTIFICATE-----"), e = text.indexOf("-----END CERTIFICATE-----");
            if (b < 0 || e < b) return "";
            java.security.cert.X509Certificate ca = org.daemoxcp.web.security.PemTls.certificates(
                    text.substring(b, e + "-----END CERTIFICATE-----".length())).get(0);
            String body = java.util.Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(ca.getEncoded());
            return "-----BEGIN CERTIFICATE-----\n" + body + "\n-----END CERTIFICATE-----\n";
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.FINE, "The CA's certificate not read: " + p, e);
            return "";
        }
    }

    /** 0 or 1 as a JSON number, or null: a word, a boolean, a text or another number is not one. */
    static Integer zeroOrOne(Object o) {
        return o instanceof Integer i && (i == 0 || i == 1) ? i : null;
    }

    /**
     * The action "set_mysql_ssl_options". Every value as it came, refused (400) when it is not one, nothing saved (rule
     * r4): until 06/12/2026 a mode that was not "optional" became "required", a verification or a requirement that was not
     * a number became 0, an empty port 3306, and the port and the address were trimmed. Only a change of the mode or of
     * the client certificate's requirement is put in use (the port and the verification are what the page tells the
     * clients); MySQL not restarting with it is 500, said, never "saved and restarted". A line in the audit log (r22).
     */
    public static JSONObject actionSetMysqlSslOptions(KafkaCall call) throws Exception {
        JSONObject request = call.request();
        JSONObject response = call.response();
        if (!(request.opt("sslMode") instanceof String mode) || !MODES.contains(mode))
            return KafkaApi.refuse(response, 400, I18n.tr("server.mysqlSsl.modeBad"));
        Integer verify = zeroOrOne(request.opt("verifyServer"));
        if (verify == null) return KafkaApi.refuse(response, 400, I18n.tr("server.mysqlSsl.verifyBad"));
        Integer require = zeroOrOne(request.opt("requireClient"));
        if (require == null) return KafkaApi.refuse(response, 400, I18n.tr("server.mysqlSsl.requireBad"));
        if (!(request.opt("port") instanceof String port) || !port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535)
            return KafkaApi.refuse(response, 400, I18n.tr("server.mysqlSsl.portBad"));
        String host = request.opt("publicHost") instanceof String h ? (h.isEmpty() ? "" : org.daemoxcp.web.util.HostLiteral.field(h)) : null;
        if (host == null) return KafkaApi.refuse(response, 400, I18n.tr("server.mysqlSsl.hostBad"));
        JSONObject before = Main.dbManager.getMysqlSslConfigDb();
        boolean inUse = !mode.equals(before.optString("sslMode", "required")) || require != before.optInt("requireClient", 0);
        if (!Main.dbManager.updateMysqlSslConfigDb(host, mode, verify, require, before.optString("certType", "selfsigned"),
                before.optString("domain", ""), port))
            return KafkaApi.refuse(response, 500, I18n.tr("server.mysqlSsl.saveError"));
        Applied applied = inUse ? apply.run(mode, verify, require) : null;
        KafkaApi.audit(call, "MYSQL_TLS_OPTIONS_SET", "mode=" + mode + " verifyServer=" + verify + " requireClient=" + require
                + " port=" + port + " publicHost=" + (host.isEmpty() ? "-" : host) + " " + auditOf(applied));
        return answered(response, applied, "server.mysqlSsl.saved");
    }

    /** What putting the settings in use did, for the audit log: "restarted=yes usersLeft=0", or "nothing to restart". */
    static String auditOf(Applied applied) {
        return applied == null ? "nothing to restart"
                : "restarted=" + (applied.restarted() ? "yes" : "no") + " usersLeft=" + applied.usersLeft();
    }

    /**
     * The answer once the settings were saved: MySQL not restarting 500 (saved, not in use: said so), otherwise the
     * message (reconfigured when put in use), with the users left as they were, if any.
     */
    static JSONObject answered(JSONObject response, Applied applied, String savedKey) {
        if (applied != null && !applied.restarted()) return KafkaApi.refuse(response, 500, I18n.tr("server.mysqlSsl.savedNoRestart"));
        String message = I18n.tr(applied == null ? savedKey : "server.mysqlSsl.reconfigured");
        if (applied != null && applied.usersLeft() < 0) message += " " + I18n.tr("server.mysqlSsl.usersNotReached");
        else if (applied != null && applied.usersLeft() > 0) message += " " + I18n.tr("server.mysqlSsl.usersLeft", java.util.Map.of("n", applied.usersLeft()));
        return response.put("success", true).put("message", message);
    }

    // ---- MySQL SSL helper methods ----

    /**
     * A certificate's expiry (yyyy-MM-dd, UTC; the page writes it in the panel's language), read in Java: "" when there is none or it cannot be
     * read. Until 06/12/2026 openssl was run for it, its whole output read, and "N/A" sent in English.
     */
    static String expiry(java.nio.file.Path cert) {
        if (!java.nio.file.Files.isRegularFile(cert, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return "";
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(cert, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            java.security.cert.X509Certificate c = (java.security.cert.X509Certificate)
                    java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in);
            return java.time.format.DateTimeFormatter.ISO_LOCAL_DATE.withZone(java.time.ZoneOffset.UTC).format(c.getNotAfter().toInstant());
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.FINE, "A certificate's expiry not read: " + cert, e);
            return "";
        }
    }

    /**
     * Configures MySQL SSL on the SERVER side and applies the policy on the ACCOUNT side.
     *
     * HOW IT WORKS (three steps):
     *  1) writes a conf.d/panel-ssl.cnf with ssl-ca/ssl-cert/ssl-key + require_secure_transport
     *     (ON if sslMode="required": forbids clear-text connections; TLS or socket mandatory);
     *  2) cleans up any conflicting SSL/transport directives from the main my.cnf;
     *  3) has MysqlAccounts write what every account requires (its own certificate, MYSQL-ACCOUNT-CERTS.md), then
     *     restarts mysql-server (MysqlConfigApi's restart: answered 0 or not).
     *
     * What it did comes back (Applied): until 06/12/2026 a restart that ended with an error, in time, counted as done, and
     * the users MySQL refused to change, or not reached at all, were said nowhere.
     *
     * Parameters: sslMode ("required"/other) = require_secure_transport ON/OFF;
     * verifyServer = server-side CA verification (for some checks); requireClient = toggle of the
     * client certificate (an open account with no site then needs its own: MysqlAccountRequire).
     */
    static Applied configureMysqlSsl(String sslMode, int verifyServer, int requireClient) {
        String sslDir = MysqlTlsFiles.sslDir();
        try {
            // The list of revoked client certificates, right for the CA (MysqlCrl, 30/11/2026): named only once its file
            // is there and checked, since MySQL restarted with a missing one has no TLS; none when the CA's key is missing.
            java.nio.file.Path crl = null;
            try {
                crl = org.daemoxcp.web.system.MysqlCrl.prepare();
            } catch (Exception e) {
                KafkaApi.LOGGER.warning("configureMysqlSsl: no CRL (" + e.getMessage() + "): client certificates cannot be revoked one by one");
            }
            String confContent = "[mysqld]\n" +
                "ssl-ca=" + sslDir + "/ca-cert.pem\n" +
                "ssl-cert=" + sslDir + "/server-cert.pem\n" +
                "ssl-key=" + sslDir + "/server-key.pem\n" +
                (crl != null ? "ssl-crl=" + crl + "\n" : "") +
                ("required".equals(sslMode) ? "require_secure_transport=ON\n" : "require_secure_transport=OFF\n");
            // In the first of MySQL's conf.d folders that exists (the first one made otherwise), root's and readable by
            // mysqld, in one step (MysqlTlsConf). Until 05/12/2026 Files.writeString gave a new one the panel's umask
            // (077): mysqld could not read it, and MySQL started again with certificates of its own.
            java.nio.file.Path confPath = java.nio.file.Path.of(org.daemoxcp.web.system.MysqlCrl.CONF_PATHS.get(0));
            for (String c : org.daemoxcp.web.system.MysqlCrl.CONF_PATHS) {
                if (java.nio.file.Files.isDirectory(java.nio.file.Path.of(c).getParent(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    confPath = java.nio.file.Path.of(c);
                    break;
                }
            }
            org.daemoxcp.web.system.MysqlTlsConf.write(confPath, confContent);
            // Remove any conflicting ssl-ca/ssl-cert/ssl-key/require_secure_transport entries from my.cnf
            // and ensure !includedir is present so panel-ssl.cnf is actually loaded
            for (String mycnfPath : new String[]{
                    "/usr/local/etc/mysql/my.cnf",
                    "/etc/mysql/my.cnf",
                    "/etc/my.cnf"}) {
                java.io.File mycnf = new java.io.File(mycnfPath);
                if (mycnf.exists()) {
                    try {
                        String mycnfContent = java.nio.file.Files.readString(mycnf.toPath(), StandardCharsets.UTF_8);
                        String cleaned = mycnfContent
                            .replaceAll("(?m)^\\s*ssl-ca\\s*=.*\\n?", "")
                            .replaceAll("(?m)^\\s*ssl-cert\\s*=.*\\n?", "")
                            .replaceAll("(?m)^\\s*ssl-key\\s*=.*\\n?", "")
                            .replaceAll("(?m)^\\s*ssl_ca\\s*=.*\\n?", "")
                            .replaceAll("(?m)^\\s*ssl_cert\\s*=.*\\n?", "")
                            .replaceAll("(?m)^\\s*ssl_key\\s*=.*\\n?", "")
                            .replaceAll("(?m)^\\s*ssl[-_]crl\\s*=.*\\n?", "")
                            .replaceAll("(?m)^\\s*require_secure_transport\\s*=.*\\n?", "");
                        // Determine the conf.d includedir path for this my.cnf location
                        String mycnfDir = new java.io.File(mycnfPath).getParent();
                        String includedirPath = mycnfDir + "/conf.d/";
                        String includedirLine = "!includedir " + includedirPath;
                        if (!cleaned.contains("!includedir")) {
                            // Add at the end
                            cleaned = cleaned.stripTrailing() + "\n" + includedirLine + "\n";
                            KafkaApi.LOGGER.info("Added !includedir to " + mycnfPath);
                        }
                        if (!cleaned.equals(mycnfContent)) {
                            java.nio.file.Files.writeString(mycnf.toPath(), cleaned, StandardCharsets.UTF_8);
                            KafkaApi.LOGGER.info("Cleaned conflicting SSL/transport entries from " + mycnfPath);
                        }
                    } catch (Exception e) { KafkaApi.LOGGER.warning("Could not clean SSL from " + mycnfPath + ": " + e.getMessage()); }
                    break;
                }
            }
            // The folder root's, mysqld reading through its group (MysqlSslDir.secure). Until 28/11/2026 a chown -R
            // mysql:mysql here gave the mysql user the folder root then wrote and chmodded in (measured on the VM).
            org.daemoxcp.web.system.MysqlSslDir.secureQuietly();
            int usersLeft = -1;
            try {
                String rootPass = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
                // Every account as MysqlAccounts' rule says (MYSQL-ACCOUNT-CERTS.md, 19/12/2026): the switch and a new CA
                // change what the accounts require, and a new CA their certificates.
                if (rootPass != null && !rootPass.isEmpty()) usersLeft = org.daemoxcp.web.system.MysqlAccounts.applyAll(rootPass, requireClient == 1);
            } catch (Exception e) {
                KafkaApi.LOGGER.warning("configureMysqlSsl: MySQL's root password not read (" + e.getClass().getSimpleName()
                        + "): the users' client certificate requirement left as it was");
            }
            boolean restarted = MysqlConfigApi.restarter.getAsBoolean();
            // Debezium's certificate of the CA in use, which may have just changed, and its connectors connecting again
            // with it (DebeziumTls.ensureCurrentCa, 30/11/2026): in its own thread, it waits for the Kafka turn.
            org.daemoxcp.web.handlers.kafka.DebeziumTls.ensureCurrentCaInBackground("after MySQL's TLS settings");
            return new Applied(restarted, usersLeft);
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "configureMysqlSsl error", e);
            return new Applied(false, -1);
        }
    }

    /** A certificate file's first certificate, read without following a link, at most a PEM file's size; null if none. */
    static java.security.cert.X509Certificate certificate(java.nio.file.Path p) {
        try {
            if (!java.nio.file.Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) || java.nio.file.Files.size(p) > org.daemoxcp.web.security.PemTls.MAX_FILE)
                return null;
            return org.daemoxcp.web.security.PemTls.certificates(java.nio.file.Files.readString(p, StandardCharsets.UTF_8)).get(0);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * True when the certificate is signed by the first certificate of the issuer's file (the CA, or Let's Encrypt's
     * intermediate). In Java since 06/12/2026: until then openssl verify, which wants the whole chain up to a root.
     */
    static boolean signedBy(java.security.cert.X509Certificate c, java.nio.file.Path issuer) {
        java.security.cert.X509Certificate i = certificate(issuer);
        if (c == null || i == null || !c.getIssuerX500Principal().equals(i.getSubjectX500Principal())) return false;
        try {
            c.verify(i.getPublicKey());
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
