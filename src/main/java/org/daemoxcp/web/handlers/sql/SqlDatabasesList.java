package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.sql.ResultSet;
import java.util.logging.Logger;

/**
 * The databases the panel manages, with their users and descriptions, for the SQL import and export pages (GET). In the
 * pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method was refused in English without the methods allowed,
 * and an exception's text went on the page.
 */
public class SqlDatabasesList implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(SqlDatabasesList.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            JSONArray users = new JSONArray();
            try (ResultSet rs = Main.dbManager.getMysqlUsers()) {
                while (rs != null && rs.next()) {
                    String desc = rs.getString("description");
                    users.put(new JSONObject().put("id", rs.getInt("id")).put("username", rs.getString("username"))
                            .put("database", rs.getString("database_name")).put("description", desc != null ? desc : ""));
                }
            }
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("users", users));
        }, "GET");
    }
}
