package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.json.JSONObject;

/**
 * The machine the panel runs on: its restart, its time zone, the panel's automatic start (rc.d).
 *
 * <p>Actions of {@link SystemApi}, answered from its table (CLASS-SPLIT.md, stage 3).
 */
final class SystemServer {

    private SystemServer() {}

    /** The action "reboot_preview". */
    // ---------- server reboot ----------
    // The preview only reads. The one that acts asks for a confirmation typed
    // by hand: it is the only action of the panel that interrupts the service.
    static JSONObject actionRebootPreview(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.ServerReboot.reboot(false, 1); return resp;
    }

    /** The action "reboot_now". */
    static JSONObject actionRebootNow(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        if (!"REBOOT THE SERVER".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
            return resp;
        }
        resp = org.daemoxcp.web.system.ServerReboot.reboot(true, req.optInt("minutes", 1));
        return resp;
    }

    /** The action "reboot_cancel". */
    static JSONObject actionRebootCancel(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.ServerReboot.cancelReboot(); return resp;
    }

    /** The action "time_status": the server's clock, its time zone and the ones there are. */
    static JSONObject actionTimeStatus(SystemCall call) throws Exception {
        return org.daemoxcp.web.system.TimeSetup.status();
    }

    /** The action "time_zone": the server's time zone, and nothing else. */
    static JSONObject actionTimeZone(SystemCall call) throws Exception {
        String before = org.daemoxcp.web.system.SystemTimeZone.current(), zone = call.req().optString("zone", "");
        JSONObject resp = org.daemoxcp.web.system.TimeSetup.change(zone);
        if (resp.optBoolean("success"))
            AuthStore.audit(Main.sessionsManager.getUsername(call.sessionId()), "SERVER_TIME_ZONE", before + " -> " + zone, RequestOrigin.getRealIpAddress(call.exchange()));
        return resp;
    }

    /** The action "time_clock": FreeBSD's ntpd turned on. */
    static JSONObject actionTimeClock(SystemCall call) throws Exception {
        JSONObject r = org.daemoxcp.web.system.TimeSetup.clock();
        if (r.optBoolean("success")) AuthStore.audit(Main.sessionsManager.getUsername(call.sessionId()), "SERVER_CLOCK", "ntpd on", RequestOrigin.getRealIpAddress(call.exchange()));
        return r;
    }

    /** The action "dns_status": whom the server asks for names, what can be chosen, and a change at work. */
    static JSONObject actionDnsStatus(SystemCall call) throws Exception {
        return org.daemoxcp.web.system.DnsSetup.status();
    }

    /** The action "dns_check": the checks on the DNS as it is. */
    static JSONObject actionDnsCheck(SystemCall call) throws Exception {
        return org.daemoxcp.web.system.DnsSetup.startCheck();
    }

    /** The action "dns_change": it begins, and goes on by itself; how it ended goes in the audit log too. */
    static JSONObject actionDnsChange(SystemCall call) throws Exception {
        String user = Main.sessionsManager.getUsername(call.sessionId()), ip = RequestOrigin.getRealIpAddress(call.exchange());
        String before = String.valueOf(org.daemoxcp.web.system.DnsSetup.now());
        return org.daemoxcp.web.system.DnsSetup.start(call.req().optString("kind", ""), call.req().optString("servers", ""),
                (done, now) -> AuthStore.audit(user, done ? "SERVER_DNS" : "SERVER_DNS_NOT_CHANGED", before + " -> " + now, ip));
    }

    /** The action "hand_status": what is not as the panel writes it (HandPlaces). */
    static JSONObject actionHandStatus(SystemCall call) throws Exception {
        return new JSONObject().put("success", true).put("items", org.daemoxcp.web.system.HandPlaces.shown(call.req().optBoolean("now")));
    }

    /** The action "hand_choose": one of them left as it is, or put as the panel writes it. */
    static JSONObject actionHandChoose(SystemCall call) throws Exception {
        String id = call.req().optString("id", ""), text = call.req().optString("text", "");
        boolean use = "panel".equals(text);
        if (!id.matches("[a-z0-9-]{1,40}(:[A-Za-z0-9._-]{1,253})?") || !use && !"mine".equals(text))
            return new JSONObject().put("success", false).put("error", I18n.tr("server.hand.unknown"));
        JSONObject resp = org.daemoxcp.web.system.HandPlaces.choose(id, use);
        AuthStore.audit(Main.sessionsManager.getUsername(call.sessionId()), !resp.optBoolean("success") ? "HAND_EDIT_NOT_CHANGED" : use ? "HAND_EDIT_REPLACED" : "HAND_EDIT_KEPT", id,
                RequestOrigin.getRealIpAddress(call.exchange()));
        return resp;
    }

    /** The action "panel_name_status": the panel's name, and the one this page was opened with when it is another. */
    static JSONObject actionPanelNameStatus(SystemCall call) throws Exception {
        return org.daemoxcp.web.system.PanelName.status(host(call));
    }

    /** The action "panel_name": the name this page was opened with becomes the panel's. */
    static JSONObject actionPanelName(SystemCall call) throws Exception {
        String before = org.daemoxcp.web.security.PfPolicy.panelName(), name = host(call);
        JSONObject resp = org.daemoxcp.web.system.PanelName.change(name);
        if (resp.optBoolean("success"))
            AuthStore.audit(Main.sessionsManager.getUsername(call.sessionId()), "PANEL_NAME", before + " -> " + name, RequestOrigin.getRealIpAddress(call.exchange()));
        return resp;
    }

    /** The name the request came with, without the port. HostCheck has let it in already. */
    private static String host(SystemCall call) {
        return org.daemoxcp.web.webserver.HostCheck.hostName(call.exchange().getRequestHeaders().getFirst("Host"));
    }

    /** The action "rc_status". */
    // ---------- automatic start of the panel (rc.d) ----------
    // The two actions that write ask for a confirmation typed by hand: an
    // "are you sure?" gets clicked by reflex, a word to type does not.
    static JSONObject actionRcStatus(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.RcService.status(); return resp;
    }

    /** The action "rc_preview". */
    static JSONObject actionRcPreview(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.RcService.install(false); return resp;
    }

    /** The action "rc_install". */
    static JSONObject actionRcInstall(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        if (!"INSTALL RC".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
        } else {
            resp = org.daemoxcp.web.system.RcService.install(true);
        }
        return resp;
    }

    /** The action "rc_remove_preview". */
    static JSONObject actionRcRemovePreview(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.RcService.remove(false); return resp;
    }

    /** The action "rc_remove". */
    static JSONObject actionRcRemove(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        if (!"REMOVE RC".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
        } else {
            resp = org.daemoxcp.web.system.RcService.remove(true);
        }
        return resp;
    }
}
