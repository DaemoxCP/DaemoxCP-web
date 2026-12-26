package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One package upgraded on its own: the checks before, then the guided upgrade in a job.
 *
 * <p>Split out of {@link SystemPackages} (CLASS-SPLIT.md, stage 4).
 */
final class PackageUpgrade {

    private PackageUpgrade() {}

    /** The action "package_preflight". */
    static JSONObject actionPackagePreflight(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        String n = req.optString("package", "");
        String notNow = org.daemoxcp.web.system.PackageQueue.planNotNow();
        resp = !SystemApi.validPkg(n) ? new JSONObject().put("success", false).put("error", I18n.tr("server.w.packagePreflight.1"))
             : notNow != null ? new JSONObject().put("success", false).put("error", notNow)
             : packagePreflight(n);
        return resp;
    }

    /**
     * The family a package belongs to, as a name: "php84" for php84 and its extensions, "mysql84" for the MySQL server and
     * client of that version, the package itself otherwise. Two steps of "Update everything" never move the same family.
     */
    static String familyOf(String name) {
        if (name == null) return "";
        if (name.matches("^php[0-9]+(-.+)?$")) return name.replaceAll("^(php[0-9]+).*$", "$1");
        if (name.matches("^mysql[0-9]+-(server|client)$")) return name.replaceAll("^(mysql[0-9]+)-.*$", "$1");
        return name;
    }

    /**
     * The packages that must move together with {@code name}, among the installed ones. PHP with
     * the extensions of the SAME version (php84 and php84-*), MySQL server with its client: if
     * one of the two stays protected, pkg stops on the locked dependency.
     */
    private static java.util.List<String> familyMembers(String name) {
        String rule = null;
        if (name.matches("^php[0-9]+(-.+)?$")) rule = "^" + name.replaceAll("^(php[0-9]+).*$", "$1") + "(-.+)?$";
        else if (name.matches("^mysql[0-9]+-(server|client)$"))
            rule = "^" + name.replaceAll("^(mysql[0-9]+)-.*$", "$1") + "-(server|client)$";
        java.util.List<String> members = new java.util.ArrayList<>();
        if (rule == null) { members.add(name); return members; }
        for (String line : SystemApi.out("pkg query %n 2>/dev/null").split("\n")) {
            String t = line.trim();
            if (SystemApi.validPkg(t) && t.matches(rule)) members.add(t);
        }
        if (!members.contains(name)) members.add(0, name);
        return members;
    }

    /**
     * True when the catalogue has nothing newer for the package and its family: an earlier step of "Update everything"
     * updated them already (pkg had to change them with others). False when that could not be read.
     */
    static boolean nothingNewer(String name) {
        org.daemoxcp.web.system.PackagePlan.Result read = org.daemoxcp.web.system.PackagePlan.readUpgradable();
        if (!read.succeeded() || SystemApi.out("pkg query %v \"$1\" 2>/dev/null", name).isEmpty()) return false;
        java.util.Map<String, String> newer = org.daemoxcp.web.system.PackagePlan.toUpgrade(read.output());
        return familyMembers(name).stream().noneMatch(newer::containsKey);
    }

