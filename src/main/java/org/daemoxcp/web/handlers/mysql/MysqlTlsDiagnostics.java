package org.daemoxcp.web.handlers.mysql;

import java.util.Map;
import org.daemoxcp.web.handlers.kafka.DebeziumTls;
import org.daemoxcp.web.handlers.kafka.KafkaCall;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * The diagnostics of MySQL's TLS: the files, the certificates, what the running server says.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md section 8 (06/12/2026): each certificate checked in Java against the one
 * that signs it, the panel's CA (since 19/12/2026 the only one: MysqlServerCertMove); no exception's text on the page
 * (rule r19).
 *
 * <p>Split out of {@link MysqlTlsActions} (CLASS-SPLIT.md, stage 4).
 */
public final class MysqlTlsDiagnostics {

    private MysqlTlsDiagnostics() {}

    /** The action "mysql_ssl_diagnostics". */
    public static JSONObject actionMysqlSslDiagnostics(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        // Full status of all the SSL certificates (CA, server, Debezium's with Kafka) + server vars.
        response.put("success", true);
        response.put("diagnostics", mysqlSslDiagnostics());
        return response;
    }

    /** Full SSL diagnostics: status of the CA, server cert and Debezium cert + MySQL server vars. */
    private static JSONObject mysqlSslDiagnostics() {
        String caPath = MysqlTlsFiles.sslDir() + "/ca-cert.pem";
        JSONObject out = new JSONObject();
        org.json.JSONArray items = new org.json.JSONArray();
        items.put(certStatus(I18n.tr("server.mysqlSsl.cert.ca"), caPath, caPath, I18n.tr("server.mysqlSsl.cert.caRole")));
        items.put(certStatus(I18n.tr("server.mysqlSsl.cert.server"), MysqlTlsFiles.sslDir() + "/server-cert.pem", caPath, I18n.tr("server.mysqlSsl.cert.serverRole")));
        // Debezium's only with Kafka: on a server without it (26/12/2026) its certificate, which nobody makes there, was
        // said to be missing, and the whole answer was "a certificate has problems".
        boolean kafka = org.daemoxcp.web.Main.dbManager != null && org.daemoxcp.web.Main.dbManager.isServiceInstalled("kafka");
        if (kafka) items.put(certStatus(I18n.tr("server.mysqlSsl.cert.debezium"), MysqlTlsFiles.sslDir() + "/clients/debezium/debezium-cert.pem", caPath, I18n.tr("server.mysqlSsl.cert.debeziumRole")));
        out.put("items", items);
        out.put("sslDir", MysqlTlsFiles.sslDir());
        if (kafka) {
            out.put("debeziumKeystore", new java.io.File(DebeziumTls.DEBEZIUM_KEYSTORE).isFile());
            out.put("debeziumTruststore", new java.io.File(DebeziumTls.DEBEZIUM_TRUSTSTORE).isFile());
        }
        out.put("server", mysqlSslServerVars());
        return out;
    }

    /** Status of a certificate: presence, expiry, time validity, signature by the certificate that should sign it. */
    private static JSONObject certStatus(String label, String path, String issuerPath, String usage) {
        JSONObject c = new JSONObject();
        c.put("label", label).put("path", path).put("usage", usage);
        java.security.cert.X509Certificate xc = MysqlTlsActions.certificate(java.nio.file.Path.of(path));
        if (xc == null && !java.nio.file.Files.isRegularFile(java.nio.file.Path.of(path), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            return c.put("exists", false).put("ok", false).put("detail", I18n.tr("server.mysqlSsl.perm.fileMissing"));
        c.put("exists", true);
        if (xc == null) return c.put("ok", false).put("detail", I18n.tr("server.mysqlSsl.cert.unreadable"));
        {
            java.util.Date now = new java.util.Date(), nb = xc.getNotBefore(), na = xc.getNotAfter();
            long daysLeft = (na.getTime() - now.getTime()) / (1000L * 60 * 60 * 24);
            boolean timeValid = !now.before(nb) && !now.after(na);
            boolean signed = MysqlTlsActions.signedBy(xc, java.nio.file.Path.of(issuerPath));
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd");
            c.put("subject", xc.getSubjectX500Principal().getName());
            c.put("createdAt", fmt.format(nb)).put("expiresAt", fmt.format(na)).put("daysRemaining", daysLeft);
            c.put("timeValid", timeValid).put("signedByCurrentCa", signed);
            boolean ok = timeValid && signed;
            c.put("ok", ok);
            c.put("detail", !timeValid ? I18n.tr("server.mysqlSsl.cert.expired")
                    : !signed ? I18n.tr("server.mysqlSsl.cert.notSigned")
                    : I18n.tr("server.mysqlSsl.cert.valid", Map.of("days", daysLeft)));
        }
        return c;
    }

    /**
     * TLS variables of the MySQL server. Delegates to the single function: the Home badge and
     * this box must say the same thing, and before they did not.
     */
    private static JSONObject mysqlSslServerVars() {
        String rootPw = "";
        try {
            rootPw = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
        } catch (Exception e) {
            // MysqlTlsStatus says it could not ask
        }
        JSONObject t = org.daemoxcp.web.system.MysqlTlsStatus.read(rootPw);
        // The names the interface already reads are kept, so as not to change its contract.
        if (!t.optBoolean("measured")) {
            t.put("have_ssl", "n/d");
            t.put("have_ssl_derived", I18n.tr("server.mysqlSsl.tls.notAsked", Map.of("error", t.optString("error"))));
        } else if (t.optString("valueOrigin").startsWith("performance_schema")) {
            t.put("have_ssl_derived", t.optString("valueOrigin"));
        }
        return t;
    }
}
