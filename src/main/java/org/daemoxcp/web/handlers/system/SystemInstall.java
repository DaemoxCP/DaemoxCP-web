package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.system.InstallCheck;
import org.daemoxcp.web.system.OutsideCheck;
import org.daemoxcp.web.system.ServerAddresses;
import org.daemoxcp.web.system.VirtualHost;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.daemoxcp.web.webserver.WebConfig;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/**
 * The installation looked at from beginning to end (the Server page), and who can open the panel (the Settings page):
 * the administrator's address, the Cloudflare rule for it, and what a stranger gets from the panel's name. They only
 * read; nothing about the administrator's addresses is kept.
 *
 * <p>Actions of {@link SystemApi}, answered from its table (CLASS-SPLIT.md, stage 3).
 */
final class SystemInstall {

    private SystemInstall() {}

    /** The action "install_check": a slow read, it also asks for the panel through Cloudflare. */
    static JSONObject actionInstallCheck(SystemCall call) {
        return InstallCheck.report();
    }

    /** The action "panel_door_status": what the guide needs to write the rule. */
    static JSONObject actionPanelDoorStatus(SystemCall call) {
        WebConfig.Panel panel = WebConfig.panel();
        String name = panel.host() == null ? "" : panel.host().toLowerCase(Locale.ROOT);
        ServerAddresses.State s = ServerAddresses.read();
        JSONArray server = new JSONArray();
        for (String a : s.v4().addresses()) server.put(a);
        for (String a : s.v6().addresses()) server.put(a);
        return new JSONObject().put("success", true).put("name", name)
                .put("named", org.daemoxcp.web.security.PemTls.dnsName(name)).put("port", panel.port())
                .put("address", RequestOrigin.getRealIpAddress(call.exchange())).put("server", server)
                .put("shared", shared(name, VirtualHost.inventoryRead()));
    }

    /** The action "panel_door_check": a slow read, what a stranger gets from the panel's name. */
    static JSONObject actionPanelDoorCheck(SystemCall call) {
        WebConfig.Panel panel = WebConfig.panel();
        int port;
        try {
            port = Integer.parseInt(panel.port());
        } catch (NumberFormatException e) {
            port = 0;
        }
        return OutsideCheck.check(panel.host(), port).json();
    }

    /**
     * Whether a site of this server is in the panel's own domain: then a rule for the whole domain would close the site
     * too, and the guide proposes the one for the panel's name. Pure.
     */
    static boolean shared(String name, List<String> sites) {
        int dot = name.indexOf('.');
        if (dot < 0 || sites == null) return false;
        String domain = name.substring(dot + 1);
        return sites.stream().map(s -> s.toLowerCase(Locale.ROOT)).anyMatch(s -> s.equals(domain) || s.endsWith("." + domain));
    }
}
