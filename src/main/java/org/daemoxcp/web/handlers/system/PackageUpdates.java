package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.CatalogRefresh;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The packages' updates: which there are, the advice for a big jump, the locked ones held back, all applied in a
 * job.
 *
 * <p>Split out of {@link SystemPackages} (CLASS-SPLIT.md, stage 4).
 */
final class PackageUpdates {

    private PackageUpdates() {}





    /**
     * Package-specific warnings. A "major version jump" badge says WHAT happens
     * but not WHY it is risky nor what to do instead: these notes fill that gap.
     * Columns: name, level on a major jump, text.
     */
    private static final String[][] UPGRADE_ADVISORIES = {
        {"kafka", "wait",
         "server.w.updatesStatus.2"},
        {"mysql-server", "wait",
         "server.w.updatesStatus.3"},
        {"mysql-client", "wait",
         "server.w.updatesStatus.4"},
        {"php84", "wait",
         "server.w.updatesStatus.5"},
        {"nginx", "check",
         "server.w.updatesStatus.6"},
        {"openjdk", "check",
         "server.w.updatesStatus.7"},
        {"librdkafka", "check",
         "server.w.updatesStatus.8"},
    };

    /**
     * How many digits of the version delimit a breaking change, per package.
     *
     * Looking only at the first digit says "minor" for Kafka 4.2 -> 4.3, which instead
     * changes the required Debezium, and for PHP 8.4 -> 8.5, which changes package names
     * and socket.
     */
    private static final String[][] VERSION_DEPTH = {
        {"^kafka$",              "2"},
        {"^php[0-9]+.*",         "2"},
        {"^mysql[0-9]+-.*",      "2"},
    };

    /** The action "updates_status". */
    static JSONObject actionUpdatesStatus(SystemCall call) throws Exception {
        JSONObject resp;
        resp = updatesStatus(); return resp;
    }

    /** The action "update_job_status". */
    static JSONObject actionUpdateJobStatus(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        String id = req.optString("jobId", "");
        // The package jobs with their log on disk first (UpdateJob, UPDATES-LIKE-MAIL.md), then the others
        org.daemoxcp.web.system.UpdateJob u = org.daemoxcp.web.system.UpdateJob.get(id);
        if (u != null) return new JSONObject().put("success", true).put("job", u.toJson());
        KafkaJob j = SystemApi.sysJobs.get(id);
        resp = j == null ? new JSONObject().put("success", false).put("error", I18n.tr("server.w.System_API.18"))
                         : new JSONObject().put("success", true).put("job", j.toJson());
        return resp;
    }

    /** What a command wrote and how it ended. */
    record CommandResult(String output, int exitCode, boolean succeeded) { }

    /**
     * Like {@link SystemApi#out(String, String...)}, but also says <em>whether</em> the command answered.
     *
     * <p>{@code out()} returns an empty string both when there is nothing to say and
     * when the command failed, and the two become indistinguishable: an empty list
     * for a fault ends up being read as "all good". Where that difference
     * changes the verdict shown, this is used.
     */
    static CommandResult outcome(String script, String... values) {
        // At most 60 seconds, the command stopped then (F58: the output was read to its end first, and only then was the
        // time limit looked at, so a command that never ended was waited for ever).
        // The script is fixed text, the values its positional parameters (Shell.runShellWith, MAIL-PARITY.md stage 5).
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.runShellWith(java.time.Duration.ofSeconds(60), script, values);
        return new CommandResult(r.outputTrim(), r.exitCode(), r.success());
    }


