package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.security.SafeNames;
import org.daemoxcp.web.webserver.ExchangeHelpers;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.logging.Logger;

/**
 * GET ?file=NAME: one dump of the export folder, as an attachment, given by its name alone (a regular file directly in
 * the folder, never a link, never a dump an export is still writing). The line SQL_EXPORT_DOWNLOADED
 * says who took which, and how many bytes.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 a name was checked only for "/" and "..", a link in the
 * folder was followed (the file it points to was sent, whatever it was), the name went into Content-Disposition as it
 * came, any method was served, and no line was written.
 */
public class SqlExportDownload implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(SqlExportDownload.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            String name = ExchangeHelpers.param(exchange.getRequestURI().getRawQuery(), "file");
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
            // The size from the file opened, so that the length said is the length sent. The folder is the work part's
            // own (0700): nobody else can put a link there between the check above and this opening.
            try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ)) {
                long size = in.size();
                ExchangeHelpers.audit(exchange, sessionId, "SQL_EXPORT_DOWNLOADED", "file=" + name + " bytes=" + size);
                exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                // The name is a file name (letters, digits, "._+-"): nothing in it can close the quotes or the header.
                exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + name + "\"");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, size == 0 ? -1 : size);
                try (OutputStream out = exchange.getResponseBody()) {
                    // transferTo may move less than asked: again until the size, or until the file has nothing more.
                    java.nio.channels.WritableByteChannel to = Channels.newChannel(out);
                    for (long sent = 0, n; sent < size; sent += n)
                        if ((n = in.transferTo(sent, size - sent, to)) <= 0) break;
                }
            }
        }, "GET");
    }
}
