package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * The dumps in the export folder (GET), newest first, as the import's list (SqlFilesList.list): the regular files whose
 * name is a file name, never a link. The folder is said, for who takes the files from it; a file by its name only.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 each file's whole path was in the answer, the folder was
 * made (open to everyone) when it was not there, a link was listed and followed, and an exception's text went on the page.
 */
public class SqlExportsList implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(SqlExportsList.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            Path dir = Path.of(SqlJobs.getSqlExportsDir());
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true)
                    .put("directory", dir.toAbsolutePath().toString()).put("files", SqlFilesList.list(dir, ".sql", ".sql.gz")));
        }, "GET");
    }
}
