package org.daemoxcp.web.handlers.account;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.SessionCookie;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * The logout of the current session (rule r14): without a code, the other sessions left as they are. The session's
 * token in its X-CSRF-Token header, looked at before the body, which is read no further than MAX_BODY; the session
 * deleted, its cookie expired, and Clear-Site-Data for what the browser kept of the panel.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md section 14 (06/12/2026): until then another method was refused in English,
 * the token came in the body, a session not there was a 400 in English, and nothing asked the browser to forget what
 * it kept of the panel.
 */
public class Logout implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(Logout.class.getName());

    /** The page sends an empty object: anything longer than this is not a logout's. Beyond it 413, never read further. */
    static final int MAX_BODY = 1000;

    /**
     * What the browser forgets of the panel's origin: its storage (the theme chosen, a notice for the next page) and its
     * cache. Never "cookies": those are cleared for the whole registrable domain, and the sites the panel serves may be
     * on it, each with its own sign-in. The session's cookie is expired by name.
     */
    static final String CLEAR_SITE_DATA = "\"cache\", \"storage\"";

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            // The cookie by the name the session was given (its prefix), expired empty: never the token sent back.
            Object[] session = Main.sessionsManager.Get_Session(sessionId);
            String name = session == null ? SessionCookie.name() : session[0].toString();
            Main.sessionsManager.deleteCookie(sessionId);
            exchange.getResponseHeaders().add("Set-Cookie", name + "=; Path=/; HttpOnly; SameSite=Strict; Secure; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT");
            exchange.getResponseHeaders().set("Clear-Site-Data", CLEAR_SITE_DATA);
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true));
        }, "POST");
    }
}