    /**
     * Update status, all read-only: no package is touched.
     * `pkg upgrade -n` is a simulation, it does not change anything.
     */
    private static JSONObject updatesStatus() {
        JSONObject r = new JSONObject();
        // The catalog by CatalogRefresh: pkg itself under its half-hour limit, holding the package turn; the page waits
        // for it at most 45 s and says when what follows comes from the previous catalog.
        r.put("catalog", CatalogRefresh.refresh(CatalogRefresh.PAGE_WAIT_SECONDS).word());
        // The simulation must be read IN FULL: the "is locked" messages of the protected
        // packages take up almost a hundred lines on their own, and an early cut would fall
        // in the middle of the list of updates, making packages that do have one show as
        // "no update". The cut is made only on what is shown on screen.
        // -U: the catalog is CatalogRefresh's, refreshed above or still downloading; without it the simulation would
        // start a catalog update of its own and wait for pkg's lock.
        String dryFull = SystemApi.out("pkg upgrade -n -U 2>&1");
        String[] dryLines = dryFull.split("\n");
        StringBuilder shown = new StringBuilder();
        int skipped = 0;
        for (String l : dryLines) {
            if (l.contains("is locked and may not be modified") || l.startsWith("Checking for upgrades")) { skipped++; continue; }
            shown.append(l).append("\n");
        }
        String dry = dryFull;   // the analysis uses the full text
        r.put("dryRun", shown.toString().trim()
                + (skipped > 0 ? I18n.tr("server.w.updatesStatus.1", java.util.Map.of("skipped", String.valueOf(skipped))) : ""));
        r.put("upToDate", dry.contains("Your packages are up to date"));
        // The plan of the packages nobody protects, with its fingerprint (UPDATES-LIKE-MAIL.md, stage 4): "Update
        // everything" lists its changes in its confirmation and sends the fingerprint, and the step runs that plan only.
        JSONObject plain = plainPlan();
        JSONObject plainShown = new JSONObject(plain.toString());
        String plainOutput = plainShown.optString("output", "");
        if (plainOutput.length() > 6000) plainShown.put("output", "...\n" + plainOutput.substring(plainOutput.length() - 6000));
        r.put("plan", plainShown).put("signature", plain.optString("signature", ""));

        // Which panel packages would be touched, and which are protected by the lock.
        JSONArray affected = new JSONArray();
        JSONArray st = SystemApi.packagesStatus().getJSONArray("packages");
        for (int i = 0; i < st.length(); i++) {
            JSONObject p = st.getJSONObject(i);
            if (!p.getBoolean("installed")) continue;
            if (dry.contains(p.getString("name") + ":")) {
                affected.put(new JSONObject().put("name", p.getString("name"))
                        .put("locked", p.getBoolean("locked")));
            }
        }
        r.put("affectedPanelPackages", affected);
        // The protected ones do not appear in pkg upgrade -n: their versions must be
        // read separately.
        LockedUpdates locked = lockedUpdates();
        r.put("lockedUpdates", locked.list());
        // If the read did not answer, the empty list must NOT become a green tick.
        r.put("lockedUpdatesError", locked.error());
        r.put("mycnfIssues", SystemApi.mycnfRemovedIn84());

        // Base system: kernel and userland compared. If they differ, a restart is missing.
        String k = SystemApi.out("freebsd-version -k"), ru = SystemApi.out("freebsd-version -r"), u = SystemApi.out("freebsd-version -u");
        r.put("kernel", k).put("running", ru).put("userland", u);
        r.put("rebootPending", !k.isEmpty() && !ru.isEmpty() && !k.equals(ru));

        String audit = SystemApi.out("pkg audit -F 2>&1");
        r.put("audit", audit.length() > 4000 ? audit.substring(audit.length() - 4000) : audit);

        // Cross-check vulnerabilities <-> lock: a locked package does NOT receive the security
        // patches. Knowing this is the point: the lock protects from unexpected changes, it is
        // not a state to stay in forever.
        JSONArray vuln = new JSONArray();
        String lockedList = SystemApi.out("pkg lock -l 2>/dev/null");
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^(\\S+?)-[0-9][^\\s]* is vulnerable:").matcher(audit);
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        while (m.find()) seen.add(m.group(1));

        // Which packages have a newer version in the catalog, PROTECTED ONES INCLUDED.
        // The simulation skips the protected ones, so from there you cannot tell; pkg
        // version can.
        //
        // Before, a vulnerable and protected package always became "PROTECTED: the patch
        // will NOT be applied", even when the catalog had nothing newer: with
        // nginx 1.30.4,3 the same page said both "the lock blocks the patch" and "no
        // update in your branch", and it was not clear whether the patch existed.
        java.util.Set<String> upgradableCount = new java.util.HashSet<>();
        for (String line : SystemApi.out("pkg version -U -vRL= 2>/dev/null").split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length < 2 || !"<".equals(fields[1])) continue;
            int t = fields[0].lastIndexOf('-');
            if (t > 0) upgradableCount.add(fields[0].substring(0, t));
        }
        // "Is the patch there?" is told by the VuXML ranges next to the catalog.
        JSONObject fixes = seen.isEmpty() ? null : org.daemoxcp.web.system.PackagePlan.fixes();
        for (String name : seen) {
            boolean lk = SystemApi.isLockedIn(lockedList, name);
            boolean c = upgradableCount.contains(name);
            boolean panel = false;
            for (String[] pp : SystemApi.PANEL_PACKAGES) if (pp[0].equals(name)) panel = true;
            JSONObject v = new JSONObject().put("name", name).put("locked", lk)
                    .put("panelPackage", panel)
                    .put("updateAvailable", c)
                    .put("fixedByUpgrade", !lk && (c || dry.contains("\t" + name + ": ")));
            if (fixes != null && fixes.optBoolean("success") && fixes.getJSONObject("packages").has(name))
                v.put("fix", fixes.getJSONObject("packages").getJSONObject(name));
            vuln.put(v);
        }
        if (fixes != null && !fixes.optBoolean("success")) r.put("fixesError", fixes.optString("error"));
        r.put("vulnerable", vuln);

