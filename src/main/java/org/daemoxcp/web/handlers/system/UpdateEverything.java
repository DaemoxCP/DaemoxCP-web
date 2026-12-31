package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.InterruptedJobNotice;
import org.daemoxcp.web.system.JailSteps;
import org.daemoxcp.web.system.JailUpdates;
import org.daemoxcp.web.system.JavaUpdate;
import org.daemoxcp.web.system.JobResume;
import org.daemoxcp.web.system.OsPatchSteps;
import org.daemoxcp.web.system.PackageJobs;
import org.daemoxcp.web.system.PackageQueue;
import org.daemoxcp.web.system.RestartLock;
import org.daemoxcp.web.system.SignedPlans;
import org.daemoxcp.web.system.UpdateJob;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * "Update everything" (UPDATES-LIKE-MAIL.md, stage 4; DaemoxCP Mail's EverythingUpdate): everything there is to update,
 * in one job, in this order: FreeBSD's patches, the packages nobody protects (one plan), each protected family (a
 * package with its own, php84 with its extensions, the MySQL server with its client), each PHP version's jail, after the
 * server, since a jail is never patched beyond it, and last the Java this panel runs on, which stops the panel
 * (JavaStep). A protected package the others' new versions depend on (sqlite3 for PHP and Python) goes before them
 * (PackageOrder).
 *
 * <p>Each step is the usual step (the same checks, the same locks put back, the same services checked), and it runs if
 * its plan is the one that was read (the fingerprint) or, when an earlier step already changed something it shared,
 * if each of its changes is among those the confirmation showed (SignedPlans.APPROVED_CHANGES). One turn and one way
 * back for all; at the first step that does not go well the job stops, and says which one and which ones did not start.
 */
final class UpdateEverything {

    private UpdateEverything() {}

