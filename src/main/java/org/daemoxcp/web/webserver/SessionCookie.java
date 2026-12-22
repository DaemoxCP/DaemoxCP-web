package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;

import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The session cookie of a request: its name is in the panel's configuration (WebConfig), its value is the session's
 * token. One reading for the whole panel, the one the access check uses (SessionView, Access.guard).
 *
 * <p>Until 28/11/2026 every handler had its own copy (39 of them, in ten versions), most reading the name from the
 * database at each request into a static field shared by every request (COOKIE_NAME), and splitting the header in
 * their own way: a handler could read another cookie than the one the access check had just accepted (CLASS-SPLIT.md,
 * stage 3d).
 */
public final class SessionCookie {

    private static final Logger LOGGER = Logger.getLogger(SessionCookie.class.getName());

    private SessionCookie() {}

    /** The session cookie's name, from the panel's configuration. */
    public static String name() {
        return WebConfig.cookieName();
    }

    /** The session's token in this request's cookies, or null. */
    public static String token(HttpExchange exchange) {
        try {
            return token(exchange.getRequestHeaders().get("Cookie"), name());
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "session cookie", e);
            return null;
        }
    }

    /**
     * The value of the cookie named {@code name} in these Cookie headers ("a=1; b=2"), or null. Each pair is split at its
     * first "=", the name and the value without spaces around them. Pure.
     */
    static String token(List<String> cookieHeaders, String name) {
        if (name == null || name.isEmpty() || cookieHeaders == null) return null;
        for (String header : cookieHeaders) {
            if (header == null) continue;
            for (String pair : header.split(";")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && pair.substring(0, eq).trim().equals(name)) return pair.substring(eq + 1).trim();
            }
        }
        return null;
    }
}
