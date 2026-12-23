package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * The plan pkg will follow, signed when the page shows it: read again before the job, refused when it removes or
 * downgrades a package, compared with what was approved, and checked against what really happened after
 * (UPDATES-LIKE-MAIL.md, stage 2; DaemoxCP Mail's SignedPlans). One place for these rules: written in each job they
 * would become as many rules.
 *
 * <p>DaemoxCP Mail lets through a removal it can prove harmless (a library replaced by another that gives the same
 * files); the web panel has no such proof, so every removal pkg adds by itself is refused.
 */
public final class SignedPlans {

    private static final Logger LOGGER = Logger.getLogger(SignedPlans.class.getName());

    private SignedPlans() {}

    /**
     * The changes the confirmation of "Update everything" showed, name -> target version: they exist only in the
     * thread of its job. Its steps compute their plan when their turn comes and often find it different from the one
     * read before, because an earlier step already updated something it would have updated (nginx and pcre2, php84 and
     * its extensions). With the fingerprint alone the step would stop; this way it starts if each of its changes is
     * among those shown, at the same version, and nothing is removed or goes back.
     */
    public static final ThreadLocal<Map<String, String>> APPROVED_CHANGES = new ThreadLocal<>();

    /** What fetchAndRecheck decided: stop (stop not null) or go ahead with the given plan. */
    public record Recheck(String stop, JSONObject plan) {}

    /** The format of the fingerprint that comes from the page: sixteen hexadecimal digits. */
    public static boolean validSignature(String s) {
        return s != null && s.matches("[0-9a-f]{16}");
    }

    /**
     * Downloads the packages the update will install and computes the plan again: the plan depends on what is in pkg's
     * cache. Measured on DaemoxCP Mail's VM on 2026-10-23, the same package on the same catalogue: without the files in
     * /var/cache/pkg pkg planned three changes, with them four, the fourth a removal, because pkg sees two packages
     * claiming one file only once both are downloaded. Without this the refusal of removals was bypassed at the first
     * attempt, always. The download adds no work (the same bytes are needed a moment later), only the chance to stop.
     *
     * @return stop null if pkg would do the same things, otherwise the reason to stop
     */
    public static Recheck fetchAndRecheck(UpdateJob job, String fetchScript, List<String> values, JSONObject approved,
                                          Supplier<JSONObject> recompute) {
        job.write("  " + I18n.tr("server.signedPlan.fetchFirst"));
        int fetchCode = job.run(fetchScript, 1800, null, values.toArray(String[]::new));
        if (fetchCode != 0) {
            String why = I18n.tr("server.signedPlan.fetchFailed", Map.of("code", String.valueOf(fetchCode)));
            job.write("  " + why);
            return new Recheck(why, approved);
        }
        JSONObject now = recompute.get();
        if (now == null || !now.optBoolean("measured")) {
            job.write("  " + I18n.tr("server.signedPlan.replanFailed"));
            return new Recheck(I18n.tr("server.signedPlan.replanFailed"), approved);
        }
        String before = PackagePlan.changesSignature(approved), after = PackagePlan.changesSignature(now);
        if (before.equals(after)) {
            job.write("  " + I18n.tr("server.signedPlan.planUnchanged", Map.of("f", after)));
            return new Recheck(null, approved);
        }
        job.write("  " + I18n.tr("server.signedPlan.planGrew", Map.of("before", before, "after", after)));
        job.write("  " + I18n.tr("server.signedPlan.planApproved"));
        for (String r : PackagePlan.changesInLines(approved)) job.write("      " + r);
        job.write("  " + I18n.tr("server.signedPlan.planNow"));
        for (String r : PackagePlan.changesInLines(now)) job.write("      " + r);
        LOGGER.warning("Plan changed after fetching the packages: " + before + " -> " + after
                + "; approved=" + PackagePlan.changesInLines(approved) + "; now=" + PackagePlan.changesInLines(now));
        String removals = destructivePlanReason(now);
        return new Recheck(removals != null ? removals : I18n.tr("server.signedPlan.planGrewStop"), approved);
    }

    /**
     * The changes the panel does NOT carry out: removals and downgrades. A rule of the panel, not a fact of pkg: an
     * update that takes a package off a web server, or takes its version back, must be decided by a person who knows
     * who uses it. A removal the job itself declares ({@code intended}) is the job, not a side effect.
     *
     * @return {@code removes} and {@code downgrades}, already readable
     */
    public static JSONObject destructiveChanges(JSONObject plan) {
        JSONArray removed = new JSONArray(), downgrades = new JSONArray();
        JSONArray c = plan == null ? null : plan.optJSONArray("changes");
        for (int i = 0; c != null && i < c.length(); i++) {
            JSONObject x = c.optJSONObject(i);
            if (x == null || x.optBoolean("intended")) continue;
            String n = x.optString("name");
            switch (x.optString("type")) {
                case "remove" -> removed.put(n + " " + x.optString("from"));
                case "downgrade" -> downgrades.put(n + " " + x.optString("from") + " -> " + x.optString("to"));
                default -> { }
            }
        }
        return new JSONObject().put("removes", removed).put("downgrades", downgrades);
    }

    /** Why the plan cannot run because it removes or downgrades packages, or null. */
    public static String destructivePlanReason(JSONObject plan) {
        JSONObject d = destructiveChanges(plan);
        List<String> reasons = new ArrayList<>();
        if (!d.getJSONArray("removes").isEmpty())
            reasons.add(I18n.tr("server.signedPlan.removes", Map.of("list", join(d.getJSONArray("removes")))));
        if (!d.getJSONArray("downgrades").isEmpty())
            reasons.add(I18n.tr("server.signedPlan.downgrades", Map.of("list", join(d.getJSONArray("downgrades")))));
        return reasons.isEmpty() ? null : String.join(" ", reasons);
    }

    private static String join(JSONArray a) {
        List<String> l = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) l.add(a.optString(i));
        return String.join(", ", l);
    }

    /** Is this the plan that was approved: the same fingerprint, or inside "Update everything" only changes it showed? */
    public static boolean planAccepted(String approvedSignature, String currentSignature, JSONObject plan) {
        if (currentSignature != null && !currentSignature.isEmpty() && currentSignature.equals(approvedSignature)) return true;
        return withinApproved(plan, APPROVED_CHANGES.get());
    }

    /** Is every change of the plan among the approved ones, at the same version? No removals and no going back. */
    public static boolean withinApproved(JSONObject plan, Map<String, String> approved) {
        if (approved == null || plan == null || !plan.optBoolean("measured", false)) return false;
        JSONArray changes = plan.optJSONArray("changes");
        if (changes == null) return false;
        for (int i = 0; i < changes.length(); i++) if (changes.optJSONObject(i) == null) return false;
        return outsideApproved(plan, approved).isEmpty();
    }

    /** The changes of the plan the confirmation did not show, as readable lines: empty if they were all there. */
    public static List<String> outsideApproved(JSONObject plan, Map<String, String> approved) {
        List<String> out = new ArrayList<>();
        JSONArray changes = plan == null ? null : plan.optJSONArray("changes");
        for (int i = 0; changes != null && i < changes.length(); i++) {
            JSONObject c = changes.optJSONObject(i);
            if (c == null) continue;
            String type = c.optString("type"), name = c.optString("name"), to = c.optString("to");
            String version = approved == null ? null : approved.get(name);
            boolean shown = version != null && (type.equals("reinstall")
                    || ((type.equals("upgrade") || type.equals("install")) && version.equals(to)));
            if (!shown) out.addAll(PackagePlan.changesInLines(new JSONObject().put("changes", new JSONArray().put(c))));
        }
        return out;
    }

    /**
     * Is the plan computed again at the start of the step the approved one? Null if yes, and then it is written in the
     * log line by line; otherwise the reason not to start, with the two fingerprints and the plan of now in the log,
     * and inside "Update everything" the changes the confirmation did not show.
     */
    public static String approvedPlanMismatch(UpdateJob job, JSONObject plan, String approvedSignature) {
        String currentSignature = plan == null ? "" : plan.optString("signature", "");
        if (plan != null && planAccepted(approvedSignature, currentSignature, plan)) {
            job.write("  " + I18n.tr("server.signedPlan.exactPlan", Map.of("f", currentSignature)));
            for (String line : PackagePlan.changesInLines(plan)) job.write("    " + line);
            PackageQueue.planInTrace(job.id, plan);
            return null;
        }
        job.write("  " + I18n.tr("server.signedPlan.fingerprints", Map.of("approved", String.valueOf(approvedSignature),
                "now", currentSignature)));
        List<String> lines = PackagePlan.changesInLines(plan);
        if (!lines.isEmpty()) {
            job.write("  " + I18n.tr("server.signedPlan.planNow"));
            for (String line : lines) job.write("    " + line);
        }
        job.write(I18n.tr("server.signedPlan.refuseToStart"));
        Map<String, String> shown = APPROVED_CHANGES.get();
        List<String> outside = shown == null || plan == null || !plan.optBoolean("measured", false)
                ? List.of() : outsideApproved(plan, shown);
        if (outside.isEmpty()) return I18n.tr("server.signedPlan.changedSinceRead");
        String list = String.join("; ", outside);
        job.write("  " + I18n.tr("server.signedPlan.notShown", Map.of("changes", list)));
        return I18n.tr("server.signedPlan.outsideShown", Map.of("changes", list));
    }

    /**
     * Compares the inventory with the one from before the update and writes in the job's log what REALLY changed. A
     * change nobody approved is also written in the panel's log, which outlives the page (names and versions only).
     *
     * @param who for the panel's log: which job found it
     * @return the divergences, empty if everything that changed was in the plan
     */
    public static JSONArray compareWithInventory(UpdateJob job, Map<String, String> before, JSONObject plan, String who) {
        JSONArray outside = UpgradeOutcome.divergences(before, UpgradeOutcome.versionsOnly(PackagePlan.installed()), plan);
        job.write("  " + I18n.tr("server.signedPlan.divergenceHeader"));
        if (outside.isEmpty()) {
            job.write("    ok  " + I18n.tr("server.signedPlan.noDivergence"));
            return outside;
        }
        for (int i = 0; i < outside.length(); i++)
            job.write("    NO  " + UpgradeOutcome.divergenceInLine(outside.getJSONObject(i)));
        job.write("  " + I18n.tr("server.signedPlan.divergenceNote"));
        LOGGER.warning(who + ": " + outside.length() + " change(s) outside the signed plan: " + outside);
        return outside;
    }

    /** The error message of a job that found changes outside the plan. */
    public static String divergenceMessage(JSONArray d) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < d.length(); i++) names.add(d.getJSONObject(i).optString("name"));
        String list = String.join(", ", names);
        return d.length() == 1
                ? I18n.tr("server.signedPlan.divergenceFound.one", Map.of("list", list))
                : I18n.tr("server.signedPlan.divergenceFound.other", Map.of("n", String.valueOf(d.length()), "list", list));
    }

    /**
     * After the real upgrade: every line of the plan checked (where the plan said), written in the log.
     *
     * @return true if a package is not where the plan said
     */
    public static boolean planNotFollowed(UpdateJob job, JSONObject plan) {
        boolean not = false;
        JSONArray verification = PackagePlan.verifyOutcome(plan);
        for (int i = 0; i < verification.length(); i++) {
            JSONObject v = verification.getJSONObject(i);
            job.write("    " + (v.getBoolean("ok") ? "ok  " : "NO  ") + I18n.tr("server.signedPlan.expectedFound", Map.of(
                    "name", v.getString("name"), "expected", v.getString("expected"), "found", v.getString("found"))));
            if (!v.getBoolean("ok")) not = true;
        }
        return not;
    }
}
