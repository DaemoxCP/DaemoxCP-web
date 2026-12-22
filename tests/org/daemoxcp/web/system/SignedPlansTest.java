package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * The signed plans of the package steps (UPDATES-LIKE-MAIL.md, stage 2; DaemoxCP Mail's PlanDivergenceTest,
 * DestructivePlanTest and PlanAfterFetchTest): what changed without being in the plan, the plans that remove or
 * downgrade packages, the changes "Update everything" showed, the fingerprint of the changes only, the refusal written
 * in the log, the plan computed again after the download. The inventory lines go through the real parser of
 * {@code pkg query '%n\t%v\t%k'}: maps built by hand would skip the place where a key or format fault hides.
 */
public class SignedPlansTest {

    private static int failures = 0, skipped = 0;

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        Path dir = Files.createTempDirectory("signed-plans-test");
        System.setProperty("daemoxcp.web.jobs.dir", dir.resolve("jobs").toString());

        // ===== 1. A removal outside the plan (DaemoxCP Mail's finding 14, with web packages) =====
        Map<String, String> before = inventory("pcre2\t10.45\t0\nnginx\t1.30.5_1,3\t1\nphp84\t8.4.15\t1\n");
        Map<String, String> after = inventory("pcre2-new\t10.46\t0\nnginx\t1.30.5_4,3\t1\nphp84\t8.4.15\t1\n");
        JSONArray d = UpgradeOutcome.divergences(before, after, plan(
                change("install", "pcre2-new", "", "10.46"),
                change("upgrade", "nginx", "1.30.5_1,3", "1.30.5_4,3"),
                change("reinstall", "php84", "8.4.15", "8.4.15")));
        check("a removal outside the plan is seen, and only that", d.length() == 1);
        check("  it is pcre2, removed, with its version", "pcre2".equals(field(d, "name"))
                && "removed".equals(field(d, "happened")) && "10.45".equals(field(d, "from")));
        check("  the line names the package and says it was not in the plan", d.length() == 1
                && UpgradeOutcome.divergenceInLine(d.getJSONObject(0)).contains("pcre2")
                && UpgradeOutcome.divergenceInLine(d.getJSONObject(0)).contains("not in the signed plan"));

