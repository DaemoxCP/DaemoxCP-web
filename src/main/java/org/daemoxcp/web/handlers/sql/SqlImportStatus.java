package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * An import's state (GET ?jobId=), or every import's without one. In the pages' shape since PAGES-SHAPE.md: until
 * 06/12/2026 the query was read without its escapes and any value looked up, another method was refused in English
 * without the methods allowed, and an exception's text went on the page.
 */
public class SqlImportStatus implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(SqlImportStatus.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            String query = exchange.getRequestURI().getRawQuery();
            if (ExchangeHelpers.param(query, "jobId") == null) {
                JSONArray jobs = new JSONArray();
                for (SqlImportJob job : SqlJobs.importJobs.values()) jobs.put(job.toJson());
                ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("jobs", jobs));
                return;
            }
            String jobId = SqlJobs.jobId(exchange, query);
            if (jobId == null) return;
            SqlImportJob job = SqlJobs.importJobs.get(jobId);
            if (job == null) {
                ExchangeHelpers.fail(exchange, 404, "server.dbDelete.unknownJob");
                return;
            }
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("job", job.toJson()));
        }, "GET");
    }
}
