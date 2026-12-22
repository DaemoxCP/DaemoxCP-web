package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.system.WorkOps;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * The sites the panel has ({@code GET /get_vhosts}): {@code {"success": true, "sites": [names]}}, said by root (the names
 * VirtualHost gives, each a regular file): this page runs in the work part, which cannot read the sites' folder
 * (SITES-OUT-OF-ROOT.md stage 6c). Root's refusal, or no answer from it, is the panel's 500 (ExchangeHelpers.serve), its
 * reason in the log.
 *
 * <p>Until 05/12/2026 any file ending in .conf was listed. Until 06/12/2026 the answer was a bare list and a refusal a
 * list holding {@code {"error": true, "message"}}, the method was asked before the session (PAGES-SHAPE.md section 17).
 * Until 18/12/2026 a folder that could not be read was an empty list, "no sites": now root refuses it, said as above.
 */
public class ListVhosts implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(ListVhosts.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> SiteApi.send(exchange, 200, new JSONObject().put("success", true)
                .put("sites", WorkOps.call("sites_list", new JSONObject()).getJSONArray("sites"))), "GET");
    }
}
