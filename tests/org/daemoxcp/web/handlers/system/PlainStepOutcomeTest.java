package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;

import java.util.List;
import java.util.Map;

/**
 * What the step of the packages nobody protects says when pkg did not do what the plan said
 * (PackageUpdates.plainProblems; UPDATES-LIKE-MAIL.md stage 6). On 21/12/2026, on a clone, a package whose file was
 * damaged stopped pkg before it installed anything, and the step said "Upgrade done, but the result does not match the
 * approved plan": the job did the right thing, its words did not.
 *
 * <ol>
 *   <li>pkg stopped with an error and nothing changed: the exit code, then "nothing changed", never "Upgrade done";</li>
 *   <li>pkg stopped with an error and something changed against the plan: the exit code, then the plan not followed,
 *       never "Upgrade done";</li>
 *   <li>pkg said it went well and the plan was not followed: "Upgrade done, but...", which is then true;</li>
 *   <li>pkg went well and the plan was followed: nothing to say; pkg stopped with an error and the plan was followed
 *       all the same: the exit code alone.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.PlainStepOutcomeTest
 */
public class PlainStepOutcomeTest {

    static int failed = 0;

    static void check(String what, boolean ok, Object detail) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what + (ok ? "" : "  -> " + detail));
        if (!ok) failed++;
    }

    public static void main(String[] args) {
        String exit3 = I18n.tr("server.w.runMaintenanceJob.17", Map.of("code", "3"));
        String nothing = I18n.tr("server.packageJobs.nothingChanged");
        String notFollowed = I18n.tr("server.packageJobs.planNotFollowed");
        String doneBut = I18n.tr("server.w.runGuidedUpgrade.13");
        check("the texts exist and differ", !exit3.startsWith("server.") && !nothing.startsWith("server.") && !notFollowed.startsWith("server.")
                && !doneBut.startsWith("server.") && !notFollowed.equals(doneBut), List.of(exit3, nothing, notFollowed, doneBut));
        check("the exit code's sentence ends with a full stop, so the next one does not run into it", exit3.endsWith("."), exit3);

        List<String> p = PackageUpdates.plainProblems(3, true, true);
        check("1. pkg stopped, nothing changed: the exit code, then nothing changed", p.equals(List.of(exit3, nothing)), p);
        List<String> q = PackageUpdates.plainProblems(3, false, true);
        check("2. pkg stopped, something changed: the exit code, then the plan not followed", q.equals(List.of(exit3, notFollowed)), q);
        check("   never \"Upgrade done\" after an error", !p.contains(doneBut) && !q.contains(doneBut), p + " " + q);
        List<String> r = PackageUpdates.plainProblems(0, false, true);
        check("3. pkg went well, the plan not followed: \"Upgrade done, but...\"", r.equals(List.of(doneBut)), r);
        check("4. pkg went well, the plan followed: nothing to say", PackageUpdates.plainProblems(0, false, false).isEmpty()
                && PackageUpdates.plainProblems(0, true, false).isEmpty(), PackageUpdates.plainProblems(0, false, false));
        check("   pkg stopped, the plan followed all the same: the exit code alone", PackageUpdates.plainProblems(3, false, false).equals(List.of(exit3)),
                PackageUpdates.plainProblems(3, false, false));

        System.out.println("\n" + (failed == 0 ? "ALL OK" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
