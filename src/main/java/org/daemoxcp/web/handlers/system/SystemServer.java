package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * The machine the panel runs on: its restart, the panel's automatic start (rc.d), fail2ban.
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

    /** The action "f2b_status". */
    // ---------- the access guard (fail2ban) ----------
    // Installing a package and writing to /etc/pf.conf are not things for a
    // distracted click: the confirmation is typed by hand as for rc.d.
    static JSONObject actionF2bStatus(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.Fail2ban.status(); return resp;
    }

    /** The action "f2b_preview". */
    static JSONObject actionF2bPreview(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.Fail2ban.install(false); return resp;
    }

    /** The action "f2b_install". */
    static JSONObject actionF2bInstall(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        if (!"INSTALL FAIL2BAN".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
        } else {
            resp = org.daemoxcp.web.system.Fail2ban.install(true);
        }
        return resp;
    }
}
