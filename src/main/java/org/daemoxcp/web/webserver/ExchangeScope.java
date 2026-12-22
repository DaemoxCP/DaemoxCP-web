package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;

import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Values that belong to one request, kept beside its exchange.
 *
 * <p>Not {@link HttpExchange#setAttribute}: in the JDK's HTTP server an exchange's attributes are its HttpContext's,
 * shared by every request to the same route. Found at stage 6 of PRIVILEGE-SEPARATION.md (27/11/2026): the session read
 * once per request was kept there, and every later request to /home got the first session's (its CSRF token, its
 * administrator's name and menu) until the panel restarted. The pages carry no data, and the root part checks every
 * API's own session, so nothing else leaked; Chrome on the VM showed the same token for two different sign-ins.
 *
 * <p>Here the key is the exchange itself (its identity: HttpExchange does not define equals), weakly: the values go
 * with the exchange.
 */
public final class ExchangeScope {

    private ExchangeScope() {}

    private static final Map<HttpExchange, Map<String, Object>> VALUES = new WeakHashMap<>();

    public static synchronized Object get(HttpExchange exchange, String name) {
        Map<String, Object> m = VALUES.get(exchange);
        return m == null ? null : m.get(name);
    }

    public static synchronized void put(HttpExchange exchange, String name, Object value) {
        VALUES.computeIfAbsent(exchange, x -> new HashMap<>()).put(name, value);
    }
}
