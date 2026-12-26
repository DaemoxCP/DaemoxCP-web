package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The packages: their state and overview, their locks, the leftovers, and what the updates share. The steps of
 * "Update everything" are {@link PackageUpdates} (the packages nobody protects, in one plan) and {@link PackageUpgrade}
 * (one protected family); the software's versions the Home shows are {@link SystemVersions}.
 *
 * <p>Actions of {@link SystemApi}, answered from its table (CLASS-SPLIT.md, stages 3 and 4).
 */
final class SystemPackages {

    private SystemPackages() {}

    /** The action "packages_status". */
    static JSONObject actionPackagesStatus(SystemCall call) throws Exception {
        JSONObject resp;
        resp = SystemApi.packagesStatus(); return resp;
    }

    /** The action "packages_overview". */
    static JSONObject actionPackagesOverview(SystemCall call) throws Exception {
        JSONObject resp;
        resp = packagesOverview(); return resp;
    }

    /** The action "packages_lock". */
    static JSONObject actionPackagesLock(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        String only = req.optString("package", "");
        if (!only.isEmpty() && !SystemApi.validPkg(only)) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.w.packagePreflight.1"));
            return resp;
        }
        // Changing the protections while a job has removed them and must put them back
        // would corrupt its restore: this too waits its turn.
        String turn = "sys-lock-" + System.nanoTime();
        String busy = org.daemoxcp.web.system.PackageQueue.takeForLocks(turn, I18n.tr("server.w.System_API.1"));
        if (busy != null) {
            resp = new JSONObject().put("success", false).put("error", busy);
            return resp;
        }
        try { resp = packagesLock(req.optBoolean("lock", true), only); }
        finally { org.daemoxcp.web.system.PackageQueue.release(turn); }
        return resp;
    }

    /** The action "remove_leftover". */
    static JSONObject actionRemoveLeftover(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        String name = req.optString("package", "");
        if (!SystemApi.validPkg(name) || !SystemApi.isLeftover(name)) {
            resp = new JSONObject().put("success", false)
                    .put("error", I18n.tr("server.w.System_API.2", java.util.Map.of("name", String.valueOf(name))));
            return resp;
        }
        String turn = "sys-leftover-" + System.nanoTime();
        String busy = org.daemoxcp.web.system.PackageQueue.take(turn, I18n.tr("server.w.System_API.3", java.util.Map.of("name", String.valueOf(name))));
        if (busy != null) {
            resp = new JSONObject().put("success", false).put("error", busy);
            return resp;
        }
        try { resp = removeLeftover(name); }
        finally { org.daemoxcp.web.system.PackageQueue.release(turn); }
        return resp;
    }

    /** Removes a known leftover (already checked with isLeftover) and its folders. */
    private static JSONObject removeLeftover(String name) {
        StringBuilder log = new StringBuilder();
        log.append(SystemApi.out("pkg unlock -y \"$1\" 2>&1", name)).append("\n");
        log.append(SystemApi.out("pkg delete -y \"$1\" 2>&1", name)).append("\n");
        for (String[] l : SystemApi.LEFTOVERS) {
            if (!l[0].equals(name)) continue;
            for (int d = 1; d < l.length; d++) {
                SystemApi.run("rm -rf \"$1\"", l[d]);
                log.append(I18n.tr("server.w.dirRemoved", java.util.Map.of("d", String.valueOf(l[d])))).append("\n");
            }
        }
        boolean gone = !SystemApi.run("pkg info -e \"$1\"", name);
        return new JSONObject().put("success", gone).put("output", log.toString())
                .put("error", gone ? "" : I18n.tr("server.w.removeLeftover.1"));
    }

    /**
     * The single overview of the packages for the Updates page: for each one, installed
     * and catalog version, protection, vulnerabilities with the verdict on the fix,
     * and whether it can be updated from here. Read-only and without network: the catalog
     * and the vulnerability database are the ones already downloaded.
     *
     * Inside: the panel's installed packages, plus every other vulnerable or
     * protected package. The others with an update (libraries, dependencies) only counted
     * and listed separately: there are dozens and they do not ask for decisions one by one.
     */
    private static JSONObject packagesOverview() {
        JSONObject r = new JSONObject();
        java.util.Map<String, String[]> inst = org.daemoxcp.web.system.PackagePlan.installed();
        if (inst.isEmpty()) return r.put("success", false).put("error", I18n.tr("server.w.ov.noPkgDb"));
        org.daemoxcp.web.system.PackagePlan.Result ev = org.daemoxcp.web.system.PackagePlan.readUpgradable();
        java.util.Map<String, String> toUpgrade = org.daemoxcp.web.system.PackagePlan.toUpgrade(ev.output());
        // What could not be read is not "none" (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request 354): until
        // 18/12/2026 a catalog not read made every package "up to date" and the summary "0 updates", in green, next to
        // the error; vulnerabilities not read made "0 vulnerable" in green and every package "no known vulnerabilities".
        boolean catalogRead = !(ev.exitCode() != 0 && toUpgrade.isEmpty());
        if (!catalogRead)
            r.put("catalogError", I18n.tr("server.w.cmdCode", java.util.Map.of("cmd", "pkg version -U -vRL=", "c", String.valueOf(ev.exitCode())))
                    + (ev.output().isBlank() ? "" : ": " + ev.output().trim()));
        JSONObject fixes = org.daemoxcp.web.system.PackagePlan.fixes();
        JSONObject vulnerable = fixes.optBoolean("success") ? fixes.getJSONObject("packages") : new JSONObject();
        boolean vulnRead = fixes.optBoolean("success");
        if (!vulnRead) r.put("vulnError", fixes.optString("error"));

        // The panel's packages, with their role, in the order the page has always shown them.
        java.util.LinkedHashMap<String, JSONObject> stack = new java.util.LinkedHashMap<>();
        JSONArray st = SystemApi.packagesStatus().optJSONArray("packages");
        for (int i = 0; st != null && i < st.length(); i++) {
            JSONObject p = st.getJSONObject(i);
            if (p.optBoolean("installed")) stack.put(p.getString("name"), p);
        }
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>(stack.keySet());
        for (java.util.Map.Entry<String, String[]> e : inst.entrySet())
            if (vulnerable.has(e.getKey()) || "1".equals(e.getValue()[1])) names.add(e.getKey());

        JSONArray rows = new JSONArray();
        int upgradableCount = 0, vulnerableCount = 0, fixableCount = 0, lockedPackages = 0, unlockedStacks = 0;
        boolean panelRestart = false;
        for (String n : names) {
            String[] iv = inst.get(n);
            if (iv == null) continue;
            JSONObject s0 = stack.get(n);
            boolean locked = "1".equals(iv[1]);
            String available = toUpgrade.getOrDefault(n, "");
            boolean leftover = s0 != null && s0.optBoolean("leftover");
            JSONObject row = new JSONObject().put("name", n).put("installed", iv[0]).put("available", available)
                    .put("update", !available.isEmpty()).put("locked", locked).put("stack", s0 != null)
                    .put("role", s0 != null ? s0.optString("role") : "").put("leftover", leftover)
                    // The family it moves with (php84 with its extensions, the MySQL server with its client): "Update
                    // everything" makes one step of each family, with its main package (UPDATES-LIKE-MAIL.md, stage 4).
                    .put("family", PackageUpgrade.familyOf(n));
            if (s0 != null && s0.has("inUse")) row.put("inUse", s0.optString("inUse"));
            if (!catalogRead) row.put("availableUnknown", true);
            if (!vulnRead) row.put("vulnUnknown", true);
            if (locked) lockedPackages++;
            if (s0 != null && !locked && !leftover) unlockedStacks++;
            String why = "";
            if (!available.isEmpty()) {
                upgradableCount++;
                boolean bigJump = PackageUpdates.significantJump(n, iv[0], available);
                row.put("majorJump", bigJump);
                JSONObject ad = PackageUpdates.advisoryFor(n, bigJump);
                if (ad != null) {
                    row.put("advisory", ad);
                    if ("wait".equals(ad.optString("level"))) why = ad.optString("text");
                }
                // The Java the panel runs on: a step of its own, the last, with the panel stopped.
                if (isPanelJdk(n)) {
                    row.put("javaFlow", true);
                    String notNow = org.daemoxcp.web.system.JavaUpdate.notNow();
                    if (notNow != null) why = notNow;
                }
            }
            if (leftover) why = I18n.tr("server.w.ov.leftover");
            row.put("canUpdate", !available.isEmpty() && why.isEmpty()).put("whyNot", why);
            JSONObject v = vulnerable.optJSONObject(n);
            if (v != null) {
                vulnerableCount++;
                if ("fixed-by-upgrade".equals(v.optString("verdict"))) fixableCount++;
                row.put("vuln", v);
            }
            if (isPanelJdk(n)) {
                row.put("panelRuntime", true);
                // The JVM in memory against the installed one: after a JDK update the
                // panel still runs on the old one until it is restarted.
                String inUse = System.getProperty("java.version", "");
                String packageName = iv[0].replaceAll("[+_].*$", "");
                if (!inUse.isEmpty() && !packageName.isEmpty() && !packageName.equals(inUse)) {
                    panelRestart = true;
                    row.put("panelRestart", I18n.tr("server.w.ov.panelRestart", java.util.Map.of("running", inUse, "installed", iv[0])));
                }
            }
            rows.put(row);
        }
        JSONArray others = new JSONArray();
        for (java.util.Map.Entry<String, String> e : toUpgrade.entrySet()) {
            if (names.contains(e.getKey()) || !inst.containsKey(e.getKey())) continue;
            others.put(new JSONObject().put("name", e.getKey()).put("installed", inst.get(e.getKey())[0]).put("available", e.getValue()));
        }
        stepsOrder(r, rows, others, org.daemoxcp.web.system.PackageOrder.sort(inst, toUpgrade, SystemPackages::reasonNotToUnlock));
        // my.cnf's options MySQL 8.4 no longer knows (read from the file, no command): the Updates page says them in
        // its MySQL row, with the fix, since the package check that showed them is a step of "Update everything" now.
        r.put("mycnfIssues", SystemApi.mycnfRemovedIn84());
        r.put("mysql84Copies", Mysql84Backups.count(Mysql84Backups.MYSQL84_BACKUP_ROOT));
        return r.put("success", true).put("packages", rows).put("others", others)
                .put("summary", new JSONObject().put("updates", catalogRead ? upgradableCount + others.length() : JSONObject.NULL)
                        .put("vulnerable", vulnRead ? vulnerableCount : JSONObject.NULL).put("fixable", vulnRead ? fixableCount : JSONObject.NULL)
                        .put("locked", lockedPackages)
                        .put("stackUnlocked", unlockedStacks).put("panelRestart", panelRestart));
    }

    /**
     * The order "Update everything" runs the packages' steps in: {@code order}, the families with an update and "" for
     * the packages nobody protects, each after those it needs; {@code needs}, for each step the families it needs first
     * (PackageOrder). The page lists and sends the steps in this order.
     */
    private static void stepsOrder(JSONObject r, JSONArray rows, JSONArray others, org.daemoxcp.web.system.PackageOrder.Installed here) {
        final String plain = org.daemoxcp.web.system.PackageOrder.PLAIN;
        java.util.Map<String, java.util.Set<String>> members = new java.util.LinkedHashMap<>();
        members.put(plain, new java.util.LinkedHashSet<>());
        for (int i = 0; i < rows.length(); i++) {
            JSONObject p = rows.getJSONObject(i);
            if (p.optBoolean("update"))
                members.computeIfAbsent(p.optBoolean("locked") ? p.getString("family") : plain, k -> new java.util.LinkedHashSet<>()).add(p.getString("name"));
        }
        for (int i = 0; i < others.length(); i++) members.get(plain).add(others.getJSONObject(i).getString("name"));
        var dependencies = org.daemoxcp.web.system.PackageOrder.catalogue();
        java.util.Map<String, java.util.Set<String>> needs = new java.util.LinkedHashMap<>();
        JSONObject shown = new JSONObject();
        for (java.util.Map.Entry<String, java.util.Set<String>> m : members.entrySet()) {
            java.util.Set<String> first = new java.util.LinkedHashSet<>();
            for (String n : org.daemoxcp.web.system.PackageOrder.need(m.getValue(), here, dependencies).first()) first.add(PackageUpgrade.familyOf(n));
            first.remove(m.getKey());
            needs.put(m.getKey(), first);
            if (!first.isEmpty()) shown.put(m.getKey(), new JSONArray(first));
        }
        r.put("order", new JSONArray(org.daemoxcp.web.system.PackageOrder.order(new java.util.ArrayList<>(members.keySet()), needs))).put("needs", shown);
    }

    /** Remembers (or forgets) that an administrator unlocked this package on purpose. */
    static synchronized void rememberUnlock(String name, boolean unlocked) {
        if (Main.dbManager == null) return;
        java.util.Set<String> r = SystemApi.unlockedByHand();
        if (unlocked) r.add(name); else r.remove(name);
        if (r.isEmpty()) Main.dbManager.deleteSetting(SystemApi.UNLOCKED_BY_HAND);
        else Main.dbManager.saveSetting(SystemApi.UNLOCKED_BY_HAND, String.join(",", r));
    }

    private static JSONObject packagesLock(boolean lock, String only) {
        JSONObject r = new JSONObject();
        StringBuilder log = new StringBuilder();
        int done = 0;
        JSONArray st = SystemApi.packagesStatus().getJSONArray("packages");
        for (int i = 0; i < st.length(); i++) {
            JSONObject p = st.getJSONObject(i);
            String name = p.getString("name");
            if (!p.getBoolean("installed")) continue;
            if (!only.isEmpty() && !only.equals(name)) continue;
            // A leftover must not be protected: the lock would prevent its
            // removal.
            if (only.isEmpty() && lock && SystemApi.isLeftover(name)) {
                log.append("  ").append(I18n.tr("server.w.lockSkipLeftover", java.util.Map.of("name", String.valueOf(name)))).append("\n");
                continue;
            }
            if (p.getBoolean("locked") == lock) { log.append("  ").append(I18n.tr("server.w.lockAlready", java.util.Map.of("name", String.valueOf(name)))).append("\n"); continue; }
            boolean ok = lock ? SystemApi.run("pkg lock -y \"$1\"", name) : SystemApi.run("pkg unlock -y \"$1\"", name);
            log.append("  ").append(name).append(": ").append(ok ? (lock ? I18n.tr("server.w.locked") : I18n.tr("server.w.unlocked")) : I18n.tr("server.w.failedUpper")).append("\n");
            if (ok) { done++; rememberUnlock(name, !lock); }
        }
        // A package that is not the panel's (a vulnerable dependency, one protected by hand):
        // the packages table shows it with its button, so it is protected or unlocked
        // one at a time like the others, as long as it is installed.
        if (!only.isEmpty() && log.length() == 0 && SystemApi.validPkg(only)) {
            java.util.Map<String, String[]> inst = org.daemoxcp.web.system.PackagePlan.installed();
            String[] iv = inst.get(only);
            if (iv == null) return r.put("success", false).put("error", I18n.tr("server.w.packagePreflight.3", java.util.Map.of("name", only)));
            if ("1".equals(iv[1]) == lock) log.append("  ").append(I18n.tr("server.w.lockAlready", java.util.Map.of("name", only))).append("\n");
            else {
                boolean ok = lock ? SystemApi.run("pkg lock -y \"$1\"", only) : SystemApi.run("pkg unlock -y \"$1\"", only);
                log.append("  ").append(only).append(": ").append(ok ? (lock ? I18n.tr("server.w.locked") : I18n.tr("server.w.unlocked")) : I18n.tr("server.w.failedUpper")).append("\n");
                if (ok) { done++; rememberUnlock(only, !lock); }
            }
        }
        r.put("success", true).put("changed", done).put("output", log.toString());
        return r;
    }

    /**
     * Can the protection be removed from a package that pkg must change to make room for
     * the chosen one? Not if its warning says to wait: the rule that keeps it out of the
     * maintenance must apply also when it comes in as a dependency of another one.
     */
    static String reasonNotToUnlock(JSONObject locked) {
        String n = locked.optString("name"), da = locked.optString("version"), a = locked.optString("to");
        // Never with the others: it changes in its own step, with the panel stopped (JavaUpdate).
        if (isPanelJdk(n)) return I18n.tr("server.w.heldBack", java.util.Map.of("text", I18n.tr("server.java.own")));
        // If pkg does not say which version it would go to, the worst case is
        // assumed.
        JSONObject ad = PackageUpdates.advisoryFor(n, a.isEmpty() || PackageUpdates.significantJump(n, da, a));
        if (ad != null && "wait".equals(ad.optString("level")))
            return I18n.tr("server.w.heldBack", java.util.Map.of("text", String.valueOf(ad.optString("text"))));
        return null;
    }

    /**
     * Why a plan carried out while the panel runs must not start: it would change the Java under it (not protected, pkg
     * takes it along with the others). Null when it does not touch it.
     */
    static String changesPanelJava(JSONObject plan) {
        JSONArray changes = plan == null ? null : plan.optJSONArray("changes");
        for (int i = 0; changes != null && i < changes.length(); i++) {
            String n = changes.getJSONObject(i).optString("name");
            if (isPanelJdk(n)) return I18n.tr("server.java.inAnotherPlan", java.util.Map.of("name", n));
        }
        return null;
    }

    /** true if the package is the JDK this panel is running on. */
    static boolean isPanelJdk(String name) {
        if (!name.startsWith("openjdk")) return false;
        String jh = System.getProperty("java.home", "");
        return jh.contains("/" + name + "/") || jh.endsWith("/" + name);
    }

    /** Set of the packages locked now, names without version. */
    static java.util.Set<String> lockedSet() {
        java.util.Set<String> r = new java.util.TreeSet<>();
        for (String l : SystemApi.out("pkg lock -l 2>/dev/null").split("\n")) {
            String n = l.trim();
            if (n.isEmpty() || n.endsWith(":")) continue;
            n = n.replaceAll("-[0-9][^\\s]*$", "");
            if (SystemApi.validPkg(n)) r.add(n);
        }
        return r;
    }

    static java.util.List<String> toList(JSONArray a) {
        java.util.List<String> r = new java.util.ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) r.add(a.getString(i));
        return r;
    }

    /**
     * A long command whose output goes into the log as it arrives, with a real time limit:
     * a watchdog terminates it if it goes over, instead of leaving the job hanging forever.
     */
    static int runInLog(KafkaJob job, String script, int seconds, String... values) {
        // The script is fixed text, the values its positional parameters, $0 "sh" (as Shell.runShellWith,
        // MAIL-PARITY.md stage 5).
        java.util.List<String> command = new java.util.ArrayList<>(java.util.List.of("sh", "-c", script, "sh"));
        command.addAll(java.util.Arrays.asList(values));
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.pour(java.time.Duration.ofSeconds(seconds),
                command, java.util.Map.of(), l -> job.appendLog("  " + l));
        if (r.timedOut()) job.appendLog(I18n.tr("server.w.runInLog.1", java.util.Map.of("seconds", String.valueOf(seconds))));
        return r.exitCode();
    }
}
