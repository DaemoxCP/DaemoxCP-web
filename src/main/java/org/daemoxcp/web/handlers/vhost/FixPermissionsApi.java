package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONObject;

import java.io.IOException;
import java.util.logging.Logger;

/**
 * A site's files given back their permissions: {@code POST {"domain"}} with the X-CSRF-Token header. An isolated site
 * gets the isolation's, another one u=rwX,go=rX walked without following links.
 *
 * <p>Until 05/12/2026 the token was compared with equals, the body read whole whatever its size, the name trimmed, and an
 * unexpected error put its own text on the page; now each is as in SiteApi, with an audit line (SITES-OUT-OF-ROOT.md 6a).
 * Since stage 6c the page runs in the work part and root does the work and writes the line (SiteOps). Until 06/12/2026
 * an isolated site whose files were not all done was a 200 with {@code "success": false}, and a name that was not a text
 * was taken as one; now the first is a 500 and the second refused (PAGES-SHAPE.md section 17).
 */
public class FixPermissionsApi implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(FixPermissionsApi.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!SiteApi.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, SiteAudit.MAX_BODY);
            if (request == null) return;
            // The name as it came, never trimmed (rule r4).
            String domain = SiteApi.named(exchange, request.opt("domain") instanceof String d ? d : null);
            if (domain == null) return;
            // Done by root, which writes the line (SITES-OUT-OF-ROOT.md stage 6c): this page runs in the work part, which
            // has no right to the sites' files. A site the panel has, its public_html a folder and not a link.
            JSONObject a = org.daemoxcp.web.system.WorkOps.call("site_permissions", new JSONObject().put("domain", domain));
            if (!SiteApi.exists(exchange, a)) return;
            if (a.optBoolean("noPublicHtml")) {
                SiteApi.failText(exchange, 404, I18n.tr("server.vhost.noPublicHtml", java.util.Map.of("name", domain)));
                return;
            }
            // An isolated site has the permissions of the isolation (the site's user, nothing to the others): "go=rX"
            // would reopen them to everyone.
            if (a.getBoolean("isolated")) {
                java.util.List<String> isolated = new java.util.ArrayList<>();
                for (Object e : a.getJSONArray("errors")) isolated.add(String.valueOf(e));
                // Not all done: a failure (500) with what went wrong, never a 200 that says it did not succeed; the steps
                // without the paths in them (rule r19), the log has them whole.
                if (!isolated.isEmpty()) {
                    LOGGER.warning("Permissions of " + domain + " not all given back: " + String.join("; ", isolated));
                    SiteApi.send(exchange, 500, new JSONObject().put("success", false).put("isolated", true)
                            .put("error", I18n.tr("server.site.filesErrors", java.util.Map.of("errors", SiteApi.withoutPaths(String.join("; ", isolated))))));
                    return;
                }
                SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("isolated", true)
                        .put("message", I18n.tr("server.site.permsFixed", java.util.Map.of("name", domain))));
                return;
            }
            SiteApi.send(exchange, 200, new JSONObject().put("success", true)
                    .put("message", I18n.tr("server.vhost.permsFixed", java.util.Map.of("name", domain)))
                    .put("files_fixed", a.getInt("files")).put("dirs_fixed", a.getInt("folders")));
        }, "POST");
    }
}