        // ===== 2. The plan followed to the letter =====
        check("plan followed: no divergence", UpgradeOutcome.divergences(
                inventory("nginx\t1.30.5_1,3\t1\nmysql84-server\t8.4.7\t1\n"),
                inventory("nginx\t1.30.6,3\t1\nmysql84-server\t8.4.7\t1\n"),
                plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3"))).isEmpty());

        // ===== 3. Installed outside the plan, at another version, removed instead of upgraded =====
        JSONArray inst = UpgradeOutcome.divergences(inventory("nginx\t1.30.6,3\t1\n"),
                inventory("nginx\t1.30.6,3\t1\nlibzip\t1.12.1\t0\n"), plan());
        check("an installation outside the plan is seen, with its version", inst.length() == 1
                && "installed".equals(field(inst, "happened")) && "1.12.1".equals(field(inst, "to")));
        JSONArray other = UpgradeOutcome.divergences(inventory("nginx\t1.30.5_1,3\t1\n"),
                inventory("nginx\t1.31.0,3\t1\n"), plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3")));
        check("a version other than the approved one is seen, and the reason says what the plan said",
                other.length() == 1 && field(other, "why").contains("1.30.6,3"));
        JSONArray gone = UpgradeOutcome.divergences(inventory("nginx\t1.30.5_1,3\t1\n"), inventory(""),
                plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3")));
        check("a package the plan upgrades, removed instead, is seen",
                gone.length() == 1 && "removed".equals(field(gone, "happened")));
        check("  and the reason says the kind of change in words",
                gone.length() == 1 && field(gone, "why").contains(PackagePlan.kindName("upgrade")));

        // ===== 4. What is not a divergence =====
        check("a planned removal", UpgradeOutcome.divergences(inventory("pcre2\t10.45\t0\n"), inventory(""),
                plan(change("remove", "pcre2", "10.45", ""))).isEmpty());
        check("a reinstallation (the inventory cannot see it: verifyOutcome does)", UpgradeOutcome.divergences(
                inventory("php84\t8.4.15\t1\n"), inventory("php84\t8.4.15\t1\n"),
                plan(change("reinstall", "php84", "8.4.15", "8.4.15"))).isEmpty());
        check("an upgrade promised and not done (verifyOutcome catches it, not said twice)", UpgradeOutcome.divergences(
                inventory("nginx\t1.30.5_1,3\t1\n"), inventory("nginx\t1.30.5_1,3\t1\n"),
                plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3"))).isEmpty());
        check("pkg updating itself when the plan declares it", UpgradeOutcome.divergences(
                inventory("pkg\t2.1.0\t0\n"), inventory("pkg\t2.2.0\t0\n"),
                plan(change("upgrade", "pkg", "2.1.0", "2.2.0"))).isEmpty());
        check("but if the plan does not declare it, it is one", UpgradeOutcome.divergences(
                inventory("pkg\t2.1.0\t0\n"), inventory("pkg\t2.2.0\t0\n"), plan()).length() == 1);
        check("identical inventories and an empty plan: nothing to say", UpgradeOutcome.divergences(
                Map.of("nginx", "1.30.6,3"), Map.of("nginx", "1.30.6,3"), new JSONObject()).isEmpty());

        // ===== 5. Plans that remove or downgrade packages do not run =====
        String reason = SignedPlans.destructivePlanReason(plan(
                change("install", "pcre2-new", "", "10.46"),
                change("upgrade", "nginx", "1.30.5_1,3", "1.30.5_4,3"),
                change("remove", "pcre2", "10.45", "")));
        check("a plan that removes a package does not run, and the reason names it with its version",
                reason != null && reason.contains("pcre2 10.45"));
        check("  the installation and the upgrade are not counted as removals",
                SignedPlans.destructiveChanges(plan(change("install", "pcre2-new", "", "10.46"),
                        change("remove", "pcre2", "10.45", ""))).getJSONArray("removes").length() == 1);
        String down = SignedPlans.destructivePlanReason(plan(change("downgrade", "php84", "8.4.15", "8.4.14")));
        check("a downgrade does not run, and the reason says from which version to which",
                down != null && down.contains("8.4.15") && down.contains("8.4.14"));
        String both = SignedPlans.destructivePlanReason(plan(change("remove", "pcre2", "10.45", ""),
                change("remove", "libzip", "1.12.1", ""), change("downgrade", "php84", "8.4.15", "8.4.14")));
        check("removals and a downgrade together: all named", both != null && both.contains("pcre2")
                && both.contains("libzip") && both.contains("php84"));
        check("upgrades, installations and reinstallations stop nothing", SignedPlans.destructivePlanReason(plan(
                change("upgrade", "nginx", "1.30.5_2,3", "1.30.6,3"), change("install", "libzip", "", "1.12.1"),
                change("reinstall", "php84", "8.4.15", "8.4.15"))) == null);
        check("empty, keyless and null plans: no made-up reason", SignedPlans.destructivePlanReason(plan()) == null
                && SignedPlans.destructivePlanReason(new JSONObject()) == null
                && SignedPlans.destructivePlanReason(null) == null);
        check("a removal the job declares is the job, not a side effect", SignedPlans.destructivePlanReason(plan(
                change("remove", "mysql80-server", "8.0.46", "").put("intended", true),
                change("install", "mysql84-server", "", "8.4.7"))) == null);
        String undeclared = SignedPlans.destructivePlanReason(plan(
                change("remove", "mysql80-client", "8.0.46", "").put("intended", true),
                change("remove", "php84-mysqli", "8.4.15", "")));
        check("  and one it did not declare still stops it, named alone",
                undeclared != null && undeclared.contains("php84-mysqli") && !undeclared.contains("mysql80-client"));

        // ===== 6. The changes "Update everything" showed =====
        Map<String, String> shown = Map.of("nginx", "1.30.6,3", "pcre2", "10.46", "php84", "8.4.15");
        JSONObject inside = plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3"),
                change("reinstall", "php84", "8.4.15", "8.4.15"));
        check("a plan whose changes were all shown, at the same versions, is within them",
                SignedPlans.withinApproved(inside, shown));
        JSONObject grownBy = plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3"),
                change("install", "libzip", "", "1.12.1"));
        List<String> outside = SignedPlans.outsideApproved(grownBy, shown);
        check("a change not shown is outside, and only that one is named",
                !SignedPlans.withinApproved(grownBy, shown) && outside.size() == 1 && outside.get(0).contains("libzip"));
        check("the same package at another version is outside", !SignedPlans.withinApproved(
                plan(change("upgrade", "nginx", "1.30.5_1,3", "1.31.0,3")), shown));
        check("a removal or a downgrade is never within, even of a package shown",
                !SignedPlans.withinApproved(plan(change("remove", "pcre2", "10.45", "")), shown)
                && !SignedPlans.withinApproved(plan(change("downgrade", "nginx", "1.30.6,3", "1.30.5,3")), shown));
        check("a plan not measured, or without changes' list, is never within",
                !SignedPlans.withinApproved(new JSONObject().put("changes", new JSONArray()), shown)
                && !SignedPlans.withinApproved(new JSONObject().put("measured", true), shown));
        check("without the shown changes (outside \"Update everything\") only the fingerprint counts",
                !SignedPlans.planAccepted("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb", inside)
                && SignedPlans.planAccepted("aaaaaaaaaaaaaaaa", "aaaaaaaaaaaaaaaa", inside));
        SignedPlans.APPROVED_CHANGES.set(shown);
        try {
            check("inside \"Update everything\" a plan within what was shown is accepted with another fingerprint",
                    SignedPlans.planAccepted("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb", inside));
            check("  and one with a change not shown is not",
                    !SignedPlans.planAccepted("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb", grownBy));
        } finally {
            SignedPlans.APPROVED_CHANGES.remove();
        }
        check("an empty fingerprint never matches an empty approval", !SignedPlans.planAccepted("", "", plan()));
        check("the fingerprint from the page: sixteen hexadecimal digits", SignedPlans.validSignature("0123456789abcdef")
                && !SignedPlans.validSignature("0123456789ABCDEF") && !SignedPlans.validSignature("0123")
                && !SignedPlans.validSignature(null) && !SignedPlans.validSignature("0123456789abcdef\n"));

        // ===== 7. The fingerprint of the changes, and the readable lines =====
        JSONObject a = plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3"), change("install", "libzip", "", "1.12.1"))
                .put("unlockedPackages", new JSONArray().put("nginx"));
        JSONObject b = plan(change("install", "libzip", "", "1.12.1"), change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3"));
        check("the same changes in another order, one with the unlock and one without: the same changes' fingerprint",
                PackagePlan.changesSignature(a).equals(PackagePlan.changesSignature(b)));
        check("  sixteen hexadecimal digits", SignedPlans.validSignature(PackagePlan.changesSignature(a)));
        check("  while the full fingerprint tells them apart (the unlock is in it)",
                !PackagePlan.signature(a).equals(PackagePlan.signature(b)));
        check("one more change: another changes' fingerprint", !PackagePlan.changesSignature(a).equals(
                PackagePlan.changesSignature(plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3")))));
        List<String> lines = PackagePlan.changesInLines(b);
        check("the readable lines: sorted, the kind in words, from -> to only when it moves",
                lines.size() == 2 && lines.equals(lines.stream().sorted().toList())
                && lines.contains(PackagePlan.kindName("install") + " libzip -> 1.12.1")
                && lines.contains(PackagePlan.kindName("upgrade") + " nginx 1.30.5_1,3 -> 1.30.6,3")
                && PackagePlan.changesInLines(plan(change("reinstall", "php84", "8.4.15", "8.4.15")))
                        .equals(List.of(PackagePlan.kindName("reinstall") + " php84 8.4.15")));
        check("null and empty plans: no lines, a fingerprint all the same",
                PackagePlan.changesInLines(null).isEmpty() && PackagePlan.changesSignature(null).length() == 16);
        check("the version shown before a guided update is the one the plan installs, not the catalogue's first line",
                PackagePlan.plannedVersion(a, "nginx").equals("1.30.6,3") && PackagePlan.plannedVersion(a, "libzip").equals("1.12.1")
                && PackagePlan.plannedVersion(a, "php84").isEmpty() && PackagePlan.plannedVersion(null, "nginx").isEmpty());

        // ===== 8. The refusal, written in the job's log =====
        UpdateJob job = UpdateJob.create("signed-test-1", "guided_update", "test");
        JSONObject current = plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3")).put("signature", "bbbbbbbbbbbbbbbb");
        String refused = SignedPlans.approvedPlanMismatch(job, current, "aaaaaaaaaaaaaaaa");
        String log = job.toJson().getString("consoleLog");
        check("a plan other than the one read is refused with the reason to read it again",
                refused != null && refused.contains("changed since you read it"));
        check("  the log has both fingerprints, the plan of now, and that nothing was touched",
                log.contains("aaaaaaaaaaaaaaaa") && log.contains("bbbbbbbbbbbbbbbb") && log.contains("nginx 1.30.5_1,3 -> 1.30.6,3")
                && log.contains("Nothing was touched"));
        SignedPlans.APPROVED_CHANGES.set(Map.of("nginx", "1.30.6,3"));
        try {
            UpdateJob job2 = UpdateJob.create("signed-test-2", "update_everything", "test");
            String why = SignedPlans.approvedPlanMismatch(job2, plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3"),
                    change("install", "libzip", "", "1.12.1")).put("signature", "bbbbbbbbbbbbbbbb"), "");
            check("inside \"Update everything\" the refusal names the change the confirmation did not show",
                    why != null && why.contains("libzip") && !why.contains("nginx"));
            UpdateJob job3 = UpdateJob.create("signed-test-3", "update_everything", "test");
            check("  and a step within what was shown starts, its plan written line by line",
                    SignedPlans.approvedPlanMismatch(job3, plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3"))
                            .put("signature", "cccccccccccccccc"), "") == null
                    && job3.toJson().getString("consoleLog").contains("exact plan (fingerprint cccccccccccccccc)"));
        } finally {
            SignedPlans.APPROVED_CHANGES.remove();
        }

        // ===== 9. The plan computed again after the download =====
        JSONObject approved = plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3"));
        UpdateJob f1 = UpdateJob.create("signed-test-4", "guided_update", "test");
        SignedPlans.Recheck same = SignedPlans.fetchAndRecheck(f1, "echo fetched \"$1\"", List.of("nginx"), approved,
                () -> plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3")));
        check("the same changes after the download: going on with the approved plan",
                same.stop() == null && same.plan() == approved);
        check("  the download's output is in the log, with its value", f1.toJson().getString("consoleLog").contains("fetched nginx"));
        UpdateJob f2 = UpdateJob.create("signed-test-5", "guided_update", "test");
        SignedPlans.Recheck grew = SignedPlans.fetchAndRecheck(f2, "true", List.of(), approved,
                () -> plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.6,3"), change("remove", "pcre2", "10.45", "")));
        check("grown by a removal after the download: stopped, and the reason names the removal",
                grew.stop() != null && grew.stop().contains("pcre2 10.45"));
        check("  the log shows the approved plan and the plan of now",
                f2.toJson().getString("consoleLog").contains("the approved one:")
                && f2.toJson().getString("consoleLog").contains("what pkg would do now:"));
        UpdateJob f3 = UpdateJob.create("signed-test-6", "guided_update", "test");
        SignedPlans.Recheck grewOther = SignedPlans.fetchAndRecheck(f3, "true", List.of(), approved,
                () -> plan(change("upgrade", "nginx", "1.30.5_1,3", "1.30.7,3")));
        check("changed in another way: stopped, nothing nobody approved",
                grewOther.stop() != null && grewOther.stop().contains("nobody approved"));
        UpdateJob f4 = UpdateJob.create("signed-test-7", "guided_update", "test");
        SignedPlans.Recheck failed = SignedPlans.fetchAndRecheck(f4, "exit 3", List.of(), approved,
                () -> { throw new AssertionError("the plan must not be computed after a failed download"); });
        check("a failed download: stopped with its code, the plan not computed again",
                failed.stop() != null && failed.stop().contains("3"));
        UpdateJob f5 = UpdateJob.create("signed-test-8", "guided_update", "test");
        SignedPlans.Recheck unread = SignedPlans.fetchAndRecheck(f5, "true", List.of(), approved,
                () -> new JSONObject().put("measured", false));
        check("a plan that cannot be read again: stopped", unread.stop() != null);

        // ===== 10. The contract with the real pkg =====
        if (!PackagePlan.run("pkg -N >/dev/null 2>&1", 15).succeeded()) {
            skip("pkg's real inventory: pkg is not on this machine");
        } else {
            Map<String, String> real = UpgradeOutcome.versionsOnly(PackagePlan.installed());
            check("the real inventory is not empty, every package with a version", !real.isEmpty()
                    && real.values().stream().allMatch(v -> v != null && !v.isEmpty()));
            check("two inventories in a row produce no divergences", UpgradeOutcome.divergences(real,
                    UpgradeOutcome.versionsOnly(PackagePlan.installed()), new JSONObject()).isEmpty());
        }

        for (String id : List.of("signed-test-1", "signed-test-2", "signed-test-3", "signed-test-4", "signed-test-5",
                "signed-test-6", "signed-test-7", "signed-test-8")) UpdateJob.JOBS.remove(id);
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
        System.out.println();
        if (skipped > 0) System.out.println(skipped + " CHECKS SKIPPED (they say so above)");
        System.out.println(failures == 0 ? "ALL OK" : failures + " CHECKS FAILED");
        if (failures > 0) System.exit(1);
    }

    private static Map<String, String> inventory(String pkgQueryOutput) {
        return UpgradeOutcome.versionsOnly(PackagePlan.installed(pkgQueryOutput));
    }

    /** A field of the first divergence, or "": a failing test must say everything that is wrong. */
    private static String field(JSONArray d, String key) {
        return d.length() == 0 ? "" : d.getJSONObject(0).optString(key);
    }

    private static JSONObject change(String type, String name, String from, String to) {
        return new JSONObject().put("type", type).put("name", name).put("from", from).put("to", to);
    }

    private static JSONObject plan(JSONObject... changes) {
        JSONArray c = new JSONArray();
        for (JSONObject x : changes) c.put(x);
        return new JSONObject().put("changes", c).put("measured", true).put("runnable", true);
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "  ok   " : "  NO   ") + name);
        if (!ok) failures++;
    }

    private static void skip(String name) {
        System.out.println("  --   SKIPPED: " + name);
        skipped++;
    }
}
