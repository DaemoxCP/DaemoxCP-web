package org.daemoxcp.web.handlers.mysql;

import java.sql.Connection;
import java.util.Map;
import java.util.logging.Level;
import org.daemoxcp.web.handlers.kafka.KafkaApi;
import org.daemoxcp.web.handlers.kafka.KafkaCall;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.MysqlAccountCert;
import org.daemoxcp.web.system.MysqlBoundAccounts;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The SSL page's MySQL accounts made by hand, outside the panel (MYSQL-ACCOUNT-CERTS.md 3.1, stage 5, 19/12/2026):
 * listed with what each host requires, bound to a certificate of their own on the owner's request, unbound. The root
 * part's, as the other actions of the page (they sign with the CA's key and write MySQL's accounts).
 *
 * <p>Here and not on the databases page, which lists the panel's own accounts: one made by hand has no database or
 * site of the panel's, and binding it hands out a key, which is the SSL page's (its certificates for outside).
 */
public final class MysqlHandAccounts {

    private MysqlHandAccounts() {}

    /** MySQL's root connection: a test gives its own. */
    interface Opener { Connection open() throws Exception; }
    static volatile Opener opener = () -> org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "mysql");
    /** The switch of the client certificates, which an open host goes back to when unbound: a test gives its own. */
    interface Switch { boolean requireClient() throws java.io.IOException; }
    static volatile Switch clientSwitch = org.daemoxcp.web.system.SiteMysqlHost::requireClient;
    /** The bind and the way back themselves (MysqlBoundAccounts): a test gives its own, to see what the actions do with them. */
    interface Binder { MysqlAccountCert.Outside bind(Connection root, String user) throws Exception; }
    static volatile Binder binder = MysqlBoundAccounts::bind;
    interface Unbinder { String unbind(Connection root, String user, boolean requireClient) throws Exception; }
    static volatile Unbinder unbinder = MysqlBoundAccounts::unbind;

    /**
     * The action "mysql_hand_accounts" (reads): MySQL's accounts the panel did not make, each with its hosts and their
     * state, whether it is bound, and why it cannot be (null when it can). 503 when MySQL, the panel's list or the bound
     * list could not be read: an account of the panel's is never shown as made by hand.
     */
    public static JSONObject actionMysqlHandAccounts(KafkaCall call) {
        JSONObject response = call.response();
        JSONArray list;
        try (Connection c = opener.open()) {
            list = MysqlBoundAccounts.list(c);
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "The MySQL accounts made by hand not read", e);
            list = null;
        }
        if (list == null) return KafkaApi.refuse(response, 503, I18n.tr("server.mysqlSsl.hand.unread"));
        return response.put("success", true).put("accounts", list);
    }

    /**
     * The action "mysql_bind_account": an account made by hand bound to a certificate of its own, made now and given once
     * in the ZIP (MysqlBoundAccounts.bind), as a certificate for outside. 400 for a name the panel does not take, 409 when
     * it cannot be bound (said why), 500 when it could not be done (everything put back).
     */
    public static JSONObject actionMysqlBindAccount(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        if (!(call.request().opt("username") instanceof String user) || !org.daemoxcp.web.security.SafeNames.mysqlUser(user))
            return KafkaApi.refuse(response, 400, I18n.tr("server.mysqlSsl.hand.refused.name"));
        // Signed with the CA's key: without the panel's own CA nothing can be made here.
        if (!MysqlTlsClientCert.caKeyFits(MysqlTlsFiles.sslDir())) return KafkaApi.refuse(response, 409, I18n.tr("server.mysqlSsl.client.noCaKey"));
        MysqlAccountCert.Outside made;
        try (Connection c = opener.open()) {
            synchronized (MysqlTlsServerCert.WRITING) {   // never while the CA or MySQL's certificate is being made again
                made = binder.bind(c, user);
            }
        } catch (MysqlBoundAccounts.Refused r) {
            return KafkaApi.refuse(response, "name".equals(r.reason) ? 400 : 409, refusal(r.reason));
        } catch (IllegalStateException e) {
            return KafkaApi.refuse(response, 409, I18n.tr("server.mysqlSsl.client.noCaKey"));
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "A MySQL account made by hand not bound: " + user, e);
            KafkaApi.audit(call, "MYSQL_ACCOUNT_NOT_BOUND", "user=" + user);
            return KafkaApi.refuse(response, 500, I18n.tr("server.mysqlSsl.hand.bindFailed"));
        }
        String serial = org.daemoxcp.web.system.MysqlCerts.serial(made.certificate());
        KafkaApi.audit(call, "MYSQL_ACCOUNT_BOUND", "user=" + user + " serial=" + serial);
        return response.put("success", true).put("zip", MysqlTlsClientCert.zip(made))
                .put("filename", user + "-mysql-client-certificate.zip").put("serial", serial)
                .put("message", I18n.tr("server.mysqlSsl.hand.bound", Map.of("user", user)));
    }

    /**
     * The action "mysql_unbind_account": a bound account given back what it had (MysqlBoundAccounts.unbind), its
     * certificates revoked first. 400 for a name the panel does not take, 409 when it is not bound, 500 when it could not
     * be done (a revocation refused stops it before anything changes).
     */
    public static JSONObject actionMysqlUnbindAccount(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        if (!(call.request().opt("username") instanceof String user) || !org.daemoxcp.web.security.SafeNames.mysqlUser(user))
            return KafkaApi.refuse(response, 400, I18n.tr("server.mysqlSsl.hand.refused.name"));
        String done;
        try (Connection c = opener.open()) {
            boolean requireClient = clientSwitch.requireClient();
            synchronized (MysqlTlsServerCert.WRITING) {
                done = unbinder.unbind(c, user, requireClient);
            }
        } catch (MysqlBoundAccounts.Refused r) {
            return KafkaApi.refuse(response, "name".equals(r.reason) ? 400 : 409, refusal(r.reason));
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "A bound MySQL account not unbound: " + user, e);
            KafkaApi.audit(call, "MYSQL_ACCOUNT_NOT_UNBOUND", "user=" + user);
            return KafkaApi.refuse(response, 500, I18n.tr("server.mysqlSsl.hand.unbindFailed"));
        }
        KafkaApi.audit(call, "MYSQL_ACCOUNT_UNBOUND", "user=" + user + " (" + done + ")");
        return response.put("success", true).put("message", I18n.tr("server.mysqlSsl.hand.unbound", Map.of("user", user)));
    }

    /** Why it cannot be done, in the page's language. */
    static String refusal(String reason) {
        return switch (reason) {
            case "name" -> I18n.tr("server.mysqlSsl.hand.refused.name");
            case "panel" -> I18n.tr("server.mysqlSsl.hand.refused.panel");
            case "already" -> I18n.tr("server.mysqlSsl.hand.refused.already");
            case "none" -> I18n.tr("server.mysqlSsl.hand.refused.none");
            case "host" -> I18n.tr("server.mysqlSsl.hand.refused.host");
            case "connector" -> I18n.tr("server.mysqlSsl.hand.refused.connector");
            case "outside" -> I18n.tr("server.mysqlSsl.hand.refused.outside");
            case "ca" -> I18n.tr("server.mysqlSsl.client.noCaKey");
            case "notBound" -> I18n.tr("server.mysqlSsl.hand.refused.notBound");
            default -> I18n.tr("server.mysqlSsl.hand.bindFailed");
        };
    }
}
