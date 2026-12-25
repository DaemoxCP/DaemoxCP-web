package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * What every job on the packages does around its own steps (UPDATES-LIKE-MAIL.md, stage 2; DaemoxCP Mail's
 * UpdateManager.startOnTurn): the package turn first, then the way back, the work, the way back's cleanup and the end
 * of the job; and the two checks each step closes with, the services that fell and the packages locked again.
 */
public final class PackageJobs {

    private PackageJobs() {}

    /**
     * Starts a package job in its own thread after taking the turn: one at a time (PackageQueue). If the turn is
     * another's, or the list of a job that did not close is on disk, nothing starts and the answer says why.
     *
     * @param id    the job's id, also the turn's
     * @param type  the job's type, for the log on disk ("guided_update", "update_everything")
     * @param label what the job is, in the language of whoever started it
     * @param kind  a short name for the thread and for the way back's name ("guided-update")
     * @param work  the steps; they set the job's status, the end is written here
     */
    public static JSONObject startOnTurn(String id, String type, String label, String kind, Consumer<UpdateJob> work) {
        return start(id, type, label, kind, work, true, null, null);
    }

    /**
     * Like {@link #startOnTurn}, for a job the panel resumes by itself if it is interrupted (JobResume.of).
     *
     * @param ended run once at its end, however it went: also when its boot environment could not be made and no step ran
     */
    public static JSONObject startResumable(String id, String type, String label, String kind, JSONObject resume, Consumer<UpdateJob> work,
                                            Consumer<UpdateJob> ended) {
        return start(id, type, label, kind, work, true, resume, ended);
    }

    /**
     * Like {@link #startOnTurn}, without the package job's boot environment, for jobs that change no package of the
     * server: FreeBSD's patches (OsPatchSteps) make a boot environment of their own only when there is something to
     * install, a PHP jail takes its own ZFS snapshot (JailSteps), and the package job's would be removed at the end
     * anyway, since no package of the server changed.
     */
    public static JSONObject startOnTurnWithoutPackageWayBack(String id, String type, String label, String kind, Consumer<UpdateJob> work) {
        return start(id, type, label, kind, work, false, null, null);
    }

    private static JSONObject start(String id, String type, String label, String kind, Consumer<UpdateJob> work, boolean packageWayBack, JSONObject resume,
                                    Consumer<UpdateJob> ended) {
        String refusal = PackageQueue.take(id, label);
        if (refusal != null) return new JSONObject().put("success", false).put("error", refusal);
        if (resume != null) PackageQueue.addToTrace(id, "resume", resume);
        UpdateJob j = UpdateJob.create(id, type, label);
        PackageQueue.start(id, kind, () -> {
            try {
                if (packageWayBack) withWayBack(j, kind, () -> work.accept(j));
                else work.accept(j);
            } catch (RuntimeException e) {
                j.fail(I18n.tr("server.packageJobs.unexpected", Map.of("what", e.getClass().getSimpleName())));
                java.util.logging.Logger.getLogger(PackageJobs.class.getName())
                        .log(java.util.logging.Level.WARNING, "Package job " + id + " stopped by an exception", e);
            } finally {
                try {
                    if (ended != null) ended.accept(j);
                } catch (RuntimeException e) {
                    java.util.logging.Logger.getLogger(PackageJobs.class.getName())
                            .log(java.util.logging.Level.WARNING, "Package job " + id + ": what follows its end failed", e);
                } finally {
                    j.finish();
                }
            }
        });
        return new JSONObject().put("success", true).put("jobId", id).put("async", true);
    }

    /**
     * The work with its way back (PackageWayBack): the boot environment before, the cleanup before the end is written.
     * If the boot environment cannot be made on a system that has them, the job ends in error and touches nothing.
     */
    static void withWayBack(UpdateJob j, String kind, Runnable work) {
        PackageWayBack.Prepared wb;
        try {
            wb = PackageWayBack.before(j::write, kind);
        } catch (IllegalStateException e) {
            j.fail(e.getMessage());
            return;
        }
        j.write("");
        j.beforeEnd(() -> { if (!j.handedOver) PackageWayBack.after(j::write, wb); });
        work.run();
    }

