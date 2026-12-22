package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.JailUpdates;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;

/**
 * The Updates page's card of the PHP jails (PHP-JAILS.md stage 6, part a): each jail's FreeBSD and packages, its update
 * and its way back (JailUpdates), each a job with the package turn, followed with update_job_status, in the audit log.
 */
final class SystemJails {

    private SystemJails() {}

    /** The action "jails_updates_status" (a read): one jail's state when phpVersion is given, the list of jails otherwise. */
    static JSONObject actionJailsUpdatesStatus(SystemCall call) {
        String v = call.req().optString("phpVersion", "");
        if (v.isEmpty()) return new JSONObject().put("success", true).put("jails", new JSONArray(JailUpdates.jails()));
        if (!JailUpdates.jails().contains(v)) return new JSONObject().put("success", false).put("error", I18n.tr("server.jailUpdates.noJail", Map.of("v", v)));
        return new JSONObject(JailUpdates.status(v)).put("success", true);
    }

    /** The action "jail_rollback" (confirm "ROLLBACK"): the job started. */
    static JSONObject actionJailRollback(SystemCall call) {
        if (!"ROLLBACK".equals(call.req().optString("confirm", "")))
            return new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
        String v = call.req().optString("phpVersion", ""), snap = call.req().optString("snapshot", "");
        return job(call, v, "jail_rollback", I18n.tr("server.jailUpdates.rollingBack", Map.of("v", v)), "PHP_JAIL_ROLLED_BACK", "version=" + v + " snapshot=" + snap,
                log -> JailUpdates.rollback(v, snap, log), I18n.tr("server.jailUpdates.rolledBack", Map.of("v", v)));
    }

    /** The action "jail_release_upgrade" (confirm "RELEASE", PHP-JAILS.md stage 6b): the job started. */
    static JSONObject actionJailReleaseUpgrade(SystemCall call) {
        if (!"RELEASE".equals(call.req().optString("confirm", "")))
            return new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
        String v = call.req().optString("phpVersion", "");
        return job(call, v, "jail_release_upgrade", I18n.tr("server.jailUpdates.releaseUpgrading", Map.of("v", v)), "PHP_JAIL_RELEASE_UPGRADED", "version=" + v,
                log -> JailUpdates.releaseUpgrade(v, log), I18n.tr("server.jailUpdates.releaseUpgraded", Map.of("v", v)));
    }

    interface Work { String run(org.daemoxcp.web.system.PhpJails.Log log); }

    private static JSONObject job(SystemCall call, String version, String type, String label, String audit, String what, Work work, String done) {
        if (!JailUpdates.jails().contains(version))
            return new JSONObject().put("success", false).put("error", I18n.tr("server.jailUpdates.noJail", Map.of("v", version)));
        String id = "php-jail-update-" + System.currentTimeMillis();
        String busy = org.daemoxcp.web.system.PackageQueue.take(id, label);
        if (busy != null) return new JSONObject().put("success", false).put("error", busy);
        KafkaJob j = new KafkaJob(id, type, label);
        SystemApi.sysJobs.put(id, j);
        String who = String.valueOf(org.daemoxcp.web.Main.sessionsManager.getUsername(call.sessionId()));
        String ip = org.daemoxcp.web.webserver.RequestOrigin.getRealIpAddress(call.exchange());
        org.daemoxcp.web.system.PackageQueue.start(id, id, I18n.withCurrent(() -> {
            j.status = "running";
            String why;
            try {
                // All of it on disk, a long output shortened on the page (JailJobLog).
                why = work.run(org.daemoxcp.web.system.JailJobLog.of(id, j::appendLog));
            } catch (Exception e) {
                why = "error: " + e.getMessage();
            }
            j.status = why == null ? "completed" : "error";
            j.result = new JSONObject().put("success", why == null).put("message", why == null ? done : I18n.tr("server.jailUpdates.notDone", Map.of("why", why)));
            if (why != null) j.errorMessage = j.result.getString("message");
            org.daemoxcp.web.security.AuthStore.audit(who, audit, what + " success=" + (why == null)
                    + (why == null ? "" : " why=" + (why.length() > 160 ? why.substring(0, 160) : why)), ip == null ? "" : ip);
            j.endTime = System.currentTimeMillis();
        }));
        return new JSONObject().put("success", true).put("jobId", id).put("async", true);
    }
}