    /**
     * Checks and EXACT plan to upgrade ONE protected package, with its family.
     *
     * Before, the only way to upgrade a protected package was the full maintenance, which
     * upgrades them all together: "kafka 4.3.0 -> 4.3.1, minor upgrade" appeared in the
     * table with no way to do it on its own. Here the upgrade of that one is prepared, and
     * nothing else, saying first what will change: the plan is asked of pkg on a copy of its
     * database, with the same protections removed that the real upgrade will remove. None of
     * this touches the system.
     */
    static JSONObject packagePreflight(String name) {
        JSONObject r = new JSONObject();
        if (!SystemApi.validPkg(name)) return r.put("success", false).put("error", I18n.tr("server.w.packagePreflight.1"));
        JSONArray checks = new JSONArray();
        boolean block = false;

        String version = SystemApi.out("pkg query %v \"$1\" 2>/dev/null", name);
        if (version.isEmpty()) {
            SystemApi.addCheck(checks, "installed", I18n.tr("server.w.packagePreflight.2"), "block", I18n.tr("server.w.packagePreflight.3", java.util.Map.of("name", String.valueOf(name))));
            block = true;
        } else {
            SystemApi.addCheck(checks, "installed", I18n.tr("server.w.packagePreflight.2"), "ok", name + " " + version);
        }
        // The version shown is the one pkg's plan installs: rquery lists every version of every catalogue, and its first
        // line is not the one pkg chooses (measured on the bench on 21/12/2026: a catalogue with 1.1, 1.2 and 1.3, the
        // check said 1.1 and pkg installed 1.3). The first line stays only if the plan cannot be read.
        java.util.List<String> family = familyMembers(name);
        // The protected packages the new versions depend on: left locked, pkg would install something else in their place
        // (PackageOrder). An older one is updated with these ("Update everything" does it before, in its own step, and at
        // this one's turn there are none left); an up-to-date one is only unlocked meanwhile.
        var here = org.daemoxcp.web.system.PackageOrder.installed(SystemPackages::reasonNotToUnlock);
        java.util.List<String> changing = new java.util.ArrayList<>(family);
        changing.retainAll(here.older());
        var need = org.daemoxcp.web.system.PackageOrder.need(changing, here, org.daemoxcp.web.system.PackageOrder.catalogue());
        need.unlock().removeAll(family);
        java.util.List<String> requested = new java.util.ArrayList<>(family);
        for (String n : need.first()) if (!requested.contains(n)) requested.add(n);
        JSONObject plan = org.daemoxcp.web.system.PackagePlan.planFor(requested, need.unlock(), SystemPackages.lockedSet(), SystemPackages::reasonNotToUnlock);
        String available = org.daemoxcp.web.system.PackagePlan.plannedVersion(plan, name);
        if (available.isEmpty()) available = SystemApi.out("pkg rquery -U %v \"$1\" 2>/dev/null", name).split("\n")[0].trim();
        boolean major = PackageUpdates.significantJump(name, version, available);
        r.put("name", name).put("current", version).put("available", available).put("majorJump", major);

        JSONObject ad = PackageUpdates.advisoryFor(name, major);
        if (ad != null) {
            r.put("advisory", ad);
            boolean mustWait = "wait".equals(ad.optString("level"));
            SystemApi.addCheck(checks, "advisory", I18n.tr("server.w.packagePreflight.4"), mustWait ? "block" : ad.optString("level"),
                    ad.optString("text"));
            if (mustWait) block = true;
        }
        // The Java the panel runs on: its own step, with the panel stopped (JavaStep).
        boolean runsThePanel = SystemPackages.isPanelJdk(name);
        if (runsThePanel) {
            String notNow = org.daemoxcp.web.system.JavaUpdate.notNow();
            SystemApi.addCheck(checks, "java", I18n.tr("server.java.check"), notNow == null ? "check" : "block",
                    notNow == null ? I18n.tr(withKafka() ? "server.java.stops" : "server.java.stopsNoKafka") : notNow);
            if (notNow != null) block = true;
        }
        if (java.nio.file.Files.exists(java.nio.file.Paths.get(SystemApi.MAINT_STATE))) {
            SystemApi.addCheck(checks, "state", I18n.tr("server.w.packagePreflight.5"), "block",
                    I18n.tr("server.w.packagePreflight.6", java.util.Map.of("maintState", String.valueOf(SystemApi.MAINT_STATE))));
            block = true;
        }

        r.put("family", new JSONArray(family)).put("requested", new JSONArray(requested));
        if (family.size() > 1) {
            SystemApi.addCheck(checks, "family", I18n.tr("server.w.packagePreflight.7"), "check",
                    I18n.tr("server.w.pf.family", java.util.Map.of("n", String.valueOf(family.size()), "list", String.valueOf(String.join(", ", family)))));
        }

        java.util.List<String> services = new java.util.ArrayList<>();
        if (!plan.optBoolean("success") || !plan.optBoolean("measured")) {
            SystemApi.addCheck(checks, "plan", I18n.tr("server.w.packagePreflight.8"), "block",
                    I18n.tr("server.w.pf.noPlan", java.util.Map.of("err", String.valueOf(plan.optString("error", "?")))));
            block = true;
        } else {
            JSONArray changes = plan.getJSONArray("changes");
            java.util.List<String> removed = new java.util.ArrayList<>(), downgrades = new java.util.ArrayList<>(),
                    stillVulnerable = new java.util.ArrayList<>(), lines = new java.util.ArrayList<>();
            for (int i = 0; i < changes.length(); i++) {
                JSONObject c = changes.getJSONObject(i);
                String n = c.getString("name");
                if ("remove".equals(c.getString("type"))) removed.add(n + " " + c.getString("from"));
                if ("downgrade".equals(c.getString("type"))) downgrades.add(n + " " + c.getString("from") + " -> " + c.getString("to"));
                if (c.optBoolean("stillVulnerable")) stillVulnerable.add(n + " " + c.getString("to"));
                lines.add(n + " " + (c.getString("from").isEmpty() ? I18n.tr("server.w.pf.new") : c.getString("from"))
                        + (c.getString("to").isEmpty() ? " " + I18n.tr("server.w.pf.removed") : " -> " + c.getString("to")));
            }
            JSONArray blockers = plan.getJSONArray("blockers");
            for (int i = 0; i < blockers.length(); i++) {
                JSONObject x = blockers.getJSONObject(i);
                SystemApi.addCheck(checks, "plan-blocked", I18n.tr("server.w.packagePreflight.9"), "block",
                        I18n.tr("server.w.pf.blockedBy", java.util.Map.of("name", String.valueOf(x.getString("name")), "why", String.valueOf(x.getString("reason")))));
                block = true;
            }
            JSONArray err = plan.getJSONArray("pkgErrors");
            if (err.length() > 0 || plan.optBoolean("hasConflicts")) {
                SystemApi.addCheck(checks, "plan-errors", I18n.tr("server.w.packagePreflight.10"), "block",
                        String.join(" | ", SystemPackages.toList(err)) + (plan.optBoolean("hasConflicts") ? " " + I18n.tr("server.w.pf.conflicts") : ""));
                block = true;
            }
            if (!removed.isEmpty()) {
                SystemApi.addCheck(checks, "plan-removals", I18n.tr("server.w.packagePreflight.11"), "block",
                        I18n.tr("server.w.pf.removes", java.util.Map.of("list", String.valueOf(String.join(", ", removed)))));
                block = true;
            }
            if (!downgrades.isEmpty()) {
                SystemApi.addCheck(checks, "plan-downgrades", I18n.tr("server.w.packagePreflight.12"), "block",
                        I18n.tr("server.w.pf.older", java.util.Map.of("list", String.valueOf(String.join(", ", downgrades)))));
                block = true;
            }
            if (SystemPackages.toList(plan.getJSONArray("unchangedPackages")).contains(name)) {
                SystemApi.addCheck(checks, "plan-stopped", I18n.tr("server.w.packagePreflight.13"), "block",
                        I18n.tr("server.w.packagePreflight.14", java.util.Map.of("name", String.valueOf(name))));
                block = true;
            }
            if (!stillVulnerable.isEmpty()) {
                SystemApi.addCheck(checks, "plan-vulnerable", I18n.tr("server.w.packagePreflight.15"), "check",
                        I18n.tr("server.w.pf.stillVuln", java.util.Map.of("list", String.valueOf(String.join(", ", stillVulnerable)))));
            }
            java.util.List<String> extra = new java.util.ArrayList<>(SystemPackages.toList(plan.getJSONArray("unlockedPackages")));
            extra.removeAll(family);
            extra.removeAll(need.unlock());
            if (!need.unlock().isEmpty()) {
                SystemApi.addCheck(checks, "plan-unlocked", I18n.tr("server.w.packagePreflight.19"), "check",
                        I18n.tr("server.w.pf.unlockedMeanwhile", java.util.Map.of("list", String.join(", ", need.unlock()))));
            }
            if (!extra.isEmpty()) {
                SystemApi.addCheck(checks, "plan-dependencies", I18n.tr("server.w.packagePreflight.16"), "check",
                        I18n.tr("server.w.pf.extraLocked", java.util.Map.of("list", String.valueOf(String.join(", ", extra)))));
            }
            if (!block) {
                SystemApi.addCheck(checks, "plan", I18n.tr("server.w.packagePreflight.8"), "ok",
                        changes.length() == 1
                        ? I18n.tr("server.w.pf.changes.one", java.util.Map.of("list", String.valueOf(String.join("; ", lines))))
                        : I18n.tr("server.w.pf.changes.other", java.util.Map.of("n", String.valueOf(changes.length()), "list", String.valueOf(String.join("; ", lines)))));
            }
            services = runsThePanel ? org.daemoxcp.web.system.JavaUpdate.servicesWithIt()
                    : org.daemoxcp.web.system.PackageServices.servicesFor(plan);
            SystemApi.addCheck(checks, "services", I18n.tr("server.w.packagePreflight.17"), "check", services.isEmpty()
                    ? I18n.tr("server.w.packagePreflight.18")
                    : I18n.tr("server.w.pf.restart", java.util.Map.of("list", String.valueOf(String.join(", ", services)))));
        }
        JSONObject p = new JSONObject(plan.toString());
        String u = p.optString("output", "");
        if (u.length() > 6000) p.put("output", "...\n" + u.substring(u.length() - 6000));
        r.put("plan", p).put("signature", plan.optString("signature", "")).put("services", new JSONArray(services));
        // What its plan updates besides it: the page puts this step after theirs, and at its turn nothing is left of them.
        if (runsThePanel) r.put("others", new JSONArray(org.daemoxcp.web.system.JavaUpdate.others(plan, name)));

        java.util.List<String> toUnlock = SystemPackages.toList(plan.optJSONArray("unlockedPackages"));
        SystemApi.addCheck(checks, "lock", I18n.tr("server.w.packagePreflight.19"), "ok",
                toUnlock.isEmpty() ? I18n.tr("server.w.packagePreflight.20")
                : I18n.tr("server.w.pf.unlockFor", java.util.Map.of("list", String.valueOf(String.join(", ", toUnlock)))));
        return r.put("success", true).put("checks", checks).put("canProceed", !block).put("blocked", block);
    }

