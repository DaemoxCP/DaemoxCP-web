package org.daemoxcp.web.handlers.mysql;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.util.Map;
import java.util.logging.Level;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.handlers.kafka.KafkaApi;
import org.daemoxcp.web.handlers.kafka.KafkaCall;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * The client's certificate: made, downloaded, described, revoked.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md section 8 (06/12/2026): the account's name and the certificate's number
 * refused as they came, never trimmed (rule r4); each refusal with its status; no exception's text nor a folder's path in
 * an error (rule r19); made and revoked in the audit log (rule r22). The panel's own client certificate (client/), its
 * rights' check and button, and the certificates marked exposed went on 19/12/2026 (MysqlSharedCerts).
 *
 * <p>Since 19/12/2026 (MYSQL-ACCOUNT-CERTS.md 3.7) a certificate is made only for an account the panel made, with that
 * account's subject, and its key is given once, in the ZIP of the answer: the panel keeps the certificate (public) to
 * list and revoke it, never the key, so «Download latest certificate», which gave a kept key again, is gone. The ones
 * made before (any name, their keys in clients/ and in the database) are revoked at the next start (MysqlOldClientCerts).
 *
 * <p>Split out of {@link MysqlTlsActions} (CLASS-SPLIT.md, stage 4).
 */
public final class MysqlTlsClientCert {

    private MysqlTlsClientCert() {}

    /** An account's name as the page sends it: letters, digits, "_" and "-", at most 64, as typed (r4). */
    static final java.util.regex.Pattern USER = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /** Puts the new CRL in use in the running MySQL (MysqlCrl.applyNow); a test's never touches the VM's MySQL. */
    interface CrlApply { String run() throws java.io.IOException; }
    static volatile CrlApply crlApply = org.daemoxcp.web.system.MysqlCrl::applyNow;