    /**
     * The kinds of step, with their place: FreeBSD first, the server's packages, the jails; the panel's own Java the very
     * last, since nothing can follow it. A protected family can come before the packages nobody protects: when they need
     * its new version (PackageOrder).
     */
    static final Map<String, Integer> PLACE = Map.of("os", 0, "plain", 1, "package", 1, "jail", 2, "java", 3);
    /** At most this many steps, and this many approved changes: a request beyond them is not the page's. */
    static final int MAX_STEPS = 40, MAX_APPROVED = 2000;
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9._,+-]{1,64}");
    private static final Pattern PHP_VERSION = Pattern.compile("[0-9]\\.[0-9]{1,2}");

    /** One step: its kind, the main package of a family or the PHP version of a jail, the fingerprint of its plan. */
    record Step(String kind, String name, String signature) { }

    /**
     * The action "update_everything": the steps the confirmation listed, each with the fingerprint of the plan read,
     * and the changes it showed. The confirmation is the panel's dialog that lists them; the page sends the word.
     */
    static JSONObject actionUpdateEverything(SystemCall call) {
        JSONObject req = call.req();
        if (!"UPDATE".equals(req.optString("confirm", "")))
            return new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
        JSONArray list = req.optJSONArray("steps"), shown = req.optJSONArray("approved");
        if (list == null || shown == null || list.length() > MAX_STEPS || shown.length() > MAX_APPROVED)
            return new JSONObject().put("success", false).put("error", I18n.tr("server.everything.bad"));
        List<Step> steps = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject st = list.optJSONObject(i);
            if (st == null) { steps.add(null); continue; }
            String kind = st.optString("kind", "");
            // A jail's PHP version as "phpVersion", the jails' actions' field: the closed list (RootGate) gives "version"
            // the shape of a hash, and refused the whole request on the VM on 21/12/2026 when it carried a jail's "8.4".
            steps.add(new Step(kind, "jail".equals(kind) ? st.optString("phpVersion", "") : st.optString("package", ""), st.optString("signature", "")));
        }
        Map<String, String> approved = new HashMap<>();
        for (int i = 0; i < shown.length(); i++) {
            JSONObject a = shown.optJSONObject(i);
            if (a == null) return new JSONObject().put("success", false).put("error", I18n.tr("server.everything.bad"));
            approved.put(a.optString("name", ""), a.optString("to", ""));
        }
        JSONObject r = start(steps, approved);
        List<String> names = new ArrayList<>();
        for (Step st : steps) if (st != null) names.add(st.name().isEmpty() ? st.kind() : st.kind() + " " + st.name());
        ExchangeHelpers.audit(call.exchange(), call.sessionId(), "UPDATE_EVERYTHING_STARTED", String.join(", ", names) + " -> "
                + (r.optBoolean("success") ? r.optString("jobId") : "refused"));
        return r;
    }

    /** The action "package_turn": who holds the package turn now, and its job if the page can follow it. */
    static JSONObject actionPackageTurn(SystemCall call) {
        JSONObject r = new JSONObject().put("success", true);
        String id = PackageQueue.holderId();
        // The update of the panel's Java, which works outside the panel: while it runs, once the job that asked for it has
        // ended, and afterwards how it went; the page asks after the panel has started again.
        JSONObject java = id == null ? JavaUpdate.last() : null;
        if (java != null) r.put("java", java);
        if (java != null && java.optBoolean("running")) return r.put("running", true).put("who", I18n.tr("server.everything.java"));
        String who = PackageQueue.holder();
        if (who == null) return r.put("running", false);
        r.put("running", true).put("who", who);
        if (id != null && UpdateJob.get(id) != null) r.put("jobId", id);
        return r;
    }

    /**
     * The action "reboot_state", for the strip at the top of the updates page: is a restart needed (a kernel installed
     * and not running) or advised (patches after the boot), and is one scheduled.
     */
    static JSONObject actionRebootState(SystemCall call) {
        JSONObject r = OsPatchSteps.rebootState().put("success", true);
        RestartLock.forget();
        RestartLock.State lock = RestartLock.current();
        r.put("scheduled", lock.scheduled());
        // With the server's own time: the page counts by the browser's clock, which may be another
        if (lock.at() > 0) r.put("at", lock.at()).put("now", System.currentTimeMillis());
        if (!lock.known()) r.put("scheduledUnknown", true);
        return r;
    }

    /** The action "interruption_status": the notice of an interrupted package job, and what is still unprotected. */
    static JSONObject actionInterruptionStatus(SystemCall call) {
        return InterruptedJobNotice.status();
    }

    /** The action "interruption_dismiss": the administrator has checked; refused while packages are still unlocked. */
    static JSONObject actionInterruptionDismiss(SystemCall call) {
        JSONObject r = InterruptedJobNotice.dismiss();
        ExchangeHelpers.audit(call.exchange(), call.sessionId(), "PKG_INTERRUPTION_CHECKED", r.optBoolean("success")
                ? "interrupted package job notice closed" : "close refused: packages still unprotected");
        return r;
    }

    /**
     * The action "updates_search": the catalogues (the server's and each PHP jail's), the vulnerability database and
     * FreeBSD's patches downloaded, on the package turn. Nothing installed: afterwards the page knows what "Update
     * everything" would do.
     */
    static JSONObject actionUpdatesSearch(SystemCall call) {
        if (!"SEARCH".equals(call.req().optString("confirm", "")))
            return new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
        return PackageJobs.startOnTurnWithoutPackageWayBack("search-" + System.currentTimeMillis(), "updates_search",
                I18n.tr("server.search.job"), "updates-search", UpdateEverything::search);
    }

    /** The action "os_patch_status": is there a FreeBSD step to offer (OsPatchSteps.readiness). */
    static JSONObject actionOsPatchStatus(SystemCall call) {
        return OsPatchSteps.readiness();
    }

    /** The search, as a job: its status set, its end written by the caller. */
    static void search(UpdateJob j) {
        j.status = "running";
        final int total = 3;
        j.advance(1, total);
        j.write(I18n.tr("server.search.step1", Map.of("total", String.valueOf(total))));
        int code = j.run("pkg update 2>&1", org.daemoxcp.web.system.CatalogRefresh.LIMIT_SECONDS, null);
        if (code != 0) {
            j.fail(I18n.tr("server.search.pkgFailed", Map.of("code", String.valueOf(code))));
            return;
        }
        List<String> jailsLeft = JailSteps.refreshCatalogues(j);

        j.advance(2, total);
        j.write("");
        j.write(I18n.tr("server.search.step2", Map.of("total", String.valueOf(total))));
        // pkg audit also exits with 1 when it finds vulnerable packages: what counts is the database downloaded
        j.run("pkg audit -F -q 2>&1 | tail -5", 600, null);

        j.advance(3, total);
        j.write("");
        j.write(I18n.tr("server.search.step3", Map.of("total", String.valueOf(total))));
        String why = OsPatchSteps.fetchOnly(j);
        if (why != null) {
            j.fail(why);
            return;
        }
        // Which releases there are: a page that does not answer leaves the list of before, and is no reason to fail
        j.write("    " + org.daemoxcp.web.system.FreebsdSupport.refreshSaid());
        j.write("");
        j.complete(I18n.tr("server.search.done") + (jailsLeft.isEmpty() ? ""
                : " " + I18n.tr("server.search.jailsLeft", Map.of("list", String.join(", ", jailsLeft)))));
        j.write("=== " + j.outcome + " ===");
    }

    /** Starts the job on the package turn, with the package job's way back before the first step. */
    static JSONObject start(List<Step> steps, Map<String, String> approved) {
        String bad = problem(steps, approved, JailUpdates.jails());
        if (bad != null) return new JSONObject().put("success", false).put("error", bad);
        return start(steps, approved, 0, j -> { });
    }

    private static JSONObject start(List<Step> steps, Map<String, String> approved, int attempt, java.util.function.Consumer<UpdateJob> atTheEnd) {
        List<Step> list = new ArrayList<>(steps);
        Map<String, String> ok = new HashMap<>(approved);
        JSONArray kept = new JSONArray();
        for (Step st : list) kept.put(new JSONObject().put("kind", st.kind()).put("name", st.name()).put("signature", st.signature()));
        JSONObject r = PackageJobs.startResumable("all-" + System.currentTimeMillis(), "update_everything",
                counted(list.size(), "server.everything.job.one", "server.everything.job.other"), "update-everything",
                JobResume.of(kept, new JSONObject(ok), attempt), j -> run(j, list, ok, attempt > 0), atTheEnd);
        // Whatever an older interruption had left, this one covers it: the page plans it on the server as it is now.
        if (r.optBoolean("success")) JobResume.forget();
        return r;
    }

    /**
     * The rest of an interrupted "Update everything" (JobResume): the same steps and the same approved changes. "never" in
     * the answer when it cannot start at all, for example a jail deleted meanwhile.
     */
    static JSONObject resume(JSONObject left) {
        JSONObject kept = left.optJSONObject("resume");
        List<Step> steps = new ArrayList<>();
        Map<String, String> approved = new HashMap<>();
        JSONArray list = kept == null ? null : kept.optJSONArray("steps");
        JSONObject shown = kept == null ? null : kept.optJSONObject("approved");
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject st = list.optJSONObject(i);
            steps.add(st == null ? null : new Step(st.optString("kind"), st.optString("name"), st.optString("signature")));
        }
        if (shown != null) for (String k : shown.keySet()) approved.put(k, shown.optString(k));
        String bad = problem(steps, approved, JailUpdates.jails());
        if (bad != null) return new JSONObject().put("success", false).put("never", true).put("error", bad);
        JSONObject r = start(steps, approved, kept.optInt("attempt", 0) + 1,
                j -> JobResume.ended(left, "completed".equals(j.status), j.errorMessage));
        if (r.optBoolean("success"))
            org.daemoxcp.web.security.AuthStore.audit("", "UPDATE_EVERYTHING_RESUMED", left.optString("id") + " -> " + r.optString("jobId"), "");
        return r;
    }

    /**
     * Null if the steps can run; otherwise why not. From 1 to MAX_STEPS steps, each kind in its place, FreeBSD and the other
     * packages at most once, a family only once, a jail only once and only one that is here, valid names and
     * fingerprints; the approved changes with valid names and versions. Pure, given the jails.
     */
    static String problem(List<Step> steps, Map<String, String> approved, List<String> jails) {
        String bad = I18n.tr("server.everything.bad");
        if (steps == null || approved == null || steps.isEmpty() || steps.size() > MAX_STEPS || approved.size() > MAX_APPROVED) return bad;
        int last = -1;
        Set<String> seen = new HashSet<>();
        for (Step st : steps) {
            if (st == null || st.kind() == null || st.name() == null || st.signature() == null) return bad;
            Integer at = PLACE.get(st.kind());
            boolean repeatable = "package".equals(st.kind()) || "jail".equals(st.kind());
            if (at == null || at < last || (!repeatable && !seen.add(st.kind()))) return bad;
            last = at;
            switch (st.kind()) {
                case "os" -> { if (!st.name().isEmpty() || !st.signature().isEmpty()) return bad; }
                case "plain" -> { if (!st.name().isEmpty() || !SignedPlans.validSignature(st.signature())) return bad; }
                case "package" -> {
                    // The empty fingerprint: a step held only by a package an earlier step updates. It is checked when
                    // its turn comes, and runs only if its plan stays among the changes shown.
                    if (!SystemApi.validPkg(st.name()) || !(st.signature().isEmpty() || SignedPlans.validSignature(st.signature()))) return bad;
                    if (SystemPackages.isPanelJdk(st.name()) || !seen.add("package " + PackageUpgrade.familyOf(st.name()))) return bad;
                }
                case "jail" -> {
                    if (!PHP_VERSION.matcher(st.name()).matches() || !st.signature().isEmpty()) return bad;
                    if (jails == null || !jails.contains(st.name())) return I18n.tr("server.jailUpdates.noJail", Map.of("v", st.name()));
                    if (!seen.add("jail " + st.name())) return bad;
                }
                case "java" -> {
                    // The empty fingerprint as for a package: its plan is checked at its turn, after the others' steps.
                    if (!SystemPackages.isPanelJdk(st.name()) || !(st.signature().isEmpty() || SignedPlans.validSignature(st.signature()))) return bad;
                }
                default -> { return bad; }
            }
        }
        for (Map.Entry<String, String> e : approved.entrySet())
            if (!SystemApi.validPkg(e.getKey()) || e.getValue() == null || !VERSION.matcher(e.getValue()).matches()) return bad;
        return null;
    }

    /** The steps one after the other; the first that does not go well stops the job. The end is written by the caller. */
    static void run(UpdateJob job, List<Step> steps, Map<String, String> approved) {
        run(job, steps, approved, false);
    }

    /** @param resumed the steps of an interrupted job: those it had already done have nothing left to do */
    private static void run(UpdateJob job, List<Step> asked, Map<String, String> approved, boolean resumed) {
        List<Step> steps = packagesFirst(asked);
        int total = steps.size();
        SignedPlans.APPROVED_CHANGES.set(approved);
        // The outcome of FreeBSD's patches ("installed ... a restart is needed"): the chain's outcome would replace
        // it, and the restart left could no longer be read under the row. It is added to the outcome, either way.
        String osNote = "";
        try {
            for (int i = 0; i < total; i++) {
                Step st = steps.get(i);
                String label = label(st);
                job.status = "running";
                job.errorMessage = "";
                job.write("");
                job.write("=== " + I18n.tr("server.everything.step", Map.of("i", String.valueOf(i + 1),
                        "n", String.valueOf(total), "name", label)) + " ===");
                switch (st.kind()) {
                    case "os" -> {
                        OsPatchSteps.steps(job);
                        if ("completed".equals(job.status)) osNote = job.outcome;
                    }
                    case "plain" -> {
                        if (resumed && PackageUpdates.nothingPlain()) {
                            job.write(I18n.tr("server.everything.already", Map.of("name", label)));
                            job.status = "completed";
                        } else PackageUpdates.plainSteps(job, st.signature());
                    }
                    case "package" -> {
                        if ((i > 0 || resumed) && PackageUpgrade.nothingNewer(st.name())) {
                            job.write(I18n.tr("server.everything.already", Map.of("name", label)));
                            job.status = "completed";
                        } else PackageUpgrade.guidedSteps(job, st.name(), st.signature());
                    }
                    case "jail" -> JailSteps.step(job, st.name());
                    case "java" -> {
                        if ((i > 0 || resumed) && PackageUpgrade.nothingNewer(st.name())) {
                            job.write(I18n.tr("server.everything.already", Map.of("name", label)));
                            job.status = "completed";
                        } else JavaStep.steps(job, st.name(), st.signature());
                    }
                    default -> job.fail(I18n.tr("server.everything.bad"));
                }
                if (!"completed".equals(job.status)) {
                    List<String> rest = new ArrayList<>();
                    for (Step after : steps.subList(i + 1, total)) rest.add(label(after));
                    String why = job.errorMessage == null ? "" : job.errorMessage;
                    String stopped = I18n.tr(rest.isEmpty() ? "server.everything.stoppedLast" : "server.everything.stopped",
                            Map.of("i", String.valueOf(i + 1), "n", String.valueOf(total), "name", label,
                                    "why", why, "rest", String.join(", ", rest)))
                            + (osNote.isEmpty() ? "" : " " + osNote);
                    job.write("");
                    job.fail("=== " + stopped + " ===");
                    job.errorMessage = stopped;
                    return;
                }
            }
            job.complete((job.handedOver ? counted(total, "server.everything.doneJava.one", "server.everything.doneJava.other")
                    : counted(total, "server.everything.done.one", "server.everything.done.other")) + (osNote.isEmpty() ? "" : " " + osNote));
            job.write("");
            job.write("=== " + job.outcome + " ===");
        } finally {
            SignedPlans.APPROVED_CHANGES.remove();
        }
    }

    /**
     * FreeBSD first, except when all that is left of it is an older update's last run and a package still asks for a
     * library that run takes away: then after the packages, whose new versions no longer ask for it (FreebsdHalfway).
     */
    static List<Step> packagesFirst(List<Step> steps) {
        boolean packages = steps.stream().anyMatch(s -> "plain".equals(s.kind()) || "package".equals(s.kind()));
        if (!packages || !"os".equals(steps.get(0).kind()) || !oldLibrariesInUse.getAsBoolean()) return steps;
        List<Step> out = new ArrayList<>(steps.subList(1, steps.size()));
        int at = 0;
        while (at < out.size() && !"jail".equals(out.get(at).kind()) && !"java".equals(out.get(at).kind())) at++;
        out.add(at, steps.get(0));
        return out;
    }

    /** FreebsdHalfway.waitsForPackages; a test may put another in its place. */
    static java.util.function.BooleanSupplier oldLibrariesInUse = org.daemoxcp.web.system.FreebsdHalfway::waitsForPackages;

    /** A text with a number: its form for one, or for the others. */
    static String counted(int n, String one, String other) {
        return I18n.tr(n == 1 ? one : other, Map.of("n", String.valueOf(n)));
    }

    /** The name of a step, for the log and the messages. */
    static String label(Step st) {
        return switch (st.kind()) {
            case "os" -> I18n.tr("server.everything.os");
            case "plain" -> I18n.tr("server.everything.plain");
            case "jail" -> I18n.tr("server.jailStep.title", Map.of("v", st.name()));
            case "java" -> I18n.tr("server.everything.java");
            default -> st.name();
        };
    }
}
