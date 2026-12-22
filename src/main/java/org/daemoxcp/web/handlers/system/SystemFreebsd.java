package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * FreeBSD itself: the move to a new release (the checks, the preparation, the steps, the continuation after the
 * reboot, the libraries removed) and the boot environments, the way back. Its patches are a step of "Update everything"
 * (OsPatchSteps), read by os_patch_status (UPDATES-LIKE-MAIL.md, stages 3 to 5c).
 *
 * <p>Actions of {@link SystemApi}, answered from its table (CLASS-SPLIT.md, stage 3).
 */
final class SystemFreebsd {

    private SystemFreebsd() {}

    /** The action "os_versions". */
    // ---------- release upgrade: read-only checks only ----------
    static JSONObject actionOsVersions(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.FreebsdRelease.targetVersions(); return resp;
    }

    /** The action "os_instructions". */
    static JSONObject actionOsInstructions(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        resp = org.daemoxcp.web.system.FreebsdRelease.instructions(
                               req.optString("target", "")); return resp;
    }

    /** The action "os_verify". */
    static JSONObject actionOsVerify(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.FreebsdRelease.verifyAfter(); return resp;
    }

    /** The action "be_list". */
    // ---------- the ways back (boot environments) ----------
    static JSONObject actionBeList(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.BootEnvironments.bootEnvironments(); return resp;
    }

    /** The action "be_delete". */
    // Destroying a boot environment is the only action of the panel with no way
    // back: confirmation typed by hand, as for the reboot.
    static JSONObject actionBeDelete(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        if (!"DELETE".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
            return resp;
        }
        resp = org.daemoxcp.web.system.BootEnvironments.deleteBootEnvironment(
                req.optString("name", ""));
        return resp;
    }

    /** The action "jump_status". */
    // ---------- guided continuation of the jump ----------
    static JSONObject actionJumpStatus(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.VersionJump.versionJumpStatus(); return resp;
    }

    /** The action "jump_libraries". */
    // Reads the two freebsd-update indexes and cross-checks them with pkg: says whether the
    // libraries that will disappear are still needed by anyone. Read-only.
    static JSONObject actionJumpLibraries(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.VersionJump.removedLibraries(); return resp;
    }

    /** The action "jump_continue". */
    static JSONObject actionJumpContinue(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        if (!"CONTINUE".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
            return resp;
        }
        // A jump to continue, or none (VersionJump.continuationRefusal): refused here, not only by the page's button.
        String notNow = org.daemoxcp.web.system.VersionJump.continuationRefusal();
        if (notNow != null) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr(notNow));
            return resp;
        }
        String id = "jump-" + System.currentTimeMillis();
        KafkaJob j = new KafkaJob(id, "jump_continue", I18n.tr("server.w.System_API.21"));
        SystemApi.sysJobs.put(id, j);
        String target = req.optString("target", "");
        new Thread(I18n.withCurrent(() -> {
            j.status = "running";
            org.daemoxcp.web.system.SystemUpgrade.JobLog reg =
                new org.daemoxcp.web.system.SystemUpgrade.JobLog() {
                    @Override public void write(String line) { j.appendLog(line); }
                    @Override public void progress(int step, int total) { j.setProgress(step, total); }
                };
            JSONObject outcome = org.daemoxcp.web.system.VersionJump.proceed(reg, target);
            j.result = outcome;
            // "awaiting-reboot" is NOT an error: it is the normal path.
            j.status = (outcome.optBoolean("success")
                    || "awaiting-reboot".equals(outcome.optString("phase")))
                    ? "completed" : "error";
            if ("error".equals(j.status)) j.errorMessage = outcome.optString("error");
            j.endTime = System.currentTimeMillis();
        }), "version-jump").start();
        resp = new JSONObject().put("success", true).put("jobId", id).put("async", true);
        return resp;
    }

    /** The action "os_preflight". */
    static JSONObject actionOsPreflight(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        resp = org.daemoxcp.web.system.FreebsdRelease.preflight(
                               req.optString("target", "")); return resp;
    }

    /** The action "os_prepare". */
    static JSONObject actionOsPrepare(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        String target = req.optString("target", "");
        if (!org.daemoxcp.web.system.FreebsdRelease.validTarget(target)) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.os.publication.1"));
            return resp;
        }
        if (!"PREPARE".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
            return resp;
        }
        String id = "os-prep-" + System.currentTimeMillis();
        KafkaJob j = new KafkaJob(id, "os_prepare", I18n.tr("server.w.job.osPrepare", java.util.Map.of("v", String.valueOf(target))));
        SystemApi.sysJobs.put(id, j);
        new Thread(I18n.withCurrent(() -> {
            j.status = "running";
            org.daemoxcp.web.system.SystemUpgrade.JobLog reg =
                new org.daemoxcp.web.system.SystemUpgrade.JobLog() {
                    @Override public void write(String line) { j.appendLog(line); }
                    @Override public void progress(int step, int total) { j.setProgress(step, total); }
                };
            JSONObject outcome = org.daemoxcp.web.system.FreebsdPreparation.preparation(reg, target);
            j.result = outcome;
            j.status = outcome.optBoolean("success") ? "completed" : "error";
            if (!outcome.optBoolean("success")) j.errorMessage = outcome.optString("error");
            j.endTime = System.currentTimeMillis();
        }), "os-prep").start();
        resp = new JSONObject().put("success", true).put("jobId", id).put("async", true);
        return resp;
    }
}
