package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.PfPolicy;
import org.daemoxcp.web.system.Fail2ban;
import org.daemoxcp.web.system.LoginGuard;
import org.daemoxcp.web.system.SiteBans;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.json.JSONObject;

import java.util.List;
import java.util.Map;

/**
 * The Fail2ban page (28/12/2026): fail2ban itself, who is banned and for how long, the addresses never banned.
 *
 * <p>Actions of {@link SystemApi}, answered from its table (CLASS-SPLIT.md, stage 3). Every change is in the audit log,
 * with who made it, from which address, and what was chosen.
 */
final class SystemGuard {

    private SystemGuard() {}

    private static String you(SystemCall call) {
        return RequestOrigin.getRealIpAddress(call.exchange());
    }

    /** The action "bans_status". */
    static JSONObject actionBansStatus(SystemCall call) {
        return LoginGuard.status(you(call));
    }

    private interface Change { String run() throws Exception; }

    /** A change made and written in the audit log, or why it was not, in the panel's language. */
    private static JSONObject change(SystemCall call, String action, Change change) throws Exception {
        try {
            String detail = change.run();
            ExchangeHelpers.audit(call.exchange(), call.sessionId(), action, detail);
            return new JSONObject().put("success", true);
        } catch (LoginGuard.Refused e) {
            return new JSONObject().put("success", false).put("why", e.key).put("error", I18n.tr("server.guard." + e.key, e.values));
        }
    }

    /** The action "ban_add": an address, for how many seconds (0: for ever), and why. "address": as the list keeps it. */
    static JSONObject actionBanAdd(SystemCall call) throws Exception {
        String address = call.req().optString("address", ""), note = call.req().optString("note", "");
        long seconds = call.req().optLong("seconds", -1);
        String[] kept = {""};
        return change(call, "ADDRESS_BANNED", () -> (kept[0] = LoginGuard.ban(address, seconds, note, you(call)))
                + (seconds == 0 ? " for ever" : " for " + seconds + " s") + (note.isEmpty() ? "" : " (" + note + ")")).put("address", kept[0]);
    }

    /** The action "ban_remove": every ban of this address, by hand and of fail2ban's jails. */
    static JSONObject actionBanRemove(SystemCall call) throws Exception {
        String address = call.req().optString("address", "");
        List<String> still = new java.util.ArrayList<>();
        JSONObject r = change(call, "ADDRESS_UNBANNED", () -> {
            still.addAll(LoginGuard.unbanAsked(address));
            return address;
        });
        // A network banned around it: said, or the address would look free and not be.
        if (r.optBoolean("success") && !still.isEmpty())
            r.put("still", I18n.tr("server.guard.still", Map.of("address", address, "networks", String.join(", ", still))));
        return r;
    }

    /** The action "guard_numbers": after how many tries, in how long, for how long. */
    static JSONObject actionGuardNumbers(SystemCall call) throws Exception {
        int tries = call.req().optInt("tries", -1);
        long window = call.req().optLong("window", -1), lasts = call.req().optLong("lasts", -1);
        return change(call, "LOGIN_GUARD_CHANGED", () -> {
            LoginGuard.numbers(tries, window, lasts);
            return tries + " tries in " + window + " s, banned for " + lasts + " s";
        });
    }

    /** The action "guard_ssh": SSH closed to a banned address too, or not. */
    static JSONObject actionGuardSsh(SystemCall call) throws Exception {
        if (!(call.req().opt("closed") instanceof Boolean closed)) return new JSONObject().put("success", false).put("error", I18n.tr("server.common.badRequest"));
        return change(call, "LOGIN_GUARD_CHANGED", () -> {
            LoginGuard.ssh(closed);
            return closed ? "SSH closed to a banned address" : "SSH left open to a banned address";
        });
    }

    /** The action "guard_sites": the sites behind Cloudflare closed to a banned address too, or not. */
    static JSONObject actionGuardSites(SystemCall call) throws Exception {
        if (!(call.req().opt("closed") instanceof Boolean closed)) return new JSONObject().put("success", false).put("error", I18n.tr("server.common.badRequest"));
        return change(call, "LOGIN_GUARD_CHANGED", () -> {
            SiteBans.set(closed);
            return closed ? "the sites behind Cloudflare closed to a banned address" : "the sites behind Cloudflare left open to a banned address";
        });
    }

    /** The action "never_add": an address nobody bans any more. */
    static JSONObject actionNeverAdd(SystemCall call) throws Exception {
        String address = call.req().optString("address", "");
        String[] kept = {""};
        return change(call, "NEVER_BANNED_ADDED", () -> kept[0] = LoginGuard.neverAdd(address)).put("address", kept[0]);
    }

    /** The action "never_remove". */
    static JSONObject actionNeverRemove(SystemCall call) throws Exception {
        String address = call.req().optString("address", "");
        return change(call, "NEVER_BANNED_REMOVED", () -> LoginGuard.neverRemove(address));
    }

    /** The action "f2b_status". */
    // ---------- the access guard (fail2ban) ----------
    // Installing a package and writing to /etc/pf.conf are not things for a
    // distracted click: the confirmation is typed by hand as for rc.d.
    static JSONObject actionF2bStatus(SystemCall call) throws Exception {
        JSONObject resp;
        resp = Fail2ban.status(); return resp;
    }

    /** The action "f2b_preview". */
    static JSONObject actionF2bPreview(SystemCall call) throws Exception {
        JSONObject resp;
        resp = Fail2ban.install(false); return resp;
    }

    /** The action "f2b_install". */
    static JSONObject actionF2bInstall(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        if (!"INSTALL FAIL2BAN".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
        } else {
            boolean on = PfPolicy.pfRunning();
            try (org.daemoxcp.web.security.PfTurnedOn.Hold page = org.daemoxcp.web.security.PfTurnedOn.hold()) {
                resp = Fail2ban.install(true);
            }
            if (!on && PfPolicy.pfRunning()) PfPolicy.closeWhatWasOpen();
        }
        return resp;
    }
}
