package org.daemoxcp.web.handlers.services;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.SitesToJails;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * POST {service, action}, two JSON integers, the session's CSRF token in the X-CSRF-Token header: one of the Home's
 * buttons, and only those (service_manager.sh's numbers): NGINX (1) and PHP-FPM (2) start 1, restart 2, reload 3, stop
 * 4; MySQL (3) start 1, restart 2, stop 3. Once every site runs in a jail, PHP-FPM's are the jails' (SitesToJails).
 * Every action is a SERVICE_ACTION line of the audit log, with its outcome.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 another method was refused in English without
 * {@code Allow}, the body was read whole before its size was looked at, the token came in the body, any number from 1
 * to 10 went to the script (MySQL's FLUSH commands and Kafka's services, which no page offers, with MySQL's root
 * password in the script's environment for every one of them), "1" and 1.9 were taken as 1, and a failure was a bare
 * {@code {"error": true}} that the page said as "unknown".
 */
public class ServiceAction implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(ServiceAction.class.getName());

    /** The longest body: two small numbers. Beyond it 413, never read further. */
    static final int MAX_BODY = 256;

    /** The Home's buttons: the service's number, the actions it offers for it. */
    static final Map<Integer, Set<Integer>> OFFERED = Map.of(1, Set.of(1, 2, 3, 4), 2, Set.of(1, 2, 3, 4), 3, Set.of(1, 2, 3));

    /** The services' names as the page shows them. */
    private static final Map<Integer, String> NAMES = Map.of(1, "NGINX", 2, "PHP-FPM", 3, "MySQL");

    /** The script, replaceable by the tests: the service's and the action's numbers, its last line ("completed"). */
    interface Script {
        String run(int service, int action);
    }

    static volatile Script script = (service, action) ->
            executeScript("./install_scripts/service_manager.sh", Integer.toString(service), Integer.toString(action));

    /** Whether PHP-FPM's actions go to the jails, replaceable by the tests. */
    static volatile java.util.function.BooleanSupplier jails = SitesToJails::moved;

    /** The jails' PHP-FPM action (SitesToJails.homeFpm), replaceable by the tests. */
    static volatile java.util.function.IntPredicate jailFpm = SitesToJails::homeFpm;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            // Two JSON integers, one of the Home's pairs: "1", 1.0 or true are refused, never read as a number (r4).
            Object s = request.opt("service"), a = request.opt("action");
            if (!(s instanceof Integer service) || !(a instanceof Integer action)
                    || !OFFERED.getOrDefault(service, Set.of()).contains(action)) {
                ExchangeHelpers.fail(exchange, 400, "server.home.actionRefused");
                return;
            }
            // PHP-FPM once every site runs in a jail (PHP-JAILS.md stage 3): the jails', not the server's, which is off.
            boolean inJails = service == 2 && jails.getAsBoolean();
            boolean done = inJails ? jailFpm.test(action) : "completed".equals(script.run(service, action));
            // After a restart "needs restart" must go away at once, not in thirty seconds.
            org.daemoxcp.web.system.SoftwareVersions.invalidate();
            ExchangeHelpers.audit(exchange, sessionId, "SERVICE_ACTION",
                    describe(service, action) + (inJails ? " where=jails" : "") + " success=" + done);
            if (!done) {
                ExchangeHelpers.failText(exchange, 500, I18n.tr("server.home.actionFailed", Map.of("service", NAMES.get(service))));
                return;
            }
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true));
        }, "POST");
    }

    /** service_manager.sh's numbers in words, for the audit log: "service=php_fpm action=restart". Pure. */
    static String describe(int service, int action) {
        String[] names = {"", "nginx", "php_fpm", "mysql-server"};
        String[] webActions = {"", "start", "restart", "reload", "stop", "status"};
        String[] mysqlActions = {"", "start", "restart", "stop", "status"};
        String name = service >= 1 && service < names.length ? names[service] : String.valueOf(service);
        String what = (service == 1 || service == 2) && action >= 1 && action < webActions.length ? webActions[action]
                : service == 3 && action >= 1 && action < mysqlActions.length ? mysqlActions[action] : String.valueOf(action);
        return "service=" + name + " action=" + what;
    }

    /** How long a service may take to start, stop or restart: MySQL writing out a big buffer pool takes minutes. */
    static volatile java.time.Duration scriptLimit = java.time.Duration.ofMinutes(10);

    /**
     * The script's output on one line ("completed" when it did it), or "failed" when it could not be run or did not
     * end within {@link #scriptLimit}.
     */
    public static String executeScript(String scriptPath, String service, String action) {
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(scriptLimit, "sh", scriptPath, service, action);
        if (r.exitCode() == -2 || r.exitCode() == -3 || r.timedOut()) {
            LOGGER.warning("service_manager.sh " + service + " " + action + (r.timedOut()
                    ? " did not end in " + scriptLimit.toSeconds() + " seconds" : " could not be run"));
            return "failed";
        }
        String out = String.join("", r.output().split("\\R")).trim();
        return r.exitCode() != 0 && out.isEmpty() ? "failed" : out;
    }
}
