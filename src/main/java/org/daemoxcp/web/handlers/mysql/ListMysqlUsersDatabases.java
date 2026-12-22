package org.daemoxcp.web.handlers.mysql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.sql.ResultSet;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * GET: the panel's list of MySQL databases and their users, with each user's host read from MySQL, the state of its
 * certificate, and for an account a site uses where its files are (MysqlAccountState, MYSQL-ACCOUNT-CERTS.md 3.6).
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 it had no security headers and no Cache-Control (rule
 * r15: an authenticated answer is never kept), served any method, sent a request without a session to the dashboard,
 * and answered a failure in plain English text.
 */
public class ListMysqlUsersDatabases implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(ListMysqlUsersDatabases.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            // WARNING (diagnostics): the users come from the panel's table (mysql_users); MySQL is asked only for each
            // one's host (as root), and nothing here authenticates as the user. So "user present/OK in the list" does
            // NOT guarantee that that password works on MySQL, nor does it detect REQUIRE X509 or a misalignment of
            // MySQL and the table. The only way to verify the real auth is to try a connection (or look at mysql.user
            // as root).
            JSONArray list = new JSONArray();
            java.util.List<String> users = new java.util.ArrayList<>();
            try (ResultSet rs = Main.dbManager.getMysqlUsers()) {
                while (rs.next()) {
                    list.put(new JSONObject().put("database", rs.getString("database_name")).put("user", rs.getString("username"))
                            .put("description", rs.getString("description") != null ? rs.getString("description") : "")
                            .put("site", rs.getString("site") != null ? rs.getString("site") : ""));
                    users.add(rs.getString("username"));
                }
            }
            // From where each user may connect, read from MySQL as root (SiteMysqlHost, 29/11/2026): "localhost" = this
            // machine only, "%" = from outside too (only the MySQL page's list). Without an answer from MySQL the list
            // comes as before, without it.
            try {
                Main.dbManager.add_mysql_connection(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword());
                java.sql.Connection root = Main.dbManager.get_mysql_connection();
                if (root != null && !users.isEmpty()) {
                    java.util.Map<String, String> hosts = org.daemoxcp.web.system.SiteMysqlHost.hosts(root, users);
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject o = list.getJSONObject(i);
                        String h = hosts.get(o.getString("user"));
                        if (h != null) o.put("host", h).put("open", org.daemoxcp.web.system.SiteMysqlHost.OPEN.equals(h));
                    }
                }
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "MySQL users' hosts not read", e);
            }
            // Each account's certificate (MYSQL-ACCOUNT-CERTS.md 3.6): asked of root (the operation mysql_account_certs:
            // this part reads no certificate and runs no openssl), the states and MySQL's port back. For a site's account,
            // where its files are in the site's folder. Without root's answer, each state is said as not read.
            JSONObject certs = null;
            int port = 3306;
            java.util.List<String> ours = users.stream().filter(org.daemoxcp.web.security.SafeNames::mysqlUser).distinct().toList();
            if (!ours.isEmpty()) {
                try {
                    JSONObject r = org.daemoxcp.web.system.WorkOps.call("mysql_account_certs", new JSONObject().put("users", new JSONArray(ours)));
                    certs = r.optJSONObject("certs");
                    port = r.optInt("port", 3306);
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "the accounts' certificates not read", e);
                }
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                String user = o.getString("user"), site = o.getString("site");
                JSONObject cert = certs == null ? null : certs.optJSONObject(user);
                o.put("cert", cert != null ? cert : new JSONObject().put("state", "unknown"));
                if (!site.isEmpty() && org.daemoxcp.web.security.SafeNames.site(site) && org.daemoxcp.web.security.SafeNames.mysqlUser(user)) {
                    o.put("connect", org.daemoxcp.web.system.MysqlAccountState.connect(site, user, port));
                }
            }
            ExchangeHelpers.json(exchange, 200, list);
        }, "GET");
    }
}
