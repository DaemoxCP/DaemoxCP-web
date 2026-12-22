package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;

/**
 * What the SQL import needs (GET): the mysql client, pv, the import folder (made, readable by root only, when it is not
 * there), MySQL's password. In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method was refused in
 * English without the methods allowed, and an exception's text went on the page.
 */
public class SqlImportPrerequisites implements HttpHandler {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(SqlImportPrerequisites.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            JSONObject response = new JSONObject();
            JSONArray issues = new JSONArray();

            boolean hasMysql = checkCommand("mysql");
            response.put("mysql", hasMysql);
            if (!hasMysql) issues.put(I18n.tr("server.sqlImport.noClientShort"));

            boolean hasPv = checkCommand("pv");
            response.put("pv", hasPv);
            if (!hasPv) issues.put(I18n.tr("server.sqlImport.noPvShort"));

            // The import folder, made readable by root only when it is not there (SiteFiles, 26/11/2026); never a link.
            String sqlImportsPath = SqlJobs.getSqlImportsDir();
            java.nio.file.Path sqlImportsDir = java.nio.file.Path.of(sqlImportsPath);
            boolean dirExists = java.nio.file.Files.isDirectory(sqlImportsDir, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (!dirExists) {
                try {
                    org.daemoxcp.web.system.SiteFiles.privateFolder(sqlImportsDir);
                } catch (IOException e) {
                    LOGGER.log(java.util.logging.Level.WARNING, "The SQL import folder not made", e);
                }
                dirExists = java.nio.file.Files.isDirectory(sqlImportsDir, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            }
            response.put("directory", sqlImportsPath);
            response.put("directoryExists", dirExists);
            if (!dirExists) issues.put(I18n.tr("server.sqlImport.mkdirFailed", java.util.Map.of("path", String.valueOf(sqlImportsPath))));

            // The secrets file alone (the work part has no config table: ROOT-REDUCTION.md).
            String pwd = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();
            boolean hasPassword = pwd != null && !pwd.isEmpty();
            response.put("mysqlPasswordConfigured", hasPassword);
            if (!hasPassword) issues.put(I18n.tr("server.sqlImport.noPasswordShort"));

            response.put("success", true);
            response.put("ready", hasMysql && hasPv && dirExists && hasPassword);
            response.put("issues", issues);
            ExchangeHelpers.json(exchange, 200, response);
        }, "GET");
    }

    /** The program at its absolute place (MysqlClient): no `which`, no shell (ROOT-REDUCTION.md stage 5). */
    private boolean checkCommand(String cmd) {
        return org.daemoxcp.web.system.MysqlClient.available("pv".equals(cmd) ? org.daemoxcp.web.system.MysqlClient.PV : org.daemoxcp.web.system.MysqlClient.MYSQL);
    }
}
