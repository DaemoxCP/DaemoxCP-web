package org.daemoxcp.web.handlers.vhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.List;
import java.util.logging.Logger;

/**
 * GET /vhost_parent_certs?domain=sub.example.com
 *
 * If the requested domain is a SUBDOMAIN of an already existing virtual host
 * (e.g. blog.example.com with vhost "example.com"), returns the certificates of the
 * parent domain so that the "Create Virtual Host" page can prefill them, avoiding
 * manual copy/paste. Looks for the most specific parent that has .crt + .key.
 *
 * <p>Until 06/12/2026 a name that is not one was a 200 {@code {"found": false, "message"}}, a refusal
 * {@code {"error": true, "message"}}, and the method was asked before the session (PAGES-SHAPE.md section 17): now a 400
 * in the pages' shape.
 */
public class VhostParentCertificates implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(VhostParentCertificates.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            // The query as it came, decoded once (until 05/12/2026 decoded twice).
            String domain = SiteApi.param(exchange.getRequestURI().getRawQuery(), "domain");
            // Only the new site's page asks, for the name being typed: a name a new site may take (VirtualHost.newSiteName),
            // else 400 (until 06/12/2026 SecurityUtils.isValidDomain let "a..b" through, a lookup for a name no site can have).
            if (domain == null || !org.daemoxcp.web.system.VirtualHost.newSiteName(domain)) {
                SiteApi.fail(exchange, 400, "server.vhost.domainInvalidShort");
                return;
            }
            // A name of letters, digits, dots and hyphens: in lower case for the lookups (DNS names ignore case).
            String safeDomain = domain.toLowerCase(java.util.Locale.ROOT);

            // The most specific parent site with its certificate and key, looked for by root, which reads the sites'
            // files (SITES-OUT-OF-ROOT.md stage 6c): its certificate and chain, never its private key. Until 28/11/2026 the
            // key went to the page, under sites.view (the viewer role read every parent site's key, measured on the VM);
            // the site's creation copies it on the server (CreateVhost, parentKeyFrom).
            JSONObject parent = org.daemoxcp.web.system.WorkOps.call("site_parent", new JSONObject().put("name", safeDomain));
            JSONObject resp = new JSONObject().put("success", true).put("found", parent.optBoolean("found"));
            if (parent.optBoolean("found"))
                resp.put("parentDomain", parent.getString("parentDomain")).put("certificate", parent.getString("certificate"))
                        .put("keyOnServer", true).put("caCertificate", parent.getString("caCertificate"));
            String[] labels = safeDomain.split("\\.");

            // Cloudflare: is the domain managed on one of the panel's accounts? If so, the records of the immediate parent
            // (to copy) and its own: asked here, in the work part, which holds the tokens (SITES-OUT-OF-ROOT.md stages 6b, 6c).
            if (labels.length >= 3) resp.put("cloudflare", parentAtCloudflare(safeDomain));

            SiteApi.send(exchange, 200, resp);
        }, "GET");
    }

    /** How long the look-up is waited for: the work part asks Cloudflare a few times, each request within 35 seconds. */
    static final long PARENT_SECONDS = 120;

    /**
     * What the work part found at Cloudflare for a new subdomain (CloudflareDns.parent), checked: {"managed": false} when
     * no account holds its zone or the work part gives an answer that is not one (logged); {"managed": false, "unknown":
     * why} when an account could not be asked or the work part did not answer (until 18/12/2026 that was "not on
     * Cloudflare", and the form said nothing); else the account, the zone, the parent's address records and the
     * subdomain's own, "parentNotRead" when the parent's could not be read.
     */
    static JSONObject parentAtCloudflare(String name) {
        JSONObject none = new JSONObject().put("managed", false);
        JSONObject a;
        try {
            a = org.daemoxcp.web.system.CloudflareDns.ask(new JSONObject().put("op", "parent").put("name", name), PARENT_SECONDS);
        } catch (IOException e) {
            LOGGER.warning("vhost_parent_certs: the work part did not answer (parent): " + e.getMessage());
            return none.put("unknown", org.daemoxcp.web.i18n.I18n.tr("server.work.noAnswer"));
        }
        if (Boolean.FALSE.equals(a.opt("managed")) && a.length() == 1) return none;
        if (Boolean.FALSE.equals(a.opt("managed")) && a.length() == 2 && a.has("unknown")) {
            org.daemoxcp.web.i18n.Translated why = org.daemoxcp.web.system.CloudflareDns.said(a.opt("unknown"),
                    java.util.Set.of("server.vhost.dns.accountError"));
            if (why != null) return none.put("unknown", why.here());
            LOGGER.warning("vhost_parent_certs: the work part's answer is not one (parent)");
            return none;
        }
        String parentName = name.substring(name.indexOf('.') + 1);
        String zoneName = org.daemoxcp.web.system.CloudflareDns.hostName(a.optString("zoneName"));
        JSONArray parent = addressRecords(a.optJSONArray("parent")), existing = addressRecords(a.optJSONArray("existing"));
        if (!Boolean.TRUE.equals(a.opt("managed")) || !(a.opt("account") instanceof Integer account) || account < 1 || zoneName == null
                || !(name.equals(zoneName) || name.endsWith("." + zoneName)) || !parentName.equals(a.optString("parentName"))
                || parent == null || existing == null) {
            LOGGER.warning("vhost_parent_certs: the work part's answer is not one (parent)");
            return none;
        }
        JSONObject cf = new JSONObject().put("managed", true).put("accountId", account)
                .put("accountLabel", org.daemoxcp.web.system.CloudflareDns.plain(a.optString("label")))
                .put("zoneName", zoneName).put("parentName", parentName);
        if (!parent.isEmpty()) cf.put("parentRecords", parent);
        if (Boolean.TRUE.equals(a.opt("parentNotRead"))) cf.put("parentNotRead", true);
        if (!existing.isEmpty()) {
            List<String> shown = new java.util.ArrayList<>();
            for (int i = 0; i < existing.length(); i++)
                shown.add(existing.getJSONObject(i).getString("type") + " " + existing.getJSONObject(i).getString("content"));
            cf.put("alreadyExists", true).put("existingContent", String.join(", ", shown));
        }
        return cf;
    }

    /** Address records of the work part, each checked (CloudflareDns.addressContent); null when one is not right. */
    private static JSONArray addressRecords(JSONArray rs) {
        if (rs == null || rs.length() > org.daemoxcp.web.system.CloudflareDns.MAX_ITEMS) return null;
        JSONArray out = new JSONArray();
        for (int i = 0; i < rs.length(); i++) {
            JSONObject r = rs.optJSONObject(i);
            if (r == null || !org.daemoxcp.web.system.CloudflareDns.addressContent(r.optString("type"), r.optString("content"))
                    || !(r.opt("proxied") instanceof Boolean proxied)) return null;
            out.put(new JSONObject().put("type", r.getString("type")).put("content", r.getString("content")).put("proxied", proxied));
        }
        return out;
    }
}
