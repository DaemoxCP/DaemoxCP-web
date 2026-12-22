package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.security.SafeNames;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * POST {fileName}, the session's CSRF token in the X-CSRF-Token header: one dump of the export folder deleted, given by
 * its name alone (a regular file directly in the folder, never a link, never a dump an export is still writing). The line
 * SQL_EXPORT_DELETED says who deleted which.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 the token came in the body, the body was read whole
 * whatever its size, a name was checked only for "/" and "..", a link in the folder was taken for a dump, another method
 * was refused in English without the methods allowed, an exception's text went on the page (inside a JSON string, not
 * escaped), and no line was written.
 */
public class SqlExportDelete implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(SqlExportDelete.class.getName());

    /** The longest body: a file's name and nothing else to read. Beyond it 413, never read further. */
    static final int MAX_BODY = 4096;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            String name = request.optString("fileName", "");
            if (!SafeNames.fileName(name)) {
                ExchangeHelpers.fail(exchange, 400, "server.sqlExport.badName");
                return;
            }
            Path file;
            try {
                file = SafeNames.fileIn(Path.of(SqlJobs.getSqlExportsDir()), name);
            } catch (IllegalArgumentException notThere) {
                ExchangeHelpers.fail(exchange, 404, "server.sqlExport.notFound");
                return;
            }
            if (SqlJobs.writing(file)) {
                ExchangeHelpers.fail(exchange, 409, "server.sqlExport.stillRunning");
                return;
            }
            boolean deleted;
            try {
                deleted = Files.deleteIfExists(file);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "SQL export " + name + " not deleted", e);
                deleted = false;
            }
            ExchangeHelpers.audit(exchange, sessionId, "SQL_EXPORT_DELETED", "file=" + name + " success=" + deleted);
            if (deleted) ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true));
            else ExchangeHelpers.fail(exchange, 500, "server.sqlExport.deleteFailed");
        }, "POST");
    }
}
