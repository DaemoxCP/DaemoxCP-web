package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.JavaUpdate;
import org.daemoxcp.web.system.PackagePlan;
import org.daemoxcp.web.system.SignedPlans;
import org.daemoxcp.web.system.UpdateJob;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The last step of "Update everything": the Java this panel runs on (24/12/2026).
 *
 * <p>The panel cannot replace the Java under itself (JavaUpdate says why): this step does all that can be done while it
 * runs, the checks, the approved plan, the download, the wait for its other jobs; then it hands the plan to the program
 * that works with the panel stopped, and ends. How that went is read after the panel's restart (package_turn).
 */
final class JavaStep {

    private JavaStep() {}

    /** How long it waits for the panel's other jobs: they would be cut in the middle. A variable only for the tests. */
    static long waitMillis = 30 * 60_000L, askEveryMillis = 5_000;

    /** What the check of the package asks (PackageUpgrade.packagePreflight), and the plan again after the download. */
    static java.util.function.Function<String, JSONObject> preflight = PackageUpgrade::packagePreflight;
    static java.util.function.Function<String, JSONObject> plan = name ->
            PackagePlan.planFor(List.of(name), SystemPackages.lockedSet(), SystemPackages::reasonNotToUnlock);

    /** At the end job.status says how it went, as every step; "completed" here means handed over. */
    static void steps(UpdateJob job, String name, String approvedSignature) {
        job.status = "running";
        final int total = 3;
        try {
            job.advance(1, total);
            job.write("[1/" + total + "] " + I18n.tr("server.java.step1"));
            JSONObject pf = preflight.apply(name);
            if (!pf.optBoolean("success") || !pf.optBoolean("canProceed")) {
                JSONArray checks = pf.optJSONArray("checks");
                String why = pf.optString("error", "");
                for (int i = 0; checks != null && i < checks.length(); i++) {
                    JSONObject c = checks.getJSONObject(i);
                    if (!"block".equals(c.optString("level"))) continue;
                    job.write("  " + c.optString("label") + ": " + c.optString("detail"));
                    if (why.isEmpty()) why = c.optString("detail");
                }
                refuse(job, why.isEmpty() ? I18n.tr("server.w.guided.obstacle") : why);
                return;
            }
            JSONObject approved = pf.getJSONObject("plan");
            String refused = SignedPlans.approvedPlanMismatch(job, approved, approvedSignature);
            if (refused != null) { refuse(job, refused); return; }
            List<String> others = JavaUpdate.others(approved, name);
            if (!others.isEmpty()) {
                refuse(job, I18n.tr("server.java.others", Map.of("list", String.join(", ", others))));
                job.write("  " + job.errorMessage);
                return;
            }

            job.advance(2, total);
            job.write("");
            job.write("[2/" + total + "] " + I18n.tr("server.java.step2"));
            SignedPlans.Recheck again = SignedPlans.fetchAndRecheck(job, JavaUpdate.FETCH, JavaUpdate.fetchValues(name, approved),
                    approved, () -> plan.apply(name));
            if (again.stop() != null) { refuse(job, again.stop()); return; }
            // The download took space, and time: a restart of the server may have been scheduled meanwhile.
            String notNow = JavaUpdate.notNow();
            if (notNow != null) {
                job.write("  " + notNow);
                refuse(job, notNow);
                return;
            }

            job.advance(3, total);
            job.write("");
            job.write("[3/" + total + "] " + I18n.tr("server.java.step3"));
            String busy = handOver(job, name, again.plan());
            if (busy != null) {
                refuse(job, I18n.tr("server.java.waitedTooLong", Map.of("who", busy)));
                job.write("  " + job.errorMessage);
                return;
            }
            job.handedOver = true;
            job.write("  " + I18n.tr("server.java.handed"));
            job.status = "completed";
        } catch (InterruptedException e) {
            Logger.getLogger(JavaStep.class.getName()).log(Level.WARNING, "The update of the panel's Java stopped before it began", e);
            Thread.currentThread().interrupt();
            refuse(job, I18n.tr("server.packageJobs.unexpected", Map.of("what", "InterruptedException")));
        } catch (Exception e) {
            refuse(job, I18n.tr("server.packageJobs.unexpected", Map.of("what", e.getClass().getSimpleName())));
            Logger.getLogger(JavaStep.class.getName()).log(Level.WARNING, "The update of the panel's Java stopped before it began", e);
        }
    }

    /** Null once handed over; otherwise what the panel was still doing after {@link #waitMillis}. */
    private static String handOver(UpdateJob job, String name, JSONObject plan) throws Exception {
        long until = System.nanoTime() + waitMillis * 1_000_000;
        String said = "";
        while (true) {
            String busy = JavaUpdate.handOver(name, plan);
            if (busy == null) return null;
            if (!busy.equals(said)) job.write("  " + I18n.tr("server.java.waiting", Map.of("who", busy)));
            said = busy;
            if (System.nanoTime() - until > 0) return busy;
            Thread.sleep(askEveryMillis);
        }
    }

    private static void refuse(UpdateJob job, String why) {
        job.status = "error";
        job.errorMessage = why;
    }
}
