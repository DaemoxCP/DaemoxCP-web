package org.daemoxcp.web.handlers.system;

import com.sun.net.httpserver.HttpExchange;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.json.JSONObject;

/**
 * The periodic report by email: its settings, the SMTP password, a test of the server, a preview, a report sent
 * now.
 *
 * <p>Actions of {@link SystemApi}, answered from its table (CLASS-SPLIT.md, stage 3).
 */
final class SystemReport {

    private SystemReport() {}

    /** The action "report_status". */
    // ---------- periodic report by email ----------
    // This server has no mail of its own: the SMTP credentials are provided by whoever
    // installs the panel, and they never go back to the browser.
    static JSONObject actionReportStatus(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.PeriodicReport.status(); return resp;
    }

    /** The action "report_save". */
    // The report's settings are also the ones the login codes go out with: every change in the audit log
    // (r22), with what changed and never the password.
    static JSONObject actionReportSave(SystemCall call) throws Exception {
        HttpExchange exchange = call.exchange();
        String sessionId = call.sessionId();
        JSONObject req = call.req();
        JSONObject resp;
        resp = org.daemoxcp.web.system.PeriodicReport.saveSettings(req);
        if (resp.optBoolean("success"))
            org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(sessionId), "REPORT_SETTINGS",
                    "smtp " + resp.optString("host") + ":" + resp.optString("port") + " " + resp.optString("security")
                            + ", user " + (resp.optString("user").isEmpty() ? "(none)" : resp.optString("user"))
                            + ", sender " + resp.optString("sender")
                            + ", recipient " + resp.optString("recipient") + ", " + resp.optString("frequency") + " at "
                            + resp.optString("hour") + ", " + (resp.optBoolean("active") ? "on" : "off")
                            + (req.optString("password", "").isEmpty() ? "" : ", new password"),
                    RequestOrigin.getRealIpAddress(exchange));
        return resp;
    }

    /** The action "report_password_clear". */
    static JSONObject actionReportPasswordClear(SystemCall call) throws Exception {
        HttpExchange exchange = call.exchange();
        String sessionId = call.sessionId();
        JSONObject resp;
        resp = org.daemoxcp.web.system.PeriodicReport.clearPassword();
        if (resp.optBoolean("success"))
            org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(sessionId), "REPORT_PASSWORD_CLEARED",
                    "the SMTP password removed", RequestOrigin.getRealIpAddress(exchange));
        return resp;
    }

    /** The action "report_test". */
    static JSONObject actionReportTest(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.PeriodicReport.testSmtp(); return resp;
    }

    /** The action "report_preview". */
    static JSONObject actionReportPreview(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.PeriodicReport.preview(); return resp;
    }

    /** The action "report_send". */
    static JSONObject actionReportSend(SystemCall call) throws Exception {
        HttpExchange exchange = call.exchange();
        String sessionId = call.sessionId();
        JSONObject req = call.req();
        JSONObject resp;
        // Sends mail to a real address: explicit confirmation, as for every
        // action that leaves this machine.
        if (!"SEND".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
            return resp;
        }
        String a = req.optString("recipient", "");
        if (a.isEmpty()) a = org.daemoxcp.web.system.PeriodicReport.savedRecipient();
        resp = org.daemoxcp.web.system.PeriodicReport.sendNow(a);
        org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(sessionId), "REPORT_SENT",
                "to " + (org.daemoxcp.web.system.SmtpClient.isValidEmail(a) ? a : "an invalid address") + ": "
                        + (resp.optBoolean("success") ? "accepted by the SMTP server" : "NOT sent"),
                RequestOrigin.getRealIpAddress(exchange));
        return resp;
    }
}
