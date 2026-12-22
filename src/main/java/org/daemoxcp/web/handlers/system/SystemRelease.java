package org.daemoxcp.web.handlers.system;

import com.sun.net.httpserver.HttpExchange;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.json.JSONObject;

/**
 * The panel's own release: the version running, the newest one published, the daily check, and its installation with
 * one click (PanelUpdate, ONE-CLICK-UPDATE.md stage 2).
 *
 * <p>Actions of {@link SystemApi}, answered from its table (CLASS-SPLIT.md, stage 3).
 */
final class SystemRelease {

    private SystemRelease() {}

    /** The action "panel_release": the release check's state, with the update's ("update": PanelUpdate.status). */
    // ---------- the panel's version and the GitHub releases (ReleaseCheck) ----------
    // A release is installed by the update program (daemoxcp-web-update), started by the button below or from a terminal.
    static JSONObject actionPanelRelease(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.ReleaseCheck.status();
        resp.put("update", org.daemoxcp.web.system.PanelUpdate.status());
        return resp;
    }

    /** The action "panel_release_check". */
    static JSONObject actionPanelReleaseCheck(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.ReleaseCheck.checkNow(); return resp;
    }

    /** The action "panel_release_auto". */
    static JSONObject actionPanelReleaseAuto(SystemCall call) throws Exception {
        HttpExchange exchange = call.exchange();
        String sessionId = call.sessionId();
        JSONObject req = call.req();
        JSONObject resp;
        boolean on = req.optBoolean("enabled", true);
        resp = org.daemoxcp.web.system.ReleaseCheck.setEnabled(on);
        org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(sessionId),
                on ? "RELEASE_CHECK_ON" : "RELEASE_CHECK_OFF",
                "daily check of " + org.daemoxcp.web.system.ReleaseCheck.REPOSITORY + " releases", RequestOrigin.getRealIpAddress(exchange));
        return resp;
    }

    /** The action "panel_update_status": where the panel's update is, read every few seconds by its page. */
    static JSONObject actionPanelUpdateStatus(SystemCall call) throws Exception {
        return org.daemoxcp.web.system.PanelUpdate.status();
    }

    /**
     * The action "panel_update_start": the button "Install version X". The word INSTALL typed in the page's dialog,
     * and a recent confirmation of who is asking (system.manage, Access.CONFIRMED); the version must be the one the
     * release check found newer. In the log whether it started, or why not.
     */
    static JSONObject actionPanelUpdateStart(SystemCall call) throws Exception {
        JSONObject req = call.req();
        if (!"INSTALL".equals(req.optString("confirm", "")))
            return new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
        // "release", not "version": in the root routes "version" is a file's fingerprint (RootGate.STRICT).
        String version = req.optString("release", "");
        JSONObject resp = org.daemoxcp.web.system.PanelUpdate.start(version);
        String shown = org.daemoxcp.web.system.PanelUpdate.VERSION.matcher(version).matches() ? version : "?";
        org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(call.sessionId()), "PANEL_UPDATE",
                resp.optBoolean("success") ? "to " + shown + " started: the work part downloads the release, then "
                        + "daemoxcp-web-update installs it" : "to " + shown + " NOT started: " + resp.optString("error"),
                RequestOrigin.getRealIpAddress(call.exchange()));
        return resp;
    }
}