    /**
     * The action "mysql_ssl_generate_client_cert": a certificate for a client outside, for one of the panel's accounts
     * (MysqlAccountCert.outside), as a ZIP of its certificate, its key and the CA; the certificate and its details kept
     * in the database to list and revoke it, the key nowhere. 400 for a name that is not one of the panel's accounts,
     * 409 without the CA's key, 500 when it could not be made.
     */
    public static JSONObject actionMysqlSslGenerateClientCert(KafkaCall call) throws Exception {
        JSONObject request = call.request();
        JSONObject response = call.response();
        if (!(request.opt("username") instanceof String user) || !USER.matcher(user).matches()
                || !org.daemoxcp.web.security.SafeNames.mysqlUser(user))
            return KafkaApi.refuse(response, 400, I18n.tr("server.mysqlSsl.client.notAccount"));
        // One of the panel's accounts, or one made by hand that the owner bound to its own certificate (MysqlBoundAccounts):
        // a second client, or the one before ending. Any other name refused.
        boolean ours = org.daemoxcp.web.system.MysqlAccountCert.stored().contains(user);
        java.util.Set<String> bound = ours ? java.util.Set.of() : org.daemoxcp.web.system.MysqlBoundAccounts.names();
        if (!ours && (bound == null || !bound.contains(user)))
            return KafkaApi.refuse(response, 400, I18n.tr("server.mysqlSsl.client.notAccount"));
        // Signed with the CA's key: without the panel's own CA no client certificate can be made here.
        if (!caKeyFits(MysqlTlsFiles.sslDir())) return KafkaApi.refuse(response, 409, I18n.tr("server.mysqlSsl.client.noCaKey"));
        org.daemoxcp.web.system.MysqlAccountCert.Outside made;
        try {
            synchronized (MysqlTlsServerCert.WRITING) {   // never while the CA or MySQL's certificate is being made again
                made = org.daemoxcp.web.system.MysqlAccountCert.outside(user, !ours);
            }
        } catch (IllegalStateException e) {
            return KafkaApi.refuse(response, 409, I18n.tr("server.mysqlSsl.client.noCaKey"));
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "A certificate for outside not made for " + user, e);
            KafkaApi.audit(call, "MYSQL_CLIENT_CERT_NOT_MADE", "user=" + user);
            return KafkaApi.refuse(response, 500, I18n.tr("server.mysqlSsl.clientGenFailed"));
        }
        java.security.cert.X509Certificate xc = made.certificate();
        String serial = org.daemoxcp.web.system.MysqlCerts.serial(xc);
        boolean saved;
        try {
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));   // stored in UTC, as the bound accounts' (r13)
            // The certificate and its details only, to list and revoke it: never the key.
            saved = Main.dbManager.insertClientCert(user, "", "", "", "", xc.getSubjectX500Principal().getName(),
                    xc.getIssuerX500Principal().getName(), xc.getSerialNumber().toString(), fmt.format(xc.getNotBefore()),
                    fmt.format(xc.getNotAfter()), made.certPem(), "", made.caPem());
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "Cannot save the client certificate record in the DB", e);
            saved = false;
        }
        KafkaApi.audit(call, "MYSQL_CLIENT_CERT_MADE", "user=" + user + " serial=" + serial + (saved ? "" : " not kept in the database"));
        response.put("success", true).put("zip", zip(made))
                .put("filename", user + "-mysql-client-certificate.zip").put("serial", serial);
        if (!saved) response.put("warning", I18n.tr("server.mysqlSsl.client.notSaved"));
        return response;
    }

    /**
     * True when the CA's key is in the folder and is the key of the CA in use (ca-cert.pem): read without following a
     * link, no larger than a PEM file. An import leaves the key of the CA it replaced, which signs nothing MySQL takes
     * (until 06/12/2026 openssl then failed, said as "internal CA missing?").
     */
    static boolean caKeyFits(String sslDir) {
        java.nio.file.Path key = java.nio.file.Path.of(sslDir, "ca-key.pem");
        java.security.cert.X509Certificate ca = MysqlTlsActions.certificate(java.nio.file.Path.of(sslDir, "ca-cert.pem"));
        try {
            if (ca == null || !java.nio.file.Files.isRegularFile(key, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || java.nio.file.Files.size(key) > org.daemoxcp.web.security.PemTls.MAX_FILE)
                return false;
            return org.daemoxcp.web.security.PemTls.keyFits(ca, java.nio.file.Files.readString(key, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * A certificate for outside as the ZIP the page saves, in base64: its certificate, its key and the CA. Made in memory
     * only: the one copy of its key leaves in the answer that carries it.
     */
    static String zip(org.daemoxcp.web.system.MysqlAccountCert.Outside made) throws java.io.IOException {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(baos)) {
            for (String[] entry : new String[][]{{"client-cert.pem", made.certPem()}, {"client-key.pem", made.keyPem()}, {"ca-cert.pem", made.caPem()}}) {
                zos.putNextEntry(new java.util.zip.ZipEntry(entry[0]));
                zos.write(entry[1].getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return java.util.Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    /**
     * The action "mysql_ssl_client_cert_info": the certificates saved in the database, each with what MySQL does with it,
     * and the panel's accounts a certificate for outside can be made for.
     */
    public static JSONObject actionMysqlSslClientCertInfo(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        response.put("success", true);
        // The panel's accounts and the bound ones made by hand, each once, in order.
        java.util.TreeSet<String> accounts = new java.util.TreeSet<>(org.daemoxcp.web.system.MysqlAccountCert.stored());
        java.util.Set<String> bound = org.daemoxcp.web.system.MysqlBoundAccounts.names();
        if (bound != null) accounts.addAll(bound);
        response.put("accounts", new org.json.JSONArray(accounts));
        org.json.JSONArray saved = new org.json.JSONArray();
        java.util.Set<String> revoked = org.daemoxcp.web.system.MysqlCrl.revoked();
        java.security.cert.X509Certificate ca = currentCa();
        try (ResultSet rs = Main.dbManager.getClientCerts()) {
            while (rs != null && rs.next()) {
                String serial = hexSerial(rs.getString("serial"));
                String pem = rs.getString("cert_pem");
                String state = state(pem, ca, revoked);
                JSONObject one = new JSONObject();
                // A valid one's days left: the page warns 60 days before its end (MYSQL-ACCOUNT-CERTS.md stage 5). The
                // panel cannot make it again by itself, its key was given once: a new one for the client is the way.
                Long days = "valid".equals(state) ? daysLeft(pem, java.time.Instant.now()) : null;
                if (days != null) one.put("daysLeft", days);
                saved.put(one
                    .put("id", rs.getInt("id"))
                    .put("serial", serial == null ? "" : serial)
                    .put("state", state)
                    .put("username", rs.getString("username"))
                    .put("subject", rs.getString("subject"))
                    .put("createdAt", rs.getString("created_at"))
                    .put("expiresAt", rs.getString("expires_at"))
                    .put("generatedAt", rs.getString("generated_at")));
            }
        } catch (Exception e) {
            KafkaApi.LOGGER.warning("Reading the client certificate history from the DB failed: " + e.getClass().getSimpleName());
            response.put("savedUnread", I18n.tr("server.mysqlSsl.client.savedUnread"));
        }
        response.put("saved", saved);
        // Revocation one by one only with the panel's own CA (MysqlCrl).
        response.put("canRevoke", org.daemoxcp.web.system.MysqlCrl.ourCa());
        return response;
    }

    /** The CA in use (ssl/ca-cert.pem), or null. */
    static java.security.cert.X509Certificate currentCa() {
        return org.daemoxcp.web.system.MysqlCerts.read(java.nio.file.Path.of(MysqlTlsFiles.sslDir(), "ca-cert.pem"));
    }

    /**
     * What MySQL does with a saved certificate (30/11/2026): "revoked" (in the panel's CRL), "oldCa" (signed by a CA no
     * longer in use: MySQL refuses it already), "expired", "valid", or "unreadable".
     */
    static String state(String pem, java.security.cert.X509Certificate ca, java.util.Set<String> revoked) {
        java.security.cert.X509Certificate c;
        try {
            c = (java.security.cert.X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(String.valueOf(pem).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "unreadable";
        }
        String serial = org.daemoxcp.web.system.MysqlCerts.serial(c);
        if (revoked.contains(serial)) return "revoked";
        try {
            if (ca == null) return "oldCa";
            c.verify(ca.getPublicKey());
        } catch (Exception e) {
            return "oldCa";
        }
        if (c.getNotAfter().before(new java.util.Date())) return "expired";
        return "valid";
    }

    /** The whole days a certificate has left at {@code now} (0 once ended); null when it cannot be read. Pure. */
    static Long daysLeft(String pem, java.time.Instant now) {
        try {
            java.security.cert.X509Certificate c = (java.security.cert.X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(String.valueOf(pem).getBytes(StandardCharsets.UTF_8)));
            return Math.max(0L, java.time.Duration.between(now, c.getNotAfter().toInstant()).toDays());
        } catch (Exception e) {
            return null;
        }
    }

    /** Under these days left the SSL page says a certificate for outside ends soon: as the panel's own (MysqlAccountCert). */
    static final long ENDING_DAYS = 60;

    /** A serial as the database keeps it (decimal) in MysqlCrl's form (upper-case hex); null if it is not a number. */
    static String hexSerial(String decimal) {
        try {
            return org.daemoxcp.web.system.MysqlCrl.normal(new java.math.BigInteger(decimal.trim()).toString(16));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The action "mysql_ssl_revoke_client_cert" (30/11/2026): a saved certificate (certId) revoked one by one, in the
     * panel's CRL and in the running MySQL (MysqlCrl). Refused when it shares its serial with Debezium's certificate (until
     * 30/11/2026 serials were five digits from the clock): it would be revoked with it. Other saved certificates sharing
     * it are revoked too, and the answer names them.
     */
    public static JSONObject actionMysqlSslRevokeClientCert(KafkaCall call) throws Exception {
        JSONObject request = call.request();
        JSONObject response = call.response();
        // A saved certificate's number, as the page sends it (never trimmed).
        String certId = request.opt("certId") instanceof String c && c.matches("[1-9][0-9]{0,8}") ? c : null;
        if (certId == null) return KafkaApi.refuse(response, 400, I18n.tr("server.mysqlSsl.revoke.badId"));
        String pem = null;
        String[] row = Main.dbManager.getClientCert(Integer.parseInt(certId));
        if (row != null) pem = row[1];
        java.security.cert.X509Certificate cert = null;
        if (pem != null && !pem.isBlank()) {
            try {
                cert = (java.security.cert.X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificate(new java.io.ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)));
            } catch (Exception e) {
                cert = null;
            }
        }
        if (cert == null) return KafkaApi.refuse(response, 404, I18n.tr("server.mysqlSsl.revoke.notFound"));
        if (!org.daemoxcp.web.system.MysqlCrl.ourCa()) return KafkaApi.refuse(response, 409, I18n.tr("server.mysqlSsl.revoke.notOurCa"));
        if ("oldCa".equals(state(pem, currentCa(), java.util.Set.of())))
            return KafkaApi.refuse(response, 409, I18n.tr("server.mysqlSsl.revoke.oldCa"));
        String serial = org.daemoxcp.web.system.MysqlCerts.serial(cert);
        String subject = cert.getSubjectX500Principal().getName();
        // Its user's name, as the page lists it (the CN); the whole subject in the audit.
        String name = org.daemoxcp.web.system.MysqlCerts.cn(cert);
        if (name.isEmpty()) name = subject;
        java.nio.file.Path ssl = java.nio.file.Path.of(MysqlTlsFiles.sslDir());
        String[][] own = {{ssl.resolve("clients/debezium/debezium-cert.pem").toString(), "server.mysqlSsl.revoke.debeziumCert"}};
        for (String[] o : own) {
            java.security.cert.X509Certificate c = org.daemoxcp.web.system.MysqlCerts.read(java.nio.file.Path.of(o[0]));
            if (c != null && serial.equals(org.daemoxcp.web.system.MysqlCerts.serial(c)) && !c.equals(cert))
                return KafkaApi.refuse(response, 409, I18n.tr("server.mysqlSsl.revoke.shared", Map.of("whose", I18n.tr(o[1]))));
        }
        if (org.daemoxcp.web.system.MysqlCrl.revoked().contains(serial))
            return response.put("success", true).put("message", I18n.tr("server.mysqlSsl.revoke.already", Map.of("subject", name)));
        java.util.List<String> also = new java.util.ArrayList<>();
        try (ResultSet rs = Main.dbManager.getClientCerts()) {
            while (rs != null && rs.next())
                if (serial.equals(hexSerial(rs.getString("serial"))) && !String.valueOf(rs.getInt("id")).equals(certId))
                    also.add(rs.getString("username"));
        }
        try {
            org.daemoxcp.web.system.MysqlCrl.revoke(pem);
        } catch (java.io.IOException e) {
            KafkaApi.LOGGER.warning("Revoking the client certificate " + serial + " failed: " + e.getMessage());
            KafkaApi.audit(call, "MYSQL_CERT_NOT_REVOKED", subject + ", serial " + serial);
            return KafkaApi.refuse(response, 500, I18n.tr("server.mysqlSsl.revoke.failed"));
        }
        String notApplied;
        try {
            notApplied = crlApply.run();
        } catch (java.io.IOException e) {
            notApplied = e.getClass().getSimpleName();
        }
        KafkaApi.audit(call, "MYSQL_CERT_REVOKED", subject + ", serial " + serial
                + (also.isEmpty() ? "" : ", the same serial as " + String.join(", ", also)) + (notApplied == null ? "" : ", not yet in use by MySQL"));
        KafkaApi.LOGGER.info("MySQL client certificate revoked: " + subject + ", serial " + serial);
        response.put("success", true).put("serial", serial).put("alsoRevoked", new org.json.JSONArray(also));
        String msg = I18n.tr("server.mysqlSsl.revoke.done", Map.of("subject", name));
        if (!also.isEmpty()) msg += " " + I18n.tr("server.mysqlSsl.revoke.alsoRevoked", Map.of("users", String.join(", ", also)));
        if (notApplied != null) {
            KafkaApi.LOGGER.warning("The CRL with the new revocation not taken by MySQL now: " + notApplied);
            msg += " " + I18n.tr("server.mysqlSsl.revoke.notApplied");
        }
        return response.put("message", msg);
    }
}
