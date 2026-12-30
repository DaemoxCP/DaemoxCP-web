package org.daemoxcp.web.handlers.system;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * GET /stats: the Home's counts (the panel's MySQL users and databases, the sites), which services the panel installed,
 * and MySQL's TLS state for the TLS page. Changes nothing.
 */
public class Stats implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(Stats.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        // In the pages' shape (PAGES-SHAPE.md): until 06/12/2026 a session gone and a failure were answered as
        // {"error": true, "message": ...}, not as the pages read a refusal.
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            try {
                // The panel's MySQL users and their databases (here or from the work part), null when not read: the page
                // shows "-", never 0 in its place (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request 354).
                Integer mysqlUsers = Main.dbManager.countMysqlUsers();
                Integer mysqlDatabases = Main.dbManager.countMysqlDatabases();

                // The sites as the Sites page lists them (VirtualHost.inventory: a site's name, a regular file, never a link):
                // until 05/12/2026 every .conf was counted, a link or a name that is no site's included; until 18/12/2026
                // a folder that could not be read was 0 sites.
                java.util.List<String> sites = org.daemoxcp.web.system.VirtualHost.inventoryRead();

                // Get MySQL SSL configuration
                JSONObject mysqlSslInfo = new JSONObject();
                mysqlSslInfo.put("sslEnabled", "N/A");
                mysqlSslInfo.put("sslState", "unknown");
                mysqlSslInfo.put("panelConnection", I18n.tr("server.mysqlSsl.notDetected"));
                mysqlSslInfo.put("caCert", "N/A");
                mysqlSslInfo.put("serverCert", "N/A");
                mysqlSslInfo.put("cipher", "N/A");

                try {
                    // Get MySQL root password from config
                    String dbPassword = "";
                    try (ResultSet configRs = Main.dbManager.get_data_config()) {
                        if (configRs.next()) dbPassword = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
                    }

                    // TLS status OF THE SERVER: a single function, the same one used by the
                    // diagnosis box further down the page. Before, there were two different
                    // computations for the same question and they diverged: two answers to the
                    // same question, on the same screen.
                    JSONObject tls = org.daemoxcp.web.system.MysqlTlsStatus.read(dbPassword);
                    if (tls.optBoolean("measured")) {
                        mysqlSslInfo.put("sslEnabled", I18n.tr("server.mysqlSsl.state." + tls.optString("tlsState", "unknown")));
                        mysqlSslInfo.put("sslState", tls.optString("tlsState", "unknown"));
                        String ca = tls.optString("ssl_ca", "");
                        String cert = tls.optString("ssl_cert", "");
                        mysqlSslInfo.put("caCert", ca.isEmpty() ? I18n.tr("server.mysqlSsl.notConfigured") : ca);
                        mysqlSslInfo.put("serverCert", cert.isEmpty() ? I18n.tr("server.mysqlSsl.notConfigured") : cert);
                    } else {
                        // "I could not ask" is NOT "TLS is off": it is said, and the reason is
                        // brought out too, instead of leaving a value that looks like
                        // a measurement.
                        mysqlSslInfo.put("sslEnabled", I18n.tr("server.mysqlSsl.notDetermined"));
                        mysqlSslInfo.put("sslNotMeasured", tls.optString("error"));
                    }
                    mysqlSslInfo.put("sslSource", tls.optString("source"));
                    mysqlSslInfo.put("sslValueOrigin", tls.optString("valueOrigin"));

                    // The panel's connection: over MySQL's socket, checked to be MySQL's (MysqlLocal, security review
                    // 01/12/2026: before over TCP accepting any certificate).
                    try (Connection mysqlConn = org.daemoxcp.web.db.MysqlLocal.root(dbPassword, "mysql");
                         Statement stmt = mysqlConn.createStatement()) {
                            ResultSet rs;
                            // Encryption of the connection THE PANEL IS USING RIGHT NOW.
                            // SHOW STATUS without a scope is SESSION: these two values describe
                            // exactly this connection, not an average of the server.
                            rs = stmt.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_cipher'");
                            String cipher = rs.next() ? rs.getString("Value") : "";
                            if (cipher == null) cipher = "";
                            // How this connection came in, as MySQL says it: "Socket" on its Unix socket.
                            String type = "";
                            try (ResultSet t = stmt.executeQuery(
                                    "SELECT CONNECTION_TYPE FROM performance_schema.threads WHERE PROCESSLIST_ID = CONNECTION_ID()")) {
                                if (t.next() && t.getString(1) != null) type = t.getString(1);
                            } catch (java.sql.SQLException noPerformanceSchema) {
                                // Without performance_schema the way in is not said.
                            }
                            boolean socket = "Socket".equalsIgnoreCase(type);
                            mysqlSslInfo.put("cipher", !cipher.isEmpty() ? cipher
                                    : I18n.tr(socket ? "server.mysqlSsl.noCipherSocket" : "server.mysqlSsl.noCipher"));

                            rs = stmt.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_version'");
                            String tlsVer = rs.next() ? rs.getString("Value") : "";
                            if (tlsVer == null) tlsVer = "";

                            // Measured, not declared. Here there was a fixed sentence - "local
                            // connection without SSL (normal for localhost)" - written before even
                            // opening the connection: it always said something false, because the
                            // panel's JDBC string has useSSL=true and the connection is encrypted. A
                            // line that states something must have measured it.
                            mysqlSslInfo.put("panelConnection", !cipher.isEmpty()
                                    ? I18n.tr("server.mysqlSsl.encrypted", Map.of("version", tlsVer.isEmpty() ? "" : " (" + tlsVer + ")"))
                                    : I18n.tr(socket ? "server.mysqlSsl.checkedSocket" : "server.mysqlSsl.plainLocal"));
                            mysqlSslInfo.put("panelConnectionEncrypted", !cipher.isEmpty());
                            // On MySQL's own socket nothing goes over the network: as safe as TLS, without it.
                            mysqlSslInfo.put("panelConnectionLocal", socket);
                    }
                } catch (Exception mysqlEx) {
                    LOGGER.warning("Could not get MySQL SSL info: " + mysqlEx.getMessage());
                }

                // Get installation status from SQLite (installed via panel scripts)
                // and detect if services are running (for status display only)
                JSONObject servicesInstalled = new JSONObject();

                // Check from SQLite - ONLY scripts that completed successfully are marked
                boolean nginxDbInstalled = Main.dbManager.isServiceInstalled("nginx");
                boolean phpDbInstalled = Main.dbManager.isServiceInstalled("php");
                boolean mysqlDbInstalled = Main.dbManager.isServiceInstalled("mysql");
                boolean kafkaDbInstalled = Main.dbManager.isServiceInstalled("kafka");

                // Detect if services are running (for status display, NOT for marking as installed)
                boolean nginxRunning = isServiceRunning("nginx");
                boolean phpRunning = isServiceRunning("php_fpm") || isServiceRunning("php-fpm");
                boolean mysqlRunning = isServiceRunning("mysql-server") || isServiceRunning("mysql");

                // NO auto-update - services must be installed via panel scripts to be marked
                // This ensures proper configuration compatibility

                servicesInstalled.put("nginx", nginxDbInstalled);
                servicesInstalled.put("nginxRunning", nginxRunning);
                servicesInstalled.put("php", phpDbInstalled);
                servicesInstalled.put("phpRunning", phpRunning);
                servicesInstalled.put("mysql", mysqlDbInstalled);
                servicesInstalled.put("mysqlRunning", mysqlRunning);
                servicesInstalled.put("kafka", kafkaDbInstalled);

                // Warning if service is running but not installed via panel
                if (nginxRunning && !nginxDbInstalled) {
                    servicesInstalled.put("nginxWarning", I18n.tr("server.home.nginxNotByPanel"));
                }
                if (mysqlRunning && !mysqlDbInstalled) {
                    servicesInstalled.put("mysqlWarning", I18n.tr("server.home.mysqlNotByPanel"));
                }

                JSONObject response = new JSONObject()
                        .put("success", true)
                        .put("mysqlUsers", mysqlUsers == null ? JSONObject.NULL : mysqlUsers)
                        .put("mysqlDatabases", mysqlDatabases == null ? JSONObject.NULL : mysqlDatabases)
                        .put("vhosts", sites == null ? JSONObject.NULL : sites.size())
                        // Only how many (ConnectorRecovery's last look): the names and the reasons are the Kafka page's.
                        .put("connectorsStopped", org.daemoxcp.web.system.ConnectorRecovery.stopped())
                        .put("mysqlSsl", mysqlSslInfo)
                        // The name this page was opened with, when it is not the panel's own (PanelName).
                        .put("openedAs", org.daemoxcp.web.system.PanelName.status(org.daemoxcp.web.webserver.HostCheck.hostName(
                                exchange.getRequestHeaders().getFirst("Host"))).optString("other", ""))
                        .put("services", servicesInstalled);

                ExchangeHelpers.json(exchange, 200, response);
            } catch (Exception e) {
                LOGGER.log(Level.SEVERE, "Error getting stats", e);
                ExchangeHelpers.fail(exchange, 500, "server.common.statsError");
            }
        }, "GET");
    }

    /**
     * Whether a service runs: service's own exit code, with a time bound and its output read while it runs (Shell.run).
     * Until 05/12/2026 the page waited for it with no bound, its output never read.
     */
    private boolean isServiceRunning(String serviceName) {
        return org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(10), "/usr/sbin/service", serviceName, "status").success();
    }
}
