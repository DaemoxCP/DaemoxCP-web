package org.daemoxcp.web.handlers.services;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * GET /services_status?service=1|2|3: whether nginx, PHP-FPM or MySQL is running, for the Home, as
 * {@code {"success": true, "running": true|false}}. It runs service_manager.sh with that service's status action (the
 * numbers differ: nginx and PHP-FPM 5, MySQL 4) and changes nothing; PHP-FPM, once every site runs in a jail, is the
 * jails' (SitesToJails.homeFpm). Access checks the permission before this point.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method was refused with "Invalid data" and
 * without {@code Allow}, the Host and the session were not looked at here, and the state was the answer's "success", so
 * that a page refused (a session gone) was shown as a service stopped.
 */
public class ServiceStatus implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(ServiceStatus.class.getName());

    private static final java.util.Map<String, Integer> STATUS_ACTION = java.util.Map.of("1", 5, "2", 5, "3", 4);

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            String service = ExchangeHelpers.param(exchange.getRequestURI().getRawQuery(), "service");
            Integer action = service == null ? null : STATUS_ACTION.get(service);
            if (action == null) {
                ExchangeHelpers.fail(exchange, 400, "server.common.badData");
                return;
            }
            // PHP-FPM once every site runs in a jail (PHP-JAILS.md stage 3): the jails', not the server's, which is off.
            boolean running = service.equals("2") && ServiceAction.jails.getAsBoolean()
                    ? ServiceAction.jailFpm.test(5)
                    : "completed".equals(ServiceAction.script.run(Integer.parseInt(service), action));
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("running", running));
        }, "GET");
    }
}