        r.put("success", true);
        return r;
    }

    /** true if between the two versions the digits that matter for that package change. */
    static boolean significantJump(String name, String da, String a) {
        if (da == null || a == null || da.isEmpty() || a.isEmpty()) return true;
        int digits = 1;
        for (String[] r : VERSION_DEPTH) if (name.matches(r[0])) { digits = Integer.parseInt(r[1]); break; }
        return !versionPrefix(da, digits).equals(versionPrefix(a, digits));
    }

    /** The first n numeric components of a version, e.g. ("4.3.0", 2) -> "4.3". */
    static String versionPrefix(String v, int n) {
        String[] parts = v.split("[._,+~]");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n && i < parts.length; i++) {
            if (i > 0) sb.append('.');
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    /** Warning for a package, or null if it has no specific one. */
    static JSONObject advisoryFor(String name, boolean majorJump) {
        // The panel's JDK is not updated while the panel runs: replacing its files underneath breaks ProcessBuilder
        // (jspawnhelper no longer matches the JVM in memory) and from that moment every command launched by the panel
        // fails silently, including the re-locking of the packages. It happened on 30/08/2026: 0 out of 34
        // re-protected. It has a step of its own, the last of "Update everything", with the panel stopped (JavaUpdate).
        if (SystemPackages.isPanelJdk(name)) {
            return new JSONObject().put("level", "check").put("text", I18n.tr("server.java.own"));
        }
        for (String[] a : UPGRADE_ADVISORIES) {
            boolean match = a[0].equals(name)
                    || (a[0].equals("php84") && name.startsWith("php8"))
                    || (a[0].equals("openjdk") && name.startsWith("openjdk"))
                    || (a[0].equals("mysql-server") && name.matches("mysql[0-9]+-server"))
                    || (a[0].equals("mysql-client") && name.matches("mysql[0-9]+-client"));
            if (!match) continue;
            if (!majorJump && "wait".equals(a[1])) {
                return new JSONObject().put("level", "ok")
                        .put("text", I18n.tr("server.w.advisoryFor.2"));
            }
            // Two of these speak of Kafka too: without it, what is left to say, or nothing.
            boolean kafka = PackageUpgrade.withKafka();
            if (a[0].equals("openjdk") && !kafka) continue;
            return new JSONObject().put("level", a[1]).put("text", I18n.tr(a[0].equals("mysql-server") && !kafka ? a[2] + "NoKafka" : a[2]));
        }
        if (majorJump) {
            return new JSONObject().put("level", "check")
                    .put("text", I18n.tr("server.w.advisoryFor.3"));
        }
        return null;
    }

    /**
     * The protected packages' updates and why their read did not answer (an empty string if it went well). The list
     * alone is not enough to decide what to show: empty can mean "there is nothing to update" or "I could not ask",
     * and the two things are not alike at all. Returned together: until 28/11/2026 the reason was left in a field of
     * the handler, which has one instance for every request (Routes), where two requests could read each other's.
     */
    record LockedUpdates(JSONArray list, String error) { }

    /**
     * What the step of the packages nobody protects says when pkg did not do what the plan said, true to what
     * happened (UPDATES-LIKE-MAIL.md stage 6, 21/12/2026): until then a pkg that stopped with an error before
     * installing anything was reported as "Upgrade done, but the result does not match the approved plan".
     *
     * @param code        pkg upgrade's exit code
     * @param unchanged   every package as it was before the step
     * @param notFollowed the packages of the plan not at the versions it said
     */
    static java.util.List<String> plainProblems(int code, boolean unchanged, boolean notFollowed) {
        java.util.List<String> problems = new java.util.ArrayList<>();
        if (code != 0) problems.add(I18n.tr("server.w.runMaintenanceJob.17", java.util.Map.of("code", String.valueOf(code))));
        if (code != 0 && unchanged) problems.add(I18n.tr("server.packageJobs.nothingChanged"));
        else if (notFollowed) problems.add(I18n.tr(code == 0 ? "server.w.runGuidedUpgrade.13" : "server.packageJobs.planNotFollowed"));
        return problems;
    }

    /**
     * Available versions for the LOCKED packages, for the updates' status: what would change on the PROTECTED
     * packages if we unlocked them. A different command from `pkg upgrade -n` is needed: that one skips the locked
     * ones and does not say which version they would go to. `pkg version -vRL=` instead compares installed and index
     * also for the locked ones.
     */
    static LockedUpdates lockedUpdates() {
        // With `2>/dev/null` and out() a fault became an empty string, that is an empty
        // list, that is the green tick "no update available for the protected ones".
        CommandResult ev = outcome("pkg version -vRL=");
        CommandResult el = outcome("pkg lock -l");
        if (!ev.succeeded() || !el.succeeded()) {
            CommandResult broken = !ev.succeeded() ? ev : el;
            String command = !ev.succeeded() ? "pkg version -vRL=" : "pkg lock -l";
            String error = (broken.exitCode() < 0
                    ? I18n.tr("server.w.cmdError", java.util.Map.of("cmd", String.valueOf(command)))
                    : I18n.tr("server.w.cmdCode", java.util.Map.of("cmd", String.valueOf(command), "c", String.valueOf(broken.exitCode()))))
                    + (broken.output().isEmpty() ? "" : ": " + broken.output());
            return new LockedUpdates(new JSONArray(), error);
        }
        String v = ev.output();
        String locked = el.output();
        JSONArray arr = new JSONArray();
        for (String line : v.split("\n")) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^(\\S+)-([^\\s-]+)\\s+<\\s+.*\\(.*has ([^)]+)\\)").matcher(line.trim());
            if (!m.find()) continue;
            String name = m.group(1), cur = m.group(2), avail = m.group(3);
            if (!SystemApi.isLockedIn(locked, name)) continue;
            boolean isMajor = significantJump(name, cur, avail);
            JSONObject row = new JSONObject().put("name", name).put("current", cur)
                    .put("available", avail).put("majorJump", isMajor);
            JSONObject ad = advisoryFor(name, isMajor);
            if (ad != null) row.put("advisory", ad);
            arr.put(row);
        }
        return new LockedUpdates(arr, "");
    }

    /** Nothing nobody protects is left to update: read from the plan, false when it cannot be read. */
    static boolean nothingPlain() {
        JSONObject plan = plainPlan();
        return plan.optBoolean("measured") && plan.optJSONArray("changes") != null && plan.getJSONArray("changes").isEmpty()
                && (plan.optJSONArray("pkgErrors") == null || plan.getJSONArray("pkgErrors").isEmpty());
    }

    /**
     * The plan of the packages nobody protects, with its fingerprint: the same for the read that shows it and for the
     * step that runs it, which starts only if it is still the one read.
     */
    static JSONObject plainPlan() {
        // The protected packages these depend on (PackageOrder): an older one ({@code first}) goes before, in its own step,
        // and this one does not start while there is any; the plan counts it updated, as it will be at this step's turn.
        // All of them are unlocked while this step runs: locked, pkg would install something else in their place.
        var here = org.daemoxcp.web.system.PackageOrder.installed(SystemPackages::reasonNotToUnlock);
        var need = org.daemoxcp.web.system.PackageOrder.need(here.plain(), here, org.daemoxcp.web.system.PackageOrder.catalogue());
        java.util.Set<String> unlock = new java.util.LinkedHashSet<>(need.first());
        unlock.addAll(need.unlock());
        return org.daemoxcp.web.system.PackagePlan.fullPlan(unlock, SystemPackages.lockedSet(),
                b -> I18n.tr("server.packageJobs.staysProtected")).put("first", new JSONArray(need.first()));
    }

    /**
     * The step on the packages nobody protects, without ending the job: "Update everything" runs it after the FreeBSD
     * patches (UPDATES-LIKE-MAIL.md, stage 2; DaemoxCP Mail's PackageMaintenance.updateJobSteps). pkg itself skips the
     * protected packages; they are updated each as its own step, with its family. The plan that was read runs, or
     * nothing: computed again, refused if it removes or downgrades a package, the packages downloaded and the plan
     * computed again, the same catalogue (-U), the inventory compared and every line checked, the services of the
     * whole server compared with before. At the end job.status says how it went.
     */
    static void plainSteps(org.daemoxcp.web.system.UpdateJob job, String approvedSignature) {
        job.status = "running";
        final int TOTAL = 4;
        java.util.Map<String, Boolean> servicesBefore = org.daemoxcp.web.system.JobSnapshot.servicesState();
        java.util.function.Supplier<JSONObject> planNow = PackageUpdates::plainPlan;
        java.util.List<String> toProtectAgain = new java.util.ArrayList<>();
        try {
            job.advance(1, TOTAL);
            job.write(I18n.tr("server.w.runUpdateJob.1"));
            job.write(I18n.tr("server.w.runUpdateJob.2"));
            job.write("");
            JSONObject plan = planNow.get();
            if (!plan.optBoolean("measured")) {
                job.status = "error";
                job.errorMessage = I18n.tr("server.packageJobs.planUnmeasured");
                job.write("  " + job.errorMessage);
                return;
            }
            if (!plan.getJSONArray("first").isEmpty()) {
                job.status = "error";
                job.errorMessage = I18n.tr("server.packageJobs.firstProtected", java.util.Map.of("list",
                        String.join(", ", SystemPackages.toList(plan.getJSONArray("first")))));
                job.write("  " + job.errorMessage);
                return;
            }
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
            // A plan that cannot run is not run, and the reason is said: pressing the button on an up-to-date server
            // must not launch a pkg upgrade that does nothing and calls itself a success.
            if (!plan.optBoolean("runnable")) {
                job.status = "error";
                job.errorMessage = plan.getJSONArray("changes").isEmpty()
                        ? I18n.tr("server.packageJobs.nothingToUpdate")
                        : I18n.tr("server.packageJobs.planNotRunnable", java.util.Map.of("errors",
                                String.join(" | ", SystemPackages.toList(plan.getJSONArray("pkgErrors")))));
                job.write("  " + job.errorMessage);
                return;
            }
            String destructive = org.daemoxcp.web.system.SignedPlans.destructivePlanReason(plan);
            if (destructive != null) {
                job.status = "error";
                job.errorMessage = destructive;
                job.write("  " + destructive);
                return;
            }

            job.advance(2, TOTAL);
            job.write("");
            java.util.List<String> unlocked = SystemPackages.toList(plan.optJSONArray("unlockedPackages"));
            if (!unlocked.isEmpty()) {
                job.write("  " + I18n.tr("server.w.pf.unlockedMeanwhile", java.util.Map.of("list", String.join(", ", unlocked))));
                String notUnlocked = org.daemoxcp.web.system.PackageJobs.unlock(job::write, unlocked, toProtectAgain);
                if (notUnlocked != null) {
                    job.status = "error";
                    job.errorMessage = notUnlocked;
                    return;
                }
            }
            org.daemoxcp.web.system.SignedPlans.Recheck grown = org.daemoxcp.web.system.SignedPlans.fetchAndRecheck(job,
                    "pkg upgrade -F -y -U 2>&1", java.util.List.of(), plan, planNow);
            if (grown.stop() != null) {
                job.status = "error";
                job.errorMessage = grown.stop();
                return;
            }
            plan = grown.plan();

            job.advance(3, TOTAL);
            job.write("");
            java.util.Map<String, String> inventoryBefore = org.daemoxcp.web.system.UpgradeOutcome.versionsOnly(
                    org.daemoxcp.web.system.PackagePlan.installed());
            // -U: the same catalogue the plan was computed on.
            int code = job.run("pkg upgrade -y -U 2>&1", 3600, null);
            // 4 = EX_NEEDRESTART: pkg upgraded itself; if this one stopped there, it is relaunched once, the same way.
            if (code == 4) {
                job.write(I18n.tr("server.w.runMaintenanceJob.15"));
                code = job.run("pkg upgrade -y -U 2>&1", 3600, null);
            }
            job.write("");
            job.write(I18n.tr("server.w.runMaintenanceJob.16", java.util.Map.of("code", String.valueOf(code))));
            boolean notFollowed = org.daemoxcp.web.system.SignedPlans.planNotFollowed(job, plan);
            JSONArray outsidePlan = org.daemoxcp.web.system.SignedPlans.compareWithInventory(job, inventoryBefore, plan,
                    "Update of the unprotected packages");
            // An inventory not read comes back empty: two reads that failed are not "nothing changed".
            boolean unchanged = !inventoryBefore.isEmpty() && inventoryBefore.equals(org.daemoxcp.web.system.UpgradeOutcome.versionsOnly(
                    org.daemoxcp.web.system.PackagePlan.installed()));
            java.util.List<String> problems = plainProblems(code, unchanged, notFollowed);
            if (!outsidePlan.isEmpty()) problems.add(org.daemoxcp.web.system.SignedPlans.divergenceMessage(outsidePlan));

            job.advance(4, TOTAL);
            job.write("");
            job.write(I18n.tr("server.packageJobs.servicesAfter"));
            if (org.daemoxcp.web.system.PackageJobs.fallenServices(job, servicesBefore))
                problems.add(I18n.tr("server.packageJobs.serviceFell"));
            job.status = problems.isEmpty() ? "completed" : "error";
            job.errorMessage = String.join(" ", problems);
            // The outcome, as the other steps have: "Update everything" shows it under its row, the page under the card.
            if (problems.isEmpty()) {
                JSONArray changes = plan.optJSONArray("changes");
                job.outcome = I18n.tr("server.packageJobs.plainDone", java.util.Map.of("n", String.valueOf(changes == null ? 0 : changes.length())));
                job.write("");
                job.write("=== " + job.outcome + " ===");
            }
        } catch (Exception e) {
            job.status = "error";
            job.errorMessage = I18n.tr("server.packageJobs.unexpected", java.util.Map.of("what", e.getClass().getSimpleName()));
            job.write(I18n.tr("server.w.runMysql84UpgradeJob.37", java.util.Map.of("message", String.valueOf(e.getMessage()))));
            java.util.logging.Logger.getLogger(PackageUpdates.class.getName())
                    .log(java.util.logging.Level.WARNING, "Update of the unprotected packages stopped by an exception", e);
        } finally {
            // Locked again ALWAYS, whatever went wrong above.
            java.util.List<String> notRelocked = org.daemoxcp.web.system.PackageJobs.relock(job, toProtectAgain);
            // The sites' FTP server runs from copies of the packages' files: made again from the new ones.
            org.daemoxcp.web.system.FtpServer.afterUpdate(line -> job.write("  " + line));
            if (!notRelocked.isEmpty()) {
                job.status = "error";
                job.errorMessage = I18n.tr("server.w.guided.notRelocked", java.util.Map.of("list", String.join(", ", notRelocked)));
            }
        }
    }

}
