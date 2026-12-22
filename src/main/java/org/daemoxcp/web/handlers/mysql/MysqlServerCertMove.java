package org.daemoxcp.web.handlers.mysql;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.handlers.kafka.KafkaApi;
import org.daemoxcp.web.system.MysqlCrl;
import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

/**
 * MySQL's own certificate put back on the panel's own CA, at the first start after the update that removed the other
 * choices (MYSQL-ACCOUNT-CERTS.md, section 3.3b, 19/12/2026).
 *
 * <p>Until then the TLS page also took a certificate from Let's Encrypt or one imported. Measured on MySQL 8.4: MySQL
 * checks its own certificate against its CA and its CRL, refuses another CA's at a reload (so a revocation never took
 * effect until a restart), and the sites' PHP, the panel's SQL import and Debezium check the server with the panel's CA
 * and were refused. An import also put its CA in place of the one the client certificates are signed by.
 *
 * <p>What the start finds, read from the files and not from the settings alone:
 * <ul>
 *   <li>the server's certificate not the panel's CA's, the CA's key there and the CA's: a new key and certificate for
 *       the server, signed by that CA (the Let's Encrypt case). The CA, and every certificate it signed, stay;</li>
 *   <li>the CA in use not the one whose key is there (an import): a new set, as the page's button makes it. No client
 *       certificate the old key signed was taken by MySQL since the import, so none stops working;</li>
 *   <li>Let's Encrypt's chain (le-chain.pem) left, or the settings still naming another type: removed, put back.</li>
 * </ul>
 * The running MySQL takes new files by RELOAD TLS, restarted only when it refuses them. Then MysqlSharedCerts and
 * MysqlCrl, after this at every start, see the panel's CA as usual. Clients from outside check MySQL with the panel's CA
 * from then on: the TLS page gives it, and the line in the log says so. Nothing changes when the certificate is the
 * panel's.
 */
public final class MysqlServerCertMove {

    private MysqlServerCertMove() {}

    /** The panel's TLS configuration of MySQL, when it wrote one (MysqlCrl.conf); a test gives its own. */
    static volatile Supplier<Path> conf = MysqlCrl::conf;

    /** The running MySQL given the new files; a test counts the calls instead. */
    static volatile Supplier<String> taking = MysqlServerCertMove::taken;

    /** At every start (RootPartStart.bootRepairs), after MysqlTlsConf and before MysqlSharedCerts and MysqlCrl, as root. */
    public static void ensureAtBoot() {
        try {
            String r = move();
            if (r == null) return;
            if (r.startsWith("NOT") || r.contains("; NOT ")) KafkaApi.LOGGER.warning("[MysqlServerCertMove] " + r);
            else KafkaApi.LOGGER.info("[MysqlServerCertMove] DONE: " + r);
        } catch (Throwable t) {
            KafkaApi.LOGGER.warning("[MysqlServerCertMove] not checked at this start: " + t.getClass().getSimpleName());
        }
    }

    /** What was done; null when the certificate is the panel's already; a line starting with NOT when it could not be. */
    static String move() throws IOException {
        if (conf.get() == null) return null;   // the panel has not configured MySQL's TLS
        String dir = MysqlTlsFiles.sslDir();
        Path ssl = Path.of(dir);
        JSONObject cfg = Main.dbManager.getMysqlSslConfigDb();
        String type = cfg.optString("certType", MysqlTlsServerCert.PANEL_TYPE);
        Path chain = ssl.resolve("le-chain.pem");
        synchronized (MysqlTlsServerCert.WRITING) {
            boolean caOurs = MysqlTlsClientCert.caKeyFits(dir);
            X509Certificate server = MysqlTlsActions.certificate(ssl.resolve("server-cert.pem"));
            boolean serverOurs = caOurs && server != null && MysqlTlsActions.signedBy(server, ssl.resolve("ca-cert.pem"));
            boolean chainLeft = Files.exists(chain, LinkOption.NOFOLLOW_LINKS);
            if (serverOurs && !chainLeft && type.equals(MysqlTlsServerCert.PANEL_TYPE)) return null;
            List<String> done = new ArrayList<>();
            if (!serverOurs) {
                // The steps' words are the page's (translated): the log has its own, in English.
                if (!MysqlTlsServerCert.made(dir, new StringBuilder(), !caOurs))
                    return "NOT moved: MySQL's certificate (" + type + ") could not be made by the panel's CA; it stays as it was,"
                            + " tried again at the next start";
                done.add(caOurs ? "a new server certificate signed by the panel's CA, which stays with the certificates it signed"
                        : "a new CA and server certificate: the CA in use was not the one whose key the panel has");
            }
            if (chainLeft) {
                Files.delete(chain);
                done.add("Let's Encrypt's chain removed");
            }
            if (!type.equals(MysqlTlsServerCert.PANEL_TYPE)) {
                boolean saved = Main.dbManager.updateMysqlSslConfigDb(cfg.optString("publicHost", ""), cfg.optString("sslMode", "required"),
                        cfg.optInt("verifyServer", 0), cfg.optInt("requireClient", 0), MysqlTlsServerCert.PANEL_TYPE, "",
                        cfg.optString("port", "3306"));
                done.add(saved ? "the settings name the panel's own certificate (they named " + type + ")"
                        : "NOT saved in the settings (they name " + type + "): tried again at the next start");
            }
            if (!serverOurs) {
                done.add(taking.get());
                done.add("clients from outside check MySQL with the panel's CA, which the TLS page gives");
            }
            return String.join("; ", done);
        }
    }

    /** The running MySQL given the new files: RELOAD TLS, a restart when it refuses them. What happened, for the log. */
    static String taken() {
        if (!Shell.run(Duration.ofSeconds(15), "service", "mysql-server", "status").success()) return "MySQL reads them at its start";
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.connect("root", org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "mysql", 5000);
             Statement st = c.createStatement()) {
            st.execute("ALTER INSTANCE RELOAD TLS");
            return "MySQL took them without a restart";
        } catch (Exception e) {
            KafkaApi.LOGGER.warning("[MysqlServerCertMove] RELOAD TLS not done (" + e.getClass().getSimpleName() + "): MySQL restarted");
        }
        return Shell.run(Duration.ofMinutes(3), "service", "mysql-server", "restart").success()
                && Shell.run(Duration.ofSeconds(15), "service", "mysql-server", "status").success()
                ? "MySQL restarted to take them" : "NOT taken: MySQL did not restart with them, see its error log";
    }
}
