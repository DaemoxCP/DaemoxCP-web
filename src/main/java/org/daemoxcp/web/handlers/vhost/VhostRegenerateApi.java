package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * A site's nginx file drawn again from its settings (SiteConfig): {@code POST {"domain"}} with the X-CSRF-Token header.
 *
 * <p>Until 05/12/2026 the token was compared with equals, the body read whole whatever its size, the name trimmed, the
 * certificate's files looked at through links, and an unexpected error put its own text on the page; now each is as in
 * SiteApi, and the action has its audit line (SITES-OUT-OF-ROOT.md stage 6a).
 *
 * <p>Since stage 6c it runs in the work part: root draws the file (WorkOps "site_setting", SiteOps), after checking the
 * site and its certificate's files, and writes the audit line.
 */
public class VhostRegenerateApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(VhostRegenerateApi.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!SiteApi.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, SiteAudit.MAX_BODY);
            if (request == null) return;
            String domain = SiteApi.named(exchange, request.opt("domain") instanceof String d ? d : null);
            if (domain == null) return;
            // Drawn again from its settings (SiteConfig, root's): its caching and PHP error settings kept; refused by
            // nginx, put back as it was. Its certificate and key must be there, as files and not links: the file names them.
            JSONObject r = org.daemoxcp.web.system.WorkOps.call("site_setting", new JSONObject().put("domain", domain));
            if (!SiteApi.exists(exchange, r)) return;
            if (r.optBoolean("certsMissing")) {
                SiteApi.fail(exchange, 400, "server.vhost.certsMissing");
                return;
            }
            if (!r.optBoolean("ok")) {
                String why = r.optString("why");
                LOGGER.warning("Site file of " + domain + " not drawn again: " + why);
                SiteApi.failText(exchange, 500, I18n.tr("server.vhost.regenNotDone", java.util.Map.of("why", SiteApi.withoutPaths(org.daemoxcp.web.system.SiteConfig.said(why)))));
                return;
            }
            LOGGER.info("Regenerated vhost config for: " + domain);
            SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("message", I18n.tr("server.vhost.regenerated")));
        }, "POST");
    }
}