    /**
     * The steps of the guided upgrade of ONE protected package with its family, without ending the job: the job for
     * one package uses them, and "Update everything" runs them one family after the other in the same log
     * (UPDATES-LIKE-MAIL.md, stage 2; DaemoxCP Mail's GuidedUpdate). At the end job.status says how it went:
     * "completed", or "error" with the reason in errorMessage.
     *
     * <p>The approved plan and nothing else: computed again and started only if it is the one read (or, inside
     * "Update everything", only changes its confirmation showed); exactly what the plan unlocked is unlocked, the list
     * on disk first; the packages downloaded and the plan computed again, stopped if it grew; the same catalogue (-U);
     * the inventory compared before deciding anything, every line of the plan checked; the services that use the
     * packages tested and restarted, with a new process; the services of the whole server compared with before;
     * ALWAYS locked again, after an error too.
     */
    static void guidedSteps(org.daemoxcp.web.system.UpdateJob job, String name, String approvedSignature) {
        job.status = "running";
        final int TOTAL = 6;
        java.util.List<String> toProtectAgain = new java.util.ArrayList<>();
        java.util.Set<String> lockedBefore = SystemPackages.lockedSet();
        // The services of the whole server before anything is touched: the only way to tell one that fell from one
        // that was off before.
        java.util.Map<String, Boolean> servicesBefore = org.daemoxcp.web.system.JobSnapshot.servicesState();
        java.util.List<String> problems = new java.util.ArrayList<>();
        try {
            job.advance(1, TOTAL);
            job.write(I18n.tr("server.w.runGuidedUpgrade.1", java.util.Map.of("name", String.valueOf(name))));
            job.write("");
            job.write(I18n.tr("server.w.runGuidedUpgrade.2", java.util.Map.of("total", String.valueOf(TOTAL))));
            JSONObject pf = packagePreflight(name);
            if (!pf.optBoolean("success") || !pf.optBoolean("canProceed")) {
                JSONArray ck = pf.optJSONArray("checks");
                for (int i = 0; ck != null && i < ck.length(); i++) {
                    JSONObject c = ck.getJSONObject(i);
                    if (!"ok".equals(c.optString("level")))
                        job.write("  [" + c.optString("level").toUpperCase() + "] " + c.optString("label") + ": " + c.optString("detail"));
                }
                job.write(I18n.tr("server.w.runGuidedUpgrade.3"));
                job.status = "error";
                job.errorMessage = pf.optString("error", I18n.tr("server.w.guided.obstacle"));
                return;
            }
            JSONObject plan = pf.getJSONObject("plan");
            String panelJava = SystemPackages.changesPanelJava(plan);
            if (panelJava != null) {
                job.write("  " + panelJava);
                job.status = "error";
                job.errorMessage = panelJava;
                return;
            }
            String refused = org.daemoxcp.web.system.SignedPlans.approvedPlanMismatch(job, plan, approvedSignature);
            if (refused != null) {
                job.status = "error";
                job.errorMessage = refused;
                return;
            }
            java.util.List<String> family = new java.util.ArrayList<>();
            for (String m : SystemPackages.toList(pf.getJSONArray("requested"))) if (SystemApi.validPkg(m)) family.add(m);
            java.util.List<String> services = SystemPackages.toList(pf.getJSONArray("services"));

            job.advance(2, TOTAL);
            job.write("");
            job.write("[2/" + TOTAL + "] " + I18n.tr("server.w.mt.unlock"));
            java.util.List<String> unlocked = SystemPackages.toList(plan.getJSONArray("unlockedPackages"));
            if (unlocked.isEmpty()) {
                job.write(I18n.tr("server.w.runGuidedUpgrade.5"));
            } else {
                String notUnlocked = org.daemoxcp.web.system.PackageJobs.unlock(job::write, unlocked, toProtectAgain);
                if (notUnlocked != null) {
                    job.status = "error";
                    job.errorMessage = notUnlocked;
                    return;
                }
            }

            job.advance(3, TOTAL);
            job.write("");
            job.write(I18n.tr("server.w.runGuidedUpgrade.7", java.util.Map.of("total", String.valueOf(TOTAL))));
            org.daemoxcp.web.system.SignedPlans.Recheck grown = org.daemoxcp.web.system.SignedPlans.fetchAndRecheck(job,
                    "pkg upgrade -F -y -U \"$@\" 2>&1", family, plan,
                    () -> org.daemoxcp.web.system.PackagePlan.planFor(family, SystemPackages.lockedSet(), SystemPackages::reasonNotToUnlock));
            if (grown.stop() != null) {
                job.status = "error";
                job.errorMessage = grown.stop();
                return;
            }
            plan = grown.plan();
            // The inventory BEFORE: the only way to see a package that changes without being in the plan.
            java.util.Map<String, String> inventoryBefore = org.daemoxcp.web.system.UpgradeOutcome.versionsOnly(
                    org.daemoxcp.web.system.PackagePlan.installed());
            String[] names = family.toArray(new String[0]);
            // -U: the same catalogue the plan was computed on.
            int code = job.run("pkg upgrade -y -U \"$@\" 2>&1", 1800, null, names);
            // 4 = EX_NEEDRESTART: pkg upgraded itself. Recent versions relaunch themselves and do the rest; if this one
            // stopped there, it is relaunched once, the same way.
            if (code == 4) {
                job.write(I18n.tr("server.w.runGuidedUpgrade.8"));
                code = job.run("pkg upgrade -y -U \"$@\" 2>&1", 1800, null, names);
            }
            job.write(I18n.tr("server.w.runGuidedUpgrade.9", java.util.Map.of("code", String.valueOf(code))));
            // The comparison with the inventory RIGHT AWAY, before deciding whether to stop: a pkg that exits with an
            // error is exactly when the machine may have been left halfway.
            JSONArray outsidePlan = org.daemoxcp.web.system.SignedPlans.compareWithInventory(job, inventoryBefore, plan,
                    "Guided upgrade of " + name);
            if (code != 0) {
                job.status = "error";
                job.errorMessage = I18n.tr("server.w.runMaintenanceJob.17", java.util.Map.of("code", String.valueOf(code)))
                        + (outsidePlan.isEmpty() ? "" : " " + org.daemoxcp.web.system.SignedPlans.divergenceMessage(outsidePlan));
                return;
            }
            job.write(I18n.tr("server.w.runGuidedUpgrade.10"));
            if (org.daemoxcp.web.system.SignedPlans.planNotFollowed(job, plan)) problems.add(I18n.tr("server.w.runGuidedUpgrade.13"));
            if (!outsidePlan.isEmpty()) problems.add(org.daemoxcp.web.system.SignedPlans.divergenceMessage(outsidePlan));

            job.advance(4, TOTAL);
            job.write("");
            job.write(I18n.tr("server.w.runGuidedUpgrade.11", java.util.Map.of("total", String.valueOf(TOTAL))));
            boolean servicesProblem = false;
            if (services.isEmpty()) job.write(I18n.tr("server.w.runGuidedUpgrade.12"));
            for (String s : services)
                if (!org.daemoxcp.web.system.PackageServices.restart(s, job::write)) servicesProblem = true;

            job.advance(5, TOTAL);
            job.write("");
            job.write("[5/" + TOTAL + "] " + I18n.tr("server.w.guided.residualVuln"));
            JSONObject fixes = org.daemoxcp.web.system.PackagePlan.fixes();
            if (!fixes.optBoolean("success")) {
                job.write("  " + I18n.tr("server.w.guided.cannotReread", java.util.Map.of("err", String.valueOf(fixes.optString("error")))));
            } else {
                boolean none = true;
                for (String m : family) {
                    JSONObject v = fixes.getJSONObject("packages").optJSONObject(m);
                    if (v == null) continue;
                    none = false;
                    job.write("  " + I18n.tr("server.w.guided.stillVuln", java.util.Map.of("name", String.valueOf(m), "why", String.valueOf(v.optString("explanation")))));
                }
                if (none) job.write("  " + I18n.tr("server.w.guided.noVuln", java.util.Map.of("list", String.valueOf(String.join(", ", family)))));
            }

            job.advance(6, TOTAL);
            job.write("");
            job.write("[6/" + TOTAL + "] " + I18n.tr("server.packageJobs.servicesAfter"));
            boolean fallen = org.daemoxcp.web.system.PackageJobs.fallenServices(job, servicesBefore);
            if (servicesProblem || fallen) problems.add(I18n.tr("server.w.runGuidedUpgrade.14"));
            job.status = problems.isEmpty() ? "completed" : "error";
            job.errorMessage = String.join(" ", problems);
        } catch (Exception e) {
            job.status = "error";
            job.errorMessage = I18n.tr("server.packageJobs.unexpected", java.util.Map.of("what", e.getClass().getSimpleName()));
            job.write(I18n.tr("server.w.runMysql84UpgradeJob.37", java.util.Map.of("message", String.valueOf(e.getMessage()))));
            java.util.logging.Logger.getLogger(PackageUpgrade.class.getName())
                    .log(java.util.logging.Level.WARNING, "Guided upgrade of " + name + " stopped by an exception", e);
        } finally {
            // Locked again ALWAYS, whatever went wrong above.
            java.util.List<String> notRelocked = org.daemoxcp.web.system.PackageJobs.relock(job, toProtectAgain);
            // The sites' FTP server runs from copies of the packages' files: made again from the new ones.
            org.daemoxcp.web.system.FtpServer.afterUpdate(line -> job.write("  " + line));
            if (!notRelocked.isEmpty()) {
                job.status = "error";
                job.errorMessage = I18n.tr("server.w.runGuidedUpgrade.16");
            }
            if (!toProtectAgain.isEmpty()) {
                java.util.Set<String> missing = new java.util.TreeSet<>(lockedBefore);
                missing.removeAll(SystemPackages.lockedSet());
                if (!missing.isEmpty()) {
                    job.write("  " + I18n.tr("server.w.guided.unlockedNow", java.util.Map.of("list", String.valueOf(String.join(", ", missing)))));
                    job.status = "error";
                    job.errorMessage = I18n.tr("server.w.guided.notRelocked", java.util.Map.of("list", String.valueOf(String.join(", ", missing))));
                } else {
                    job.write(I18n.tr("server.w.runGuidedUpgrade.17"));
                }
            }
            if ("completed".equals(job.status)) {
                String v = SystemApi.out("pkg query %v \"$1\" 2>/dev/null", name);
                job.outcome = I18n.tr("server.w.guided.inService", java.util.Map.of("name", String.valueOf(name), "v", String.valueOf(v)));
                job.write("");
                job.write("=== " + job.outcome + " ===");
            }
        }
    }

    /** Whether Kafka is on this server: it is named only where it is (NotInstalledTest). */
    static boolean withKafka() {
        return org.daemoxcp.web.Main.dbManager != null && org.daemoxcp.web.Main.dbManager.isServiceInstalled("kafka");
    }
}
