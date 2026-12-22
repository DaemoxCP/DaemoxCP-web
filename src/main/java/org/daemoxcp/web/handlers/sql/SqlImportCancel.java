package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * POST {jobId}, the session's CSRF token in the X-CSRF-Token header: a running import stopped (SqlImportJob.cancel: the
 * job cancelled first, then mysql stopped). The line SQL_IMPORT_CANCELLED says who stopped which import.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 the token came in the body, the body was read whole
 * whatever its size, any text was looked up as a job, mysql was stopped before the job was marked (its exit could turn
 * "cancelled" into "error"), another method was refused in English without the methods allowed, an exception's text
 * went on the page, and no line was written.
 */
public class SqlImportCancel implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(SqlImportCancel.class.getName());

    /** The longest body: a job's identifier and nothing else to read. Beyond it 413, never read further. */
    static final int MAX_BODY = 1024;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            String jobId = SqlJobs.jobIdOrRefuse(exchange, request.optString("jobId", ""));
            if (jobId == null) return;
            SqlImportJob job = SqlJobs.importJobs.get(jobId);
            if (job == null) {
                ExchangeHelpers.fail(exchange, 404, "server.dbDelete.unknownJob");
                return;
            }
            if (!job.cancel(I18n.tr("server.w.SqlImportCancel.1"))) {
                ExchangeHelpers.fail(exchange, 409, "server.sqlImport.notRunning");
                return;
            }
            ExchangeHelpers.audit(exchange, sessionId, "SQL_IMPORT_CANCELLED", "database=" + job.database + " file="
                    + java.nio.file.Path.of(job.sqlFile).getFileName());
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.sqlImport.cancelled")));
        }, "POST");
    }
}
