package org.daemoxcp.web.handlers.system;

import com.sun.net.httpserver.HttpExchange;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.json.JSONObject;

/**
 * The network: the trusted proxy (Cloudflare's lists), whom the panel's port answers, port 80, the server's
 * addresses and the family the sites and the panel use.
 *
 * <p>Actions of {@link SystemApi}, answered from its table (CLASS-SPLIT.md, stage 3).
 */
final class SystemNetwork {

    private SystemNetwork() {}

    /** The action "proxy_status". */
    // ---------- trusted proxy ranges ----------
    // "proxy_status" shows the list in use without touching the network; "proxy_check" downloads
    // Cloudflare's official lists and takes them if they pass the checks (CloudflareRanges), as the
    // daily check does; "panel_port_from" chooses where the panel's port is let in from (PfPolicy).
    static JSONObject actionProxyStatus(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.CloudflareRanges.status()
                               .put("panelPort", org.daemoxcp.web.security.PfPolicy.panelPortStatus()); return resp;
    }

    /** The action "proxy_check". */
    // The official lists downloaded, compared, and taken if they pass the checks (CloudflareRanges).
    static JSONObject actionProxyCheck(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.CloudflareRanges.checkNow()
                               .put("panelPort", org.daemoxcp.web.security.PfPolicy.panelPortStatus()); return resp;
    }

    /** The action "proxy_accept". */
    // The lists a check kept aside (more than half of a family gone), taken by a person.
    static JSONObject actionProxyAccept(SystemCall call) throws Exception {
        HttpExchange exchange = call.exchange();
        String sessionId = call.sessionId();
        JSONObject resp;
        resp = org.daemoxcp.web.system.CloudflareRanges.acceptPending()
                .put("panelPort", org.daemoxcp.web.security.PfPolicy.panelPortStatus());
        org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(sessionId), "CLOUDFLARE_LIST_TAKEN",
                resp.optBoolean("success") ? "Cloudflare's lists kept aside (more than half of a family gone) taken by hand"
                        : "NOT taken: " + resp.optString("error", "?"), RequestOrigin.getRealIpAddress(exchange));
        return resp;
    }

    /** The action "panel_port_from". */
    // The panel's port only from Cloudflare, or from every address: the setting, and pf at once.
    static JSONObject actionPanelPortFrom(SystemCall call) throws Exception {
        HttpExchange exchange = call.exchange();
        String sessionId = call.sessionId();
        JSONObject req = call.req();
        JSONObject resp;
        String from = req.optString("from", "");
        resp = org.daemoxcp.web.security.PfPolicy.setPanelFrom(from);
        if (resp.optBoolean("success"))
            org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(sessionId), "PANEL_PORT_FROM",
                    from + " (port " + resp.optInt("port") + ", Cloudflare only now: " + resp.optBoolean("cloudflareOnly") + ")",
                    RequestOrigin.getRealIpAddress(exchange));
        return resp;
    }

    /** The action "http_redirect_status". */
    // Port 80: closed (the default), or open only to send http:// to https:// (HttpRedirect).
    static JSONObject actionHttpRedirectStatus(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.HttpRedirect.status(); return resp;
    }

    /** The action "http_redirect". */
    static JSONObject actionHttpRedirect(SystemCall call) throws Exception {
        HttpExchange exchange = call.exchange();
        String sessionId = call.sessionId();
        JSONObject req = call.req();
        JSONObject resp;
        boolean wanted = req.optBoolean("on", false);
        resp = org.daemoxcp.web.system.HttpRedirect.set(wanted);
        org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(sessionId), "HTTP_REDIRECT",
                (wanted ? "port 80 sends http:// to https://" : "port 80 closed")
                        + (resp.optBoolean("success") ? "" : " NOT done: " + resp.optString("error", "?")), RequestOrigin.getRealIpAddress(exchange));
        return resp;
    }

    /** The action "addresses_status". */
    // ---------- the server's addresses and the family the sites and the panel accept ----------
    // ServerAddressesApi: the guide's state, its steps, the family (pf). via is the connection as pf sees it.
    static JSONObject actionAddressesStatus(SystemCall call) throws Exception {
        HttpExchange exchange = call.exchange();
        JSONObject req = call.req();
        JSONObject resp;
        resp = org.daemoxcp.web.system.ServerAddressesApi.status(req.optString("goal", ""), RequestOrigin.tcpPeer(exchange));
        return resp;
    }

    /** The action "addresses_step". */
    static JSONObject actionAddressesStep(SystemCall call) throws Exception {
        HttpExchange exchange = call.exchange();
        String sessionId = call.sessionId();
        JSONObject req = call.req();
        JSONObject resp;
        resp = org.daemoxcp.web.system.ServerAddressesApi.step(req, RequestOrigin.tcpPeer(exchange));
        String what = req.optString("step", "?").replaceAll("[^a-z0-9-]", "");
        org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(sessionId),
                "SERVER_ADDRESSES_" + what.toUpperCase(java.util.Locale.ROOT).replace('-', '_') + (resp.optBoolean("success") ? "" : "_FAILED"),
                ("add-ipv6".equals(what) ? req.optString("address", "").replaceAll("[^0-9A-Fa-f:.]", "") + "/" + req.optInt("prefix", 64) + " " : "")
                        + resp.optString("journal", ""), RequestOrigin.getRealIpAddress(exchange));
        return resp;
    }

    /** The action "ip_family". */
    static JSONObject actionIpFamily(SystemCall call) throws Exception {
        HttpExchange exchange = call.exchange();
        String sessionId = call.sessionId();
        JSONObject req = call.req();
        JSONObject resp;
        resp = org.daemoxcp.web.system.ServerAddressesApi.family(req.optString("family", ""), req.optBoolean("confirmed", false), RequestOrigin.tcpPeer(exchange));
        if (!resp.optBoolean("confirm"))
            org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(sessionId),
                    resp.optBoolean("success") ? "IP_FAMILY_CHANGED" : "IP_FAMILY_CHANGE_FAILED",
                    req.optString("family", "").replaceAll("[^a-z0-9]", "") + (resp.optBoolean("success") ? "" : " NOT done: " + resp.optString("error", "?")),
                    RequestOrigin.getRealIpAddress(exchange));
        return resp;
    }
}