    /**
     * The services that ran before the step and do not run now, each said in the log.
     *
     * @param before the state taken before the step (JobSnapshot.servicesState)
     * @return true if one fell
     */
    public static boolean fallenServices(UpdateJob job, Map<String, Boolean> before) {
        List<String> fallen = JobSnapshot.fallen(before);
        for (Map.Entry<String, Boolean> e : before.entrySet()) {
            if (!Boolean.TRUE.equals(e.getValue())) continue;
            if (fallen.contains(e.getKey())) job.write("    NO  " + I18n.tr("server.packageJobs.fell", Map.of("svc", e.getKey())));
            else job.write("    ok  " + I18n.tr("server.packageJobs.running", Map.of("svc", e.getKey())));
        }
        return !fallen.isEmpty();
    }

    /**
     * Takes the protection off the packages of a step: the list on disk BEFORE, so that if the panel dies now the running
     * panel and the next start know what to lock again; if it cannot be written nothing is unlocked.
     *
     * @param toLockAgain gets what the caller must lock again with {@link #relock}: all of them, even one whose unlock
     *                    failed halfway (pkg lock on a locked package changes nothing), none if nothing was unlocked
     * @return null when all are unlocked, otherwise why not
     */
    public static String unlock(java.util.function.Consumer<String> log, List<String> names, List<String> toLockAgain) {
        for (String m : names) if (!PackagePlan.validName(m)) throw new IllegalStateException("invalid package name in the plan: " + m);
        if (PackageQueue.writeState(names) != null) {
            log.accept("  " + I18n.tr("server.packageJobs.listNotWritten"));
            return I18n.tr("server.packageJobs.listNotWritten");
        }
        log.accept(I18n.tr("server.w.runMaintenanceJob.13", Map.of("maintState", PackageQueue.STATE_FILE)));
        toLockAgain.addAll(names);
        for (String m : names) {
            boolean u = PackagePlan.run("pkg unlock -y \"$1\" 2>&1", 60, m).succeeded();
            log.accept("    " + m + ": " + (u ? I18n.tr("server.w.unlocked") : I18n.tr("server.w.runGuidedUpgrade.6")));
            if (!u) return I18n.tr("server.packageJobs.unlockFailed", Map.of("name", m));
        }
        return null;
    }

    /** {@link #relock(java.util.function.Consumer, List)} in a job's log. */
    public static List<String> relock(UpdateJob job, List<String> names) {
        return relock(job::write, names);
    }

    /**
     * Locks the packages again, each one that is still installed, after the step however it went. The list on disk is
     * removed only when all of them are locked; otherwise it stays, and the panel retries (PackageJobWatch, startup).
     *
     * @return the packages that could not be locked again, empty if all were
     */
    public static List<String> relock(java.util.function.Consumer<String> log, List<String> names) {
        List<String> failed = new ArrayList<>();
        if (names.isEmpty()) return failed;
        log.accept("");
        log.accept(I18n.tr("server.packageJobs.relocking", Map.of("n", String.valueOf(names.size()))));
        for (String m : names) {
            boolean ok = PackagePlan.validName(m)
                    && PackagePlan.run("pkg info -e \"$1\"", 20, m).succeeded()
                    && PackagePlan.run("pkg lock -y \"$1\" 2>&1", 60, m).succeeded();
            if (!ok) {
                failed.add(m);
                log.accept("    " + I18n.tr("server.packageJobs.relockFailed", Map.of("name", m)));
            }
        }
        log.accept("  " + I18n.tr("server.packageJobs.relocked", Map.of("ok", String.valueOf(names.size() - failed.size()),
                "total", String.valueOf(names.size()))));
        if (failed.isEmpty()) PackageQueue.clearState();
        else log.accept("  " + I18n.tr("server.packageJobs.listStays"));
        return failed;
    }
}
