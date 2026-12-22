package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * The packages' branch (quarterly or latest): its state, what a change would bring, the change.
 *
 * <p>Actions of {@link SystemApi}, answered from its table (CLASS-SPLIT.md, stage 3).
 */
final class SystemBranch {
    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(SystemBranch.class.getName());


    private SystemBranch() {}

    /** The action "branch_status". */
    // ---------- package branch: quarterly or latest (PkgBranch) ----------
    static JSONObject actionBranchStatus(SystemCall call) throws Exception {
        JSONObject resp;
        resp = org.daemoxcp.web.system.PkgBranch.status(org.daemoxcp.web.system.PkgBranch.real()); return resp;
    }

    /** The action "branch_preview". */
    static JSONObject actionBranchPreview(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        String direction = req.optString("to", "");
        resp = !org.daemoxcp.web.system.PkgBranch.BRANCHES.contains(direction)
                ? new JSONObject().put("success", false).put("error", I18n.tr("server.branch.invalid"))
                : org.daemoxcp.web.system.PkgBranch.preview(org.daemoxcp.web.system.PkgBranch.real(), direction);
        return resp;
    }

    /** The action "branch_change". */
    static JSONObject actionBranchChange(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        // The confirmation is the branch name typed by hand, and the fingerprint is the one
        // of the preview: only what was seen gets changed.
        String direction = req.optString("to", "");
        String fingerprint = req.optString("fingerprint", "");
        if (!org.daemoxcp.web.system.PkgBranch.BRANCHES.contains(direction) || !direction.equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.branch.confirm"));
            return resp;
        }
        if (!fingerprint.matches("[0-9a-f]{16}")) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.branch.noFingerprint"));
            return resp;
        }
        // On the package jobs' turn: changing where the packages come from
        // while another job installs them would change them under its feet.
        String id = "sys-branch-" + System.currentTimeMillis();
        String busy = org.daemoxcp.web.system.PackageQueue.take(id, I18n.tr("server.w.System_API.19", java.util.Map.of("direction", String.valueOf(direction))));
        if (busy != null) {
            resp = new JSONObject().put("success", false).put("error", busy);
            return resp;
        }
        KafkaJob j = new KafkaJob(id, "pkg_branch", I18n.tr("server.w.System_API.20", java.util.Map.of("direction", String.valueOf(direction))));
        SystemApi.sysJobs.put(id, j);
        // The job's messages come out in the language of whoever requested it
        org.daemoxcp.web.system.PackageQueue.start(id, "package-branch", I18n.withCurrent(() -> runBranchChange(j, direction, fingerprint)));
        SystemApi.LOGGER.info("Package branch change to " + direction + " started (" + id + ")");
        resp = new JSONObject().put("success", true).put("jobId", id).put("async", true);
        return resp;
    }

    /** The branch change (`PkgBranch.cambia`), with the account of it in the job log. */
    private static void runBranchChange(KafkaJob j, String direction, String fingerprint) {
        j.status = "running";
        try {
            JSONObject r = org.daemoxcp.web.system.PkgBranch.change(org.daemoxcp.web.system.PkgBranch.real(), j::appendLog, direction, fingerprint);
            if (r.optBoolean("success")) {
                j.result = new JSONObject().put("message", r.optString("message"));
                j.status = "completed";
            } else {
                j.errorMessage = r.optString("error");
                j.status = "error";
            }
        } catch (RuntimeException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "the branch change stopped", e);
            j.errorMessage = org.daemoxcp.web.webserver.ExchangeHelpers.failure(e);
            j.status = "error";
        } finally {
            j.endTime = System.currentTimeMillis();
        }
    }
}
