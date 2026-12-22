package org.daemoxcp.web.handlers.mysql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * POST {database, confirm_text}, the session's CSRF token in the X-CSRF-Token header: a panel database emptied (page
 * "Empty database"); the logic is in EmptyDatabase. The line MYSQL_DB_EMPTIED says who emptied which, how many objects
 * went and whether all of them did.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 the token came in the body and no line was written.
 */
public class TruncateDatabaseApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(TruncateDatabaseApi.class.getName());

    /** The longest body: a database's name and its confirmation phrase. Beyond it 413, never read further. */
    static final int MAX_BODY = 2048;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            String database = request.optString("database", "");
            org.daemoxcp.web.system.EmptyDatabase.Result r = org.daemoxcp.web.system.EmptyDatabase.run(
                    database, request.optString("confirm_text", ""), Main.sessionsManager.getUsername(sessionId));
            // A line when MySQL was asked to drop something (the answer has the counts), never for a refusal before it.
            if (r.body().has("total_dropped"))
                ExchangeHelpers.audit(exchange, sessionId, "MYSQL_DB_EMPTIED", "database=" + database + " dropped="
                        + r.body().optInt("total_dropped") + " success=" + r.body().optBoolean("success"));
            ExchangeHelpers.json(exchange, r.status(), r.body());
        }, "POST");
    }
}
