package org.daemoxcp.web.handlers.mysql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The primary keys page's questions (POST, the session's CSRF token in the X-CSRF-Token header): {"action":
 * "list_databases"}, MySQL's databases but its own; {"action": "analyze_tables", "database": NAME}, each table of one of
 * them with its primary key, for Debezium (a table without one cannot be followed). Read as MySQL's root, in the work
 * part (ROOT-REDUCTION.md stage 2).
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method was refused in English, the body was
 * read whole whatever its size, an unknown action was written back into the answer as it came, MySQL's own databases
 * could be analysed although the list leaves them out, and an exception's text (a path, MySQL's words) went on the page.
 */
public class PrimaryKeysApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(PrimaryKeysApi.class.getName());

    /** The longest body: an action and a database's name, nothing else to read. Beyond it 413, never read further. */
    static final int MAX_BODY = 4096;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            switch (request.optString("action", "")) {
                case "list_databases" -> ExchangeHelpers.json(exchange, 200, listDatabases());
                case "analyze_tables" -> {
                    String database = request.optString("database", "");
                    if (database.isEmpty()) {
                        ExchangeHelpers.fail(exchange, 400, "server.db.nameRequired");
                    } else if (!SSLWebServer.validMysqlName(database)) {
                        ExchangeHelpers.fail(exchange, 400, "server.kafka.param.database");
                    } else if (org.daemoxcp.web.system.SiteMysqlHost.systemDatabase(database)) {
                        // The list leaves MySQL's own databases out; asked by hand, the same.
                        ExchangeHelpers.fail(exchange, 403, "server.db.analyzeSystem");
                    } else {
                        ExchangeHelpers.json(exchange, 200, analyzeTablesPrimaryKeys(database));
                    }
                }
                default -> ExchangeHelpers.fail(exchange, 400, "server.common.badRequest");
            }
        }, "POST");
    }

    private JSONObject listDatabases() {
        JSONObject result = new JSONObject();
        JSONArray databases = new JSONArray();

        try {
            // Get MySQL password from panel database (host is always localhost, user is always root)
            String mysqlPassword = "";

            // The secrets file alone (the work part has no config table: ROOT-REDUCTION.md stage 2).
            mysqlPassword = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();

            // Over MySQL's socket, checked to be MySQL's (MysqlLocal, security review 01/12/2026).
            try (java.sql.Connection conn = org.daemoxcp.web.db.MysqlLocal.root(mysqlPassword, "");
                 java.sql.Statement stmt = conn.createStatement();
                 java.sql.ResultSet rs = stmt.executeQuery(
                     "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA " +
                     "WHERE SCHEMA_NAME NOT IN ('information_schema', 'mysql', 'performance_schema', 'sys') " +
                     "ORDER BY SCHEMA_NAME")) {
                while (rs.next()) {
                    String dbName = rs.getString("SCHEMA_NAME");
                    String description = "";
                    try {
                        description = Main.dbManager.getMysqlDescriptionByDatabase(dbName);
                        if (description == null) description = "";
                    } catch (Exception ignore) {}
                    databases.put(new JSONObject()
                        .put("name", dbName)
                        .put("description", description));
                }
            }

            result.put("success", true);
            result.put("databases", databases);

        } catch (Exception e) {
            // Said by its kind; its text, which may hold a path or MySQL's words, in the log only (rule r19).
            LOGGER.log(Level.WARNING, "Primary keys: the databases not listed", e);
            result.put("success", false);
            result.put("error", I18n.tr("server.db.listError", java.util.Map.of("error", ExchangeHelpers.failure(e))));
        }

        return result;
    }

    private JSONObject analyzeTablesPrimaryKeys(String database) {
        JSONObject result = new JSONObject();
        JSONArray tables = new JSONArray();

        try {
            // Get MySQL password from panel database (host is always localhost, user is always root)
            String mysqlPassword = "";

            // The secrets file alone (the work part has no config table: ROOT-REDUCTION.md stage 2).
            mysqlPassword = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();

            // Over MySQL's socket, checked to be MySQL's (MysqlLocal); the name is checked there too.
            try (java.sql.Connection conn = org.daemoxcp.web.db.MysqlLocal.root(mysqlPassword, database)) {

                // Get all tables with their info
                String query = """
                    SELECT
                        t.TABLE_NAME,
                        t.ENGINE,
                        t.TABLE_ROWS,
                        GROUP_CONCAT(DISTINCT kcu.COLUMN_NAME ORDER BY kcu.ORDINAL_POSITION) as PK_COLUMNS,
                        (SELECT COUNT(*) FROM information_schema.COLUMNS c
                         WHERE c.TABLE_SCHEMA = t.TABLE_SCHEMA
                         AND c.TABLE_NAME = t.TABLE_NAME
                         AND c.COLUMN_NAME = 'id') as HAS_ID_COLUMN,
                        (SELECT COUNT(*) FROM information_schema.STATISTICS s
                         WHERE s.TABLE_SCHEMA = t.TABLE_SCHEMA
                         AND s.TABLE_NAME = t.TABLE_NAME
                         AND s.COLUMN_NAME = 'id') as ID_IS_INDEXED,
                        (SELECT COUNT(*) FROM information_schema.COLUMNS c
                         WHERE c.TABLE_SCHEMA = t.TABLE_SCHEMA
                         AND c.TABLE_NAME = t.TABLE_NAME
                         AND c.COLUMN_NAME = 'id'
                         AND c.EXTRA LIKE '%auto_increment%') as ID_IS_AUTO_INCREMENT
                    FROM information_schema.TABLES t
                    LEFT JOIN information_schema.TABLE_CONSTRAINTS tc
                        ON t.TABLE_SCHEMA = tc.TABLE_SCHEMA
                        AND t.TABLE_NAME = tc.TABLE_NAME
                        AND tc.CONSTRAINT_TYPE = 'PRIMARY KEY'
                    LEFT JOIN information_schema.KEY_COLUMN_USAGE kcu
                        ON tc.TABLE_SCHEMA = kcu.TABLE_SCHEMA
                        AND tc.TABLE_NAME = kcu.TABLE_NAME
                        AND tc.CONSTRAINT_NAME = kcu.CONSTRAINT_NAME
                    WHERE t.TABLE_SCHEMA = ?
                        AND t.TABLE_TYPE = 'BASE TABLE'
                    GROUP BY t.TABLE_NAME, t.ENGINE, t.TABLE_ROWS
                    ORDER BY t.TABLE_NAME
                    """;

                try (java.sql.PreparedStatement pstmt = conn.prepareStatement(query)) {
                    pstmt.setString(1, database);
                    try (java.sql.ResultSet rs = pstmt.executeQuery()) {
                        while (rs.next()) {
                            JSONObject tableInfo = new JSONObject();
                            tableInfo.put("name", rs.getString("TABLE_NAME"));
                            tableInfo.put("engine", rs.getString("ENGINE"));
                            tableInfo.put("rowCount", rs.getLong("TABLE_ROWS"));
                            tableInfo.put("hasIdColumn", rs.getInt("HAS_ID_COLUMN") > 0);
                            tableInfo.put("idIsIndexed", rs.getInt("ID_IS_INDEXED") > 0);
                            tableInfo.put("idIsAutoIncrement", rs.getInt("ID_IS_AUTO_INCREMENT") > 0);

                            String pkColumns = rs.getString("PK_COLUMNS");
                            boolean hasPK = pkColumns != null && !pkColumns.isEmpty();
                            tableInfo.put("hasPrimaryKey", hasPK);

                            if (hasPK) {
                                JSONArray pkArray = new JSONArray();
                                for (String col : pkColumns.split(",")) {
                                    pkArray.put(col.trim());
                                }
                                tableInfo.put("primaryKeyColumns", pkArray);
                            } else {
                                tableInfo.put("primaryKeyColumns", new JSONArray());
                            }

                            tables.put(tableInfo);
                        }
                    }
                }
            }

            result.put("success", true);
            result.put("database", database);
            result.put("tables", tables);

        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Primary keys: the tables of " + database + " not read", e);
            result.put("success", false);
            result.put("error", I18n.tr("server.db.analyzeError", java.util.Map.of("error", ExchangeHelpers.failure(e))));
        }

        return result;
    }
}
