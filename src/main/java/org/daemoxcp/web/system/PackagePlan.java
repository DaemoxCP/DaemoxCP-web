package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The EXACT plan of a package upgrade, and whether a vulnerability really has a
 * fixed version.
 *
 * Two questions that the panel answered only halfway.
 *
 * 1. "If I upgrade X, what changes?" The preflight read "X 1.2 -> 1.3" from the catalog and
 *    nothing more. But pkg, to upgrade X, can upgrade dependencies, install new ones, reinstall
 *    them or remove them: the line of X is one of the lines of a plan that nobody showed. And for
 *    a LOCKED package the plan could not even be asked for, because pkg upgrade -n skips
 *    locked packages.
 *
 *    Here the plan is asked of pkg on a COPY of its database, in which the same locks that
 *    the real upgrade will remove are removed. The answer is the one that pkg would really
 *    give: every package, from which version to which, and whether the version it arrives at is
 *    still vulnerable. The real database is not touched.
 *
 * 2. "Is the patch there or not?" pkg audit says "vulnerable" and nothing more. But VuXML, the
 *    database it reads, says for every problem WHICH versions are vulnerable (for example
 *    "< 1.30.5,3"), that is from which version on the problem is fixed. Put next to the version
 *    that the catalog offers, it becomes an exact answer: it is fixed by upgrading; or the fix
 *    exists but your branch does not have it yet; or a fixed version does not exist.
 *
 * The formats read here are those of the pkg source (src/utils.c, src/audit.c,
 * src/version.c), not remembered ones: a line misread here means promising
 * an upgrade different from the one that will happen.
 */
public final class PackagePlan {
    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(PackagePlan.class.getName());


    private PackagePlan() {}

    // ===================== commands =====================

    /** What a command wrote and how it ended; -1 if it did not start or did not finish in time. */
    public record Result(String output, int exitCode) {
        public boolean succeeded() { return exitCode == 0; }
    }

    /** The tests answer {@link #run}'s scripts here, and no pkg runs for real; null in the panel. */
    interface Scripts { org.daemoxcp.web.util.Shell.Result answer(java.time.Duration limit, String script, String... values); }
    static volatile Scripts answers;

    /**
     * A command with a time limit that really holds. The output is read in another thread:
     * reading it before waiting, as other places in the panel do, a process that does not
     * close stdout keeps the reading stuck beyond any limit.
     *
     * The inherited PATH stays in front and the standard directories are appended at the end:
     * started by rc.d the panel may have a short one, and then pkg "would not exist".
     */
    public static Result run(String script, int seconds, String... values) {
        // The script is fixed text, the values its positional parameters (Shell.runShellWith, MAIL-PARITY.md stage 5).
        Scripts test = answers;
        org.daemoxcp.web.util.Shell.Result r = test != null ? test.answer(java.time.Duration.ofSeconds(seconds), script, values)
                : org.daemoxcp.web.util.Shell.runShellWith(java.time.Duration.ofSeconds(seconds), script, values);
        if (r.timedOut())
            return new Result(I18n.tr("server.packagePlan.run.1", java.util.Map.of("partial", r.output(), "seconds", String.valueOf(seconds))), -1);
        return new Result(r.output(), r.exitCode() < 0 ? -1 : r.exitCode());
    }

    // ===================== reading the pkg plan =====================

    /** The headings that pkg prints for each type of change, and the name we use here. */
    private static final String[][] SECTIONS = {
        {"Installed packages to be UPGRADED:",    "upgrade"},
        {"Installed packages to be DOWNGRADED:",  "downgrade"},
        {"New packages to be INSTALLED:",         "install"},
        {"Installed packages to be REINSTALLED:", "reinstall"},
        {"Installed packages to be REMOVED:",     "remove"},
        {"Installed packages LOCKED:",            "locked"},
        {"New packages to be FETCHED:",           "fetch"},
        {"New groups to be UPGRADED:",            "group"},
        {"New groups to be INSTALLED:",           "group"},
    };

    /** The totals that pkg writes at the bottom of the plan: the parser's cross-check. */
    private static final String[][] TOTALS = {
        {"Number of packages to be upgraded: ",    "upgrade"},
        {"Number of packages to be downgraded: ",  "downgrade"},
        {"Number of packages to be installed: ",   "install"},
        {"Number of packages to be reinstalled: ", "reinstall"},
        {"Number of packages to be removed: ",     "remove"},
        {"Number of packages to be fetched: ",     "fetch"},
    };

    private static final String VULNERABLE_MARK = " (vulnerable!)";

    private static final Pattern DA_A = Pattern.compile("^(\\S+): (\\S+) -> (\\S+)(?: \\[([^\\]]+)\\])?$");
    // pkg 2.9 writes the reason of a new package that others need, after its repository (src/utils.c, display_summary_item):
    // "sqlite-icu: 3.55.0,1 [FreeBSD-ports] (required by php84-sqlite3)". Until 22/12/2026 the line could not be read, so
    // with pkg 2.9 every plan that installs a new package was refused.
    private static final Pattern REPO_VERSION_NAME = Pattern.compile("^(\\S+): (\\S+)(?: \\[([^\\]]+)\\])?(?: \\((.*)\\))?$");
    private static final Pattern REINSTALL = Pattern.compile("^(\\S+)-([^\\s-]+)(?: \\[([^\\]]+)\\])?(?: \\((.*)\\))?$");
    private static final Pattern REMOVE = Pattern.compile("^(\\S+): (\\S+)(?: \\((.*)\\))?$");
    private static final Pattern LOCKED_IN_PLAN = Pattern.compile(
            "^Package (\\S+)-([^\\s-]+) is locked and may not be (\\S+)(?: to version (\\S+))?");
    private static final Pattern LOCKED_EVENT = Pattern.compile("^(\\S+)-([^\\s-]+) is locked and may not be modified$");

    /**
     * The plan as {@code pkg upgrade -n} prints it, read section by section.
     *
     * Pure function: it receives the text, launches nothing, so it can be tested with real outputs.
     * If a line inside a section cannot be read, or the counts do not match the totals that pkg
     * prints by itself, the plan comes out with "measured" false: a plan read halfway and presented
     * as complete is worse than no plan.
     */
    static JSONObject readPlan(String output) {
        JSONArray changes = new JSONArray(), lockedPackages = new JSONArray();
        JSONArray errors = new JSONArray(), warnings = new JSONArray(), unreadableLines = new JSONArray();
        Map<String, Integer> counted = new HashMap<>(), declared = new HashMap<>();
        Set<String> alreadyLocked = new LinkedHashSet<>();
        boolean updated = false, hasConflicts = false;
        String section = null;

        for (String raw : (output == null ? "" : output).split("\n")) {
            String line = raw.replace("\r", "");
            String t = line.trim();

            String newVersion = null;
            for (String[] s : SECTIONS) if (t.equals(s[0])) newVersion = s[1];
            if (newVersion != null) { section = newVersion; continue; }

            if (section != null && line.startsWith("\t") && !t.isEmpty()) {
                if (!readEntry(section, t, changes, lockedPackages, alreadyLocked)) unreadableLines.put(t);
                else if (!"locked".equals(section) && !"group".equals(section))
                    counted.merge(section, 1, Integer::sum);
                continue;
            }
            section = null;   // an empty or non-indented line closes the section
            if (t.isEmpty()) continue;

            Matcher ev = LOCKED_EVENT.matcher(t);
            if (ev.find()) {
                if (alreadyLocked.add(ev.group(1)))
                    lockedPackages.put(new JSONObject().put("name", ev.group(1)).put("version", ev.group(2))
                            .put("operation", "modified").put("to", ""));
                continue;
            }
            boolean total = false;
            for (String[] tt : TOTALS) {
                if (t.startsWith(tt[0])) {
                    try { declared.put(tt[1], Integer.parseInt(t.substring(tt[0].length()).trim())); }
                    catch (NumberFormatException e) { unreadableLines.put(t); }
                    total = true;
                }
            }
            if (total) continue;
            if (t.equals("Your packages are up to date.")) { updated = true; continue; }
            if (t.startsWith("Conflicts with the existing packages")) { hasConflicts = true; continue; }
            if (t.startsWith("pkg:")) {
                if (t.toLowerCase().contains("warning")) warnings.put(t); else errors.put(t);
            }
            // The rest (sizes, "Checking for upgrades", "Updating ... repository catalogue")
            // does not change the plan.
        }

        JSONObject r = new JSONObject().put("changes", changes).put("lockedPackages", lockedPackages)
                .put("pkgErrors", errors).put("pkgWarnings", warnings)
                .put("nothingToDo", updated || (changes.isEmpty() && lockedPackages.isEmpty() && errors.isEmpty()))
                .put("hasConflicts", hasConflicts);

        if (unreadableLines.length() > 0)
            return r.put("measured", false).put("unreadable", unreadableLines)
                    .put("error", I18n.tr("server.packagePlan.readPlan.1", java.util.Map.of("length", String.valueOf(unreadableLines.length()), "p", String.valueOf(unreadableLines.getString(0)))));
        // pkg prints a total for each type that appears: the two counts must match, in
        // both directions. A type counted without a total is a total I have not read.
        Set<String> kinds = new LinkedHashSet<>(counted.keySet());
        kinds.addAll(declared.keySet());
        for (String kind : kinds) {
            int a = counted.getOrDefault(kind, 0), b = declared.getOrDefault(kind, -1);
            if (a != b)
                return r.put("measured", false)
                        .put("error", I18n.tr("server.packagePlan.countMismatch", java.util.Map.of("b", String.valueOf(b < 0 ? I18n.tr("server.packagePlan.noTotal") : String.valueOf(b)), "kind", String.valueOf(kind), "a", String.valueOf(a))));
        }
        return r.put("measured", true);
    }

    /** An indented line of a section. false if it does not have the shape the section expects. */
    private static boolean readEntry(String section, String t, JSONArray changes, JSONArray lockedPackages, Set<String> alreadyLocked) {
        boolean vulnerable = t.endsWith(VULNERABLE_MARK);
        String s = vulnerable ? t.substring(0, t.length() - VULNERABLE_MARK.length()) : t;
        Matcher m;
        switch (section) {
            case "upgrade", "downgrade" -> {
                m = DA_A.matcher(s);
                if (!m.find()) return false;
                changes.put(entry(section, m.group(1), m.group(2), m.group(3), "", m.group(4), vulnerable));
            }
            case "install" -> {
                m = REPO_VERSION_NAME.matcher(s);
                if (!m.find()) return false;
                changes.put(entry(section, m.group(1), "", m.group(2), m.group(4), m.group(3), vulnerable));
            }
            case "reinstall" -> {
                m = REINSTALL.matcher(s);
                if (!m.find()) return false;
                changes.put(entry(section, m.group(1), m.group(2), m.group(2), m.group(4), m.group(3), vulnerable));
            }
            case "remove" -> {
                m = REMOVE.matcher(s);
                if (!m.find()) return false;
                changes.put(entry(section, m.group(1), m.group(2), "", m.group(3), null, false));
            }
            case "locked" -> {
                m = LOCKED_IN_PLAN.matcher(s);
                if (!m.find()) return false;
                if (alreadyLocked.add(m.group(1)))
                    lockedPackages.put(new JSONObject().put("name", m.group(1)).put("version", m.group(2))
                            .put("operation", m.group(3)).put("to", m.group(4) == null ? "" : m.group(4)));
            }
            case "fetch", "group" -> { /* they do not change installed packages */ }
            default -> { return false; }
        }
        return true;
    }

    private static JSONObject entry(String kind, String name, String da, String a, String reason,
                                   String repo, boolean vulnerable) {
        return new JSONObject().put("type", kind).put("name", name).put("from", da).put("to", a)
                .put("reason", reason == null ? "" : reason).put("repo", repo == null ? "" : repo)
                .put("stillVulnerable", vulnerable);
    }

    /**
     * The fingerprint of a plan: what was approved and what is executed must match.
     *
     * Inside are the locks to remove and every change with its versions, in a fixed
     * order. Between reading the plan and the click a catalog update can happen: with
     * the fingerprint, the panel notices and stops instead of executing a plan different from
     * the one that was read.
     */
    static String signature(JSONObject plan) {
        List<String> lines = new ArrayList<>();
        JSONArray sb = plan.optJSONArray("unlockedPackages");
        for (int i = 0; sb != null && i < sb.length(); i++) lines.add("unlock " + sb.getString(i));
        JSONArray c = plan.optJSONArray("changes");
        for (int i = 0; c != null && i < c.length(); i++) {
            JSONObject x = c.getJSONObject(i);
            lines.add(x.optString("type") + " " + x.optString("name") + " " + x.optString("from") + " " + x.optString("to"));
        }
        java.util.Collections.sort(lines);
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h).substring(0, 16);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** The version the plan installs for that package, or "" if the plan does not change it or was not read. */
    public static String plannedVersion(JSONObject plan, String name) {
        JSONArray changes = plan == null ? null : plan.optJSONArray("changes");
        for (int k = 0; changes != null && k < changes.length(); k++) {
            JSONObject c = changes.optJSONObject(k);
            if (c != null && name.equals(c.optString("name"))) return c.optString("to", "");
        }
        return "";
    }

    /**
     * The fingerprint of the changes only, without the locks to remove: two plans computed under different conditions
     * (the approved one, with the package still locked, and the one computed again after the real unlock) differ in
     * their full fingerprint for that reason alone; this one answers "would pkg do the same things?".
     */
    public static String changesSignature(JSONObject plan) {
        List<String> lines = new ArrayList<>();
        JSONArray c = plan == null ? null : plan.optJSONArray("changes");
        for (int i = 0; c != null && i < c.length(); i++) {
            JSONObject x = c.optJSONObject(i);
            if (x == null) continue;
            lines.add(x.optString("type") + " " + x.optString("name") + " " + x.optString("from") + " " + x.optString("to"));
        }
        java.util.Collections.sort(lines);
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h).substring(0, 16);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** The plan's changes in readable lines, sorted: to show two plans side by side, and in a job's log. */
    public static List<String> changesInLines(JSONObject plan) {
        List<String> lines = new ArrayList<>();
        JSONArray c = plan == null ? null : plan.optJSONArray("changes");
        for (int i = 0; c != null && i < c.length(); i++) {
            JSONObject x = c.optJSONObject(i);
            if (x == null) continue;
            String to = x.optString("to");
            lines.add(kindName(x.optString("type")) + " " + x.optString("name")
                    + (x.optString("from").isEmpty() ? "" : " " + x.optString("from"))
                    + (to.isEmpty() || to.equals(x.optString("from")) ? "" : " -> " + to));
        }
        java.util.Collections.sort(lines);
        return lines;
    }

    // ===================== asking pkg for the plan =====================

    /** The type of change ({@code "upgrade"}, {@code "remove"}...) told in the reader's language. */
    public static String kindName(String kind) {
        return switch (kind == null ? "" : kind) {
            case "upgrade" -> I18n.tr("sysPage.opUpgrade");
            case "install" -> I18n.tr("sysPage.opInstall");
            case "reinstall" -> I18n.tr("sysPage.opReinstall");
            case "remove" -> I18n.tr("sysPage.opRemove");
            case "downgrade" -> I18n.tr("sysPage.opDowngrade");
            default -> String.valueOf(kind);
        };
    }

    /** Only plausible package names: they end up in a command line. */
    static boolean validName(String n) {
        return org.daemoxcp.web.security.SafeNames.packageName(n);
    }

    private static String sh(String script, int seconds, String... values) {
        return run(script, seconds, values).output().trim();
    }

    /** The directory of the pkg database: it is asked of pkg instead of assumed. */
    static String dbFolder() {
        String d = sh("pkg config PKG_DBDIR 2>/dev/null", 30);
        return d.matches("/[A-Za-z0-9._/-]{1,200}") ? d : "/var/db/pkg";
    }

    /** The copies of pkg's database a simulation unlocks packages in: where, their name before Java's own number, their age. */
    private static final java.nio.file.Path COPIES = java.nio.file.Path.of("/var/tmp");
    private static final String COPY = "daemoxcp-simulation.";
    /** mktemp's letters too: what a simulation of a panel before 1.0.6 left. */
    static final Pattern COPY_NAMES = Pattern.compile("daemoxcp-simulation\\.[A-Za-z0-9]{1,20}");
    static final java.time.Duration COPY_AGE = java.time.Duration.ofHours(6);

    /**
     * What {@code pkg upgrade} would do on 'packages' (all, if the list is empty) after
     * removing the lock from 'toUnlock'.
     *
     * If there is nothing to unlock, the simulation runs on the real database: {@code -n} writes
     * nothing. If there is, it runs on a full copy of the pkg directory (catalog
     * included), made in /var/tmp and deleted right after: it is the only way to know what
     * pkg would do on a locked package without really removing its lock.
     *
     * {@code -U}: the catalog is not downloaded again, the one that is there is used. The panel
     * updates it before showing the state; here what counts is that the simulation and the
     * execution use the SAME one.
     */
    public static JSONObject simulate(List<String> toUnlock, List<String> packages) {
        for (String n : toUnlock) if (!validName(n)) return failure(I18n.tr("server.packagePlan.simulate.1", java.util.Map.of("n", String.valueOf(n))));
        for (String n : packages) if (!validName(n)) return failure(I18n.tr("server.packagePlan.simulate.1", java.util.Map.of("n", String.valueOf(n))));
        String list = packages.isEmpty() ? "" : " " + String.join(" ", packages);
        String copy = null;
        try {
            if (!toUnlock.isEmpty()) {
                // Before the free space is measured: a copy that an interrupted simulation left, hundreds of megabytes,
                // goes away here. A simulation lasts minutes, hours never: a younger one may be another job's.
                try {
                    AtomicReplace.removeLeftoverFolders(COPIES, COPY_NAMES, java.time.Instant.now().minus(COPY_AGE).plus(AtomicReplace.LEFTOVER_AGE));
                    copy = java.nio.file.Files.createTempDirectory(COPIES, COPY).toString();
                } catch (java.io.IOException e) {
                    return failure(I18n.tr("server.packagePlan.simulate.4", java.util.Map.of("reason", e.getClass().getSimpleName())));
                }
                String db = dbFolder();
                long kb = number(sh("du -sk \"$1\" 2>/dev/null | cut -f1", 120, db));
                long free = number(sh("df -k /var/tmp 2>/dev/null | tail -1 | awk '{print $4}'", 30));
                if (kb <= 0) return failure(I18n.tr("server.packagePlan.simulate.2", java.util.Map.of("db", String.valueOf(db))));
                if (free < kb * 2)
                    return failure(I18n.tr("server.packagePlan.simulate.3", java.util.Map.of("p", String.valueOf((kb / 1024)), "p2", String.valueOf((free / 1024)))));
                // The copy's own date after it: -p gives the folder pkg's, days old, and the next simulation would take it for a leftover.
                Result cp = run("cp -Rp \"$1\"/. \"$2\"/ 2>&1; e=$?; touch \"$2\"; exit $e", 600, db, copy);
                if (!cp.succeeded()) return failure(I18n.tr("server.packagePlan.simulate.5", java.util.Map.of("p", String.valueOf(cp.output().trim()))));
                for (String n : toUnlock) {
                    Result u = run("pkg -o PKG_DBDIR=\"$1\" unlock -y \"$2\" 2>&1", 60, copy, n);
                    if (!u.succeeded()) return failure(I18n.tr("server.packagePlan.simulate.6", java.util.Map.of("n", String.valueOf(n), "p", String.valueOf(u.output().trim()))));
                }
            }
            // On the copy when there were locks to take off there, on the real database otherwise; the packages as
            // values.
            List<String> values = new java.util.ArrayList<>();
            if (copy != null) values.add(copy);
            values.addAll(packages);
            String[] words = values.toArray(new String[0]);
            Result r = copy != null ? run("d=$1; shift; pkg -o PKG_DBDIR=\"$d\" upgrade -n -U \"$@\" 2>&1", 600, words)
                    : run("pkg upgrade -n -U \"$@\" 2>&1", 600, words);
            JSONObject plan = readPlan(r.output());
            return plan.put("success", true).put("exitCode", r.exitCode()).put("output", r.output().trim())
                    .put("onBackup", copy != null)
                    .put("command", "pkg upgrade -n -U" + list);
        } finally {
            // The copy always goes away, whatever happened: the path is the one made above.
            if (copy != null) run("rm -rf \"$1\"", 300, copy);
        }
    }

    /**
     * The plan to upgrade 'packages' removing only the necessary locks.
     *
     * It starts by unlocking, in the copy, the requested packages that are locked. If pkg finds
     * other locked packages on its way (a dependency that must change too),
     * it names them: they are added to the list and the count is redone, but only if the caller's
     * rule allows unlocking them. The ones that cannot be unlocked remain as a blocker, with
     * their name and the reason: it is exactly what you need to know before pressing.
     *
     * @param lockedPackages    the packages locked now
     * @param reasonNotToUnlock receives the locked package that pkg named (name, version
     *                          and, if pkg says it, the version it would go to); returns null if
     *                          it can be unlocked, otherwise the reason why
     */
    public static JSONObject planFor(List<String> packages, Set<String> lockedPackages,
                                      Function<JSONObject, String> reasonNotToUnlock) {
        return planFor(packages, Set.of(), lockedPackages, reasonNotToUnlock);
    }

    /** The same, with {@code alsoUnlock} unlocked too: locked packages the new versions use, not asked to change (PackageOrder). */
    public static JSONObject planFor(List<String> packages, Set<String> alsoUnlock, Set<String> lockedPackages,
                                      Function<JSONObject, String> reasonNotToUnlock) {
        LinkedHashSet<String> unlock = new LinkedHashSet<>();
        for (String p : alsoUnlock) if (lockedPackages.contains(p)) unlock.add(p);
        for (String p : packages) if (lockedPackages.contains(p)) unlock.add(p);
        return planWith(packages, unlock, lockedPackages, reasonNotToUnlock, true);
    }

    /**
     * The plan of everything pkg would upgrade, with 'toUnlock' unlocked: the step of the packages nobody protects
     * (PackageUpdates.plainPlan), where it was the full maintenance's until UPDATES-LIKE-MAIL.md stage 5c. Here a locked package that pkg names and that cannot be unlocked is not a
     * blocker: it is one of those held back on purpose, pkg skips it and upgrades the rest. It
     * stays in the plan, with its reason, so that whoever reads knows what will NOT be upgraded.
     */
    public static JSONObject fullPlan(Set<String> toUnlock, Set<String> lockedPackages,
                                         Function<JSONObject, String> reasonNotToUnlock) {
        return planWith(List.of(), new LinkedHashSet<>(toUnlock), lockedPackages, reasonNotToUnlock, false);
    }

    private static JSONObject planWith(List<String> packages, LinkedHashSet<String> unlock, Set<String> lockedPackages,
                                       Function<JSONObject, String> reasonNotToUnlock, boolean blockersBlock) {
        JSONObject plan = null;
        JSONArray blockers = new JSONArray();
        for (int round = 0; round < 6; round++) {
            plan = simulate(new ArrayList<>(unlock), packages);
            if (!plan.optBoolean("success") || !plan.optBoolean("measured")) break;
            blockers = new JSONArray();
            boolean added = false;
            JSONArray bl = plan.getJSONArray("lockedPackages");
            for (int i = 0; i < bl.length(); i++) {
                JSONObject block = bl.getJSONObject(i);
                String n = block.getString("name");
                if (unlock.contains(n)) continue;
                String no = !lockedPackages.contains(n)
                        ? I18n.tr("server.packagePlan.planWith.1")
                        : reasonNotToUnlock.apply(block);
                if (no != null) { blockers.put(new JSONObject().put("name", n).put("reason", no)); continue; }
                unlock.add(n);
                added = true;
            }
            if (!added) break;
        }
        plan.put("unlockedPackages", new JSONArray(new ArrayList<>(unlock))).put("blockers", blockers);

        // The requested packages that the plan does NOT change: pkg would leave them where they are.
        JSONArray stopped = new JSONArray();
        JSONArray changes = plan.optJSONArray("changes");
        for (String p : packages) {
            boolean change = false;
            for (int i = 0; changes != null && i < changes.length(); i++)
                if (p.equals(changes.getJSONObject(i).optString("name"))) change = true;
            if (!change) stopped.put(p);
        }
        plan.put("unchangedPackages", stopped);

        // pkg upgrades itself first. In a real upgrade, if the catalog has a more recent pkg,
        // pkg installs that one, restarts itself and then does the rest; with -n it skips this
        // step, so the simulation does not show it. An "exact" plan that keeps quiet about a package
        // that will change is not exact: it is added at the top, goes into the fingerprint and is
        // verified.
        JSONObject before = plan.optBoolean("measured") ? pkgToUpgrade() : null;
        if (before != null && changes != null) {
            boolean already = false;
            for (int i = 0; i < changes.length(); i++) if ("pkg".equals(changes.getJSONObject(i).optString("name"))) already = true;
            if (!already) {
                JSONArray withPkg = new JSONArray().put(entry("upgrade", "pkg", before.getString("from"), before.getString("to"),
                        I18n.tr("server.packagePlan.planWith.2"), "", false));
                for (int i = 0; i < changes.length(); i++) withPkg.put(changes.get(i));
                plan.put("changes", withPkg);
                changes = withPkg;
            }
        }

        boolean runnable = plan.optBoolean("success") && plan.optBoolean("measured")
                && (!blockersBlock || (blockers.isEmpty() && plan.optJSONArray("lockedPackages") != null
                                             && plan.getJSONArray("lockedPackages").length() == 0))
                && plan.getJSONArray("pkgErrors").length() == 0 && !plan.optBoolean("hasConflicts")
                && changes != null && changes.length() > 0
                // If none of the requested packages changes, there is nothing to execute: not even
                // if the plan contains pkg that would upgrade itself.
                && (packages.isEmpty() || stopped.length() < packages.size());
        return plan.put("runnable", runnable).put("signature", plan.optBoolean("measured") ? signature(plan) : "");
    }

    /** The installed pkg and the catalog's one, if the catalog has a more recent one; otherwise null. */
    static JSONObject pkgToUpgrade() {
        String da = sh("pkg query %v pkg 2>/dev/null", 30), a = "";
        for (String line : sh("pkg rquery -U %v pkg 2>/dev/null", 60).split("\n"))
            if (validVersion(line.trim())) { a = line.trim(); break; }
        if (!validVersion(da) || !validVersion(a)) return null;
        try {
            return pkgComparison().compare(a, da) > 0 ? new JSONObject().put("from", da).put("to", a) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * After the real upgrade: is every package of the plan where the plan said?
     * One line per change, with what was expected and what is there.
     */
    public static JSONArray verifyOutcome(JSONObject plan) {
        JSONArray outcome = new JSONArray();
        JSONArray c = plan.optJSONArray("changes");
        for (int i = 0; c != null && i < c.length(); i++) {
            JSONObject x = c.getJSONObject(i);
            String name = x.optString("name");
            if (!validName(name)) continue;
            String current = sh("pkg query %v \"$1\" 2>/dev/null", 30, name);
            String expected = "remove".equals(x.optString("type")) ? "" : x.optString("to");
            outcome.put(new JSONObject().put("name", name).put("type", x.optString("type"))
                    .put("expected", expected.isEmpty() ? I18n.tr("server.packagePlan.removed") : expected)
                    .put("found", current.isEmpty() ? I18n.tr("server.packagePlan.verifyOutcome.1") : current)
                    .put("ok", expected.equals(current)));
        }
        return outcome;
    }

    // ===================== is there a fix? =====================

    /** Comparison of two versions, with the rules of pkg. Negative, zero or positive. */
    public interface VersionComparator { int compare(String a, String b); }

    /** Only plausible versions: they end up in a command line. */
    static boolean validVersion(String v) {
        return v != null && v.matches("[A-Za-z0-9._,+~]{1,64}");
    }

    /**
     * The comparison is done by pkg itself ({@code pkg version -t}), not by a copy of its rules:
     * epoch after the comma, port revision after the underscore, "p", "a", "b", "rc".
     * Rewriting them here would mean getting them wrong in the case that matters. The answers are
     * remembered: the same comparison is not asked twice.
     */
    public static VersionComparator pkgComparison() {
        Map<String, Integer> already = new HashMap<>();
        return (a, b) -> {
            if (!validVersion(a) || !validVersion(b))
                throw new IllegalArgumentException("versions not comparable: " + a + " / " + b);
            return already.computeIfAbsent(a + " " + b, k -> {
                String o = sh("pkg version -t \"$1\" \"$2\"", 15, a, b);
                return switch (o) {
                    case "<" -> -1;
                    case "=" -> 0;
                    case ">" -> 1;
                    default -> throw new IllegalStateException("pkg version -t answered \"" + o + "\"");
                };
            });
        };
    }

    /** One end of a VuXML range, as pkg writes it: operator and version. */
    record Bound(String op, String version) {}

    private static final Pattern BOUND = Pattern.compile("^(<=|>=|<|>|=)\\s*(\\S+)$");

    /** "&gt;= 1.25.0 : &lt; 1.30.5,3" becomes two ends; "&lt; 1.30.5,3" only one. */
    static List<Bound> bounds(String range) {
        List<Bound> r = new ArrayList<>();
        for (String part : range.split(":")) {
            Matcher m = BOUND.matcher(part.trim());
            if (m.find()) r.add(new Bound(m.group(1), m.group(2)));
        }
        return r;
    }

    static boolean inRange(String v, List<Bound> es, VersionComparator c) {
        if (es.isEmpty()) return false;
        for (Bound e : es) {
            int x = c.compare(v, e.version());
            boolean ok = switch (e.op()) {
                case "<" -> x < 0;
                case "<=" -> x <= 0;
                case ">" -> x > 0;
                case ">=" -> x >= 0;
                case "=" -> x == 0;
                default -> false;
            };
            if (!ok) return false;
        }
        return true;
    }

    private static boolean inAnyRange(String v, JSONArray ranges, VersionComparator c) {
        for (int i = 0; ranges != null && i < ranges.length(); i++)
            if (inRange(v, bounds(ranges.getString(i)), c)) return true;
        return false;
    }

    /**
     * {@code pkg audit -Rjson} reduced to what is needed: for each package the version and the
     * problems, each with the ranges of vulnerable versions.
     *
     * Watch the form of the option: it is {@code -Rjson}, attached. With {@code -R json}
     * pkg takes "json" for the name of a package and produces another format.
     */
    static JSONObject readAudit(String json) {
        JSONObject out = new JSONObject();
        int g = json == null ? -1 : json.indexOf('{');
        if (g < 0) return out;
        JSONObject top = new JSONObject(json.substring(g));
        JSONObject pk = top.optJSONObject("packages");
        if (pk == null) return out;
        for (String name : pk.keySet()) {
            JSONObject p = pk.getJSONObject(name);
            JSONArray issues = new JSONArray();
            JSONArray is = p.optJSONArray("issues");
            for (int i = 0; is != null && i < is.length(); i++) {
                JSONObject x = is.getJSONObject(i);
                issues.put(new JSONObject()
                        .put("ranges", x.optJSONArray("Affected versions") == null ? new JSONArray()
                                : x.getJSONArray("Affected versions"))
                        .put("description", x.optString("description", ""))
                        .put("cve", x.optJSONArray("cve") == null ? new JSONArray() : x.getJSONArray("cve"))
                        .put("url", x.optString("url", "")));
            }
            out.put(name, new JSONObject().put("version", p.optString("version", "")).put("issues", issues));
        }
        return out;
    }

    /**
     * The answer to "is the fix there?" for a package: the installed version, the one that
     * the catalog offers, and the VuXML ranges of every problem.
     *
     * Verdicts, from the best to the worst:
     *  - `fixed-by-upgrade`: the catalog has a more recent version that VuXML does not
     *    consider vulnerable for any of the problems;
     *  - `upgrade-not-enough`: the catalog has a more recent version, but for at least one
     *    problem it is still vulnerable;
     *  - `fix-outside-branch`: the catalog does not go further, but VuXML says from which
     *    version the problem is fixed: the fix exists, it is not in your branch yet;
     *  - `fix-not-stated`: vulnerable up to and including a version, without saying the
     *    first fixed one;
     *  - `no-fix`: VuXML sets no upper bound, that is no published version
     *    is fixed;
     *  - `unknown`: a range cannot be read or the comparison did not answer.
     */
    static JSONObject assessFix(String installedVersion, String catalog, JSONArray issues, VersionComparator c) {
        JSONObject r = new JSONObject().put("installedVersion", installedVersion).put("catalog", catalog == null ? "" : catalog);
        try {
            boolean catalogNewer = catalog != null && !catalog.isEmpty() && c.compare(catalog, installedVersion) > 0;
            JSONArray details = new JSONArray();
            String firstFixed = null;          // the highest among the first fixed versions
            String upTo = null;                  // a "<=": vulnerable up to and including this one
            boolean noLimit = false, unreadable = false, onlyThis = false;
            List<String> stillOpenInCatalog = new ArrayList<>();
            for (int i = 0; issues != null && i < issues.length(); i++) {
                JSONObject p = issues.getJSONObject(i);
                JSONArray ranges = p.optJSONArray("ranges");
                List<Bound> itsBounds = null;
                for (int k = 0; ranges != null && k < ranges.length(); k++) {
                    List<Bound> es = bounds(ranges.getString(k));
                    if (inRange(installedVersion, es, c)) { itsBounds = es; break; }
                }
                JSONObject d = new JSONObject().put("description", p.optString("description"))
                        .put("cve", p.optJSONArray("cve")).put("url", p.optString("url"))
                        .put("ranges", ranges);
                if (itsBounds == null) {
                    unreadable = true;
                    d.put("type", "unknown");
                } else {
                    Bound sup = null;
                    boolean exact = false;
                    for (Bound e : itsBounds) {
                        if (e.op().equals("<") || e.op().equals("<=")) sup = e;
                        if (e.op().equals("=")) exact = true;
                    }
                    if (exact) {
                        onlyThis = true;
                        d.put("type", "only-this-version");
                    } else if (sup == null) {
                        noLimit = true;
                        d.put("type", "no-limit");
                    } else if (sup.op().equals("<")) {
                        d.put("type", "fixed-from").put("firstFixed", sup.version());
                        if (firstFixed == null || c.compare(sup.version(), firstFixed) > 0) firstFixed = sup.version();
                    } else {
                        d.put("type", "vulnerable-up-to").put("until", sup.version());
                        upTo = sup.version();
                    }
                }
                if (catalogNewer && inAnyRange(catalog, ranges, c)) {
                    stillOpenInCatalog.add(p.optString("description"));
                    d.put("openInCatalog", true);
                }
                details.put(d);
            }
            r.put("issues", details);
            if (firstFixed != null) r.put("firstFixed", firstFixed);

            String verdict, explanation;
            if (unreadable) {
                verdict = "unknown";
                explanation = I18n.tr("server.packagePlan.assessFix.1");
            } else if (catalogNewer && stillOpenInCatalog.isEmpty()) {
                verdict = "fixed-by-upgrade";
                explanation = I18n.tr("server.packagePlan.assessFix.2", java.util.Map.of("catalog", String.valueOf(catalog)));
            } else if (catalogNewer) {
                verdict = "upgrade-not-enough";
                explanation = I18n.tr("server.packagePlan.v.upgradeNotEnough", java.util.Map.of("v", String.valueOf(catalog), "list", String.valueOf(String.join("; ", stillOpenInCatalog))))
                        + (firstFixed != null ? " " + I18n.tr("server.packagePlan.v.fixedFrom", java.util.Map.of("v", String.valueOf(firstFixed))) : "");
            } else if (noLimit) {
                verdict = "no-fix";
                explanation = I18n.tr("server.packagePlan.assessFix.3");
            } else if (upTo != null && firstFixed == null) {
                verdict = "fix-not-stated";
                explanation = I18n.tr("server.packagePlan.assessFix.4", java.util.Map.of("upTo", String.valueOf(upTo), "p", String.valueOf(orNoneInCatalog(catalog, installedVersion))));
            } else if (onlyThis && firstFixed == null) {
                verdict = "fix-outside-branch";
                explanation = I18n.tr("server.packagePlan.assessFix.5", java.util.Map.of("installedVersion", String.valueOf(installedVersion)));
            } else if (firstFixed != null) {
                verdict = "fix-outside-branch";
                explanation = I18n.tr("server.packagePlan.assessFix.6", java.util.Map.of("firstFixed", String.valueOf(firstFixed), "p", String.valueOf(orNoneInCatalog(catalog, installedVersion))));
            } else {
                verdict = "unknown";
                explanation = I18n.tr("server.packagePlan.assessFix.7");
            }
            return r.put("verdict", verdict).put("explanation", explanation);
        } catch (RuntimeException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "the version comparison of a fix did not answer", e);
            return r.put("verdict", "unknown").put("explanation", I18n.tr("server.packagePlan.assessFix.8", java.util.Map.of("kind", e.getClass().getSimpleName())));
        }
    }

    private static String orNoneInCatalog(String catalog, String installedVersion) {
        return catalog == null || catalog.isEmpty() ? I18n.tr("server.packagePlan.orNoneInCatalog.1", java.util.Map.of("installedVersion", String.valueOf(installedVersion))) : catalog;
    }

    /**
     * For every vulnerable package: whether and where the fix exists. Reads the vulnerability
     * database already downloaded (the caller decides whether to download it again first) and
     * the catalog.
     */
    public static JSONObject fixes() {
        Result a = run("pkg audit -Rjson 2>/dev/null", 180);
        // pkg audit exits with 0 without vulnerabilities and with a different code when it finds
        // some: what counts is whether the JSON is there, not the code.
        String out = a.output();
        if (out == null || out.indexOf('{') < 0)
            return new JSONObject().put("success", false)
                    .put("error", I18n.tr("server.packagePlan.fixes.1", java.util.Map.of("exitCode", String.valueOf(a.exitCode()))));
        JSONObject vulns;
        try { vulns = readAudit(out); }
        catch (Exception e) {
            LOGGER.log(java.util.logging.Level.WARNING, "pkg audit's JSON not read", e);
            return new JSONObject().put("success", false).put("error", I18n.tr("server.packagePlan.fixes.2", java.util.Map.of("kind", e.getClass().getSimpleName())));
        }
        VersionComparator c = pkgComparison();
        JSONObject per = new JSONObject();
        for (String name : vulns.keySet()) {
            if (!validName(name)) continue;
            JSONObject v = vulns.getJSONObject(name);
            String catalog = "";
            for (String line : sh("pkg rquery -U %v \"$1\" 2>/dev/null", 60, name).split("\n")) {
                String x = line.trim();
                if (!validVersion(x)) continue;
                try { if (catalog.isEmpty() || c.compare(x, catalog) > 0) catalog = x; }
                catch (RuntimeException ignored) { /* the one that was there stays */ }
            }
            per.put(name, assessFix(v.getString("version"), catalog, v.getJSONArray("issues"), c));
        }
        return new JSONObject().put("success", true).put("packages", per);
    }

    // ===================== the packages overview =====================

    private static final Pattern TO_UPGRADE = Pattern.compile("^(\\S+)-([^\\s-]+)\\s+<\\s.*\\(remote has ([^)]+)\\)\\s*$");

    /**
     * The "<" lines of {@code pkg version -U -vRL=}: name -> catalog version. The others
     * ("?" not in the catalog, ">" newer than the catalog, "!" not comparable) are not
     * available upgrades and stay out.
     */
    public static Map<String, String> toUpgrade(String output) {
        Map<String, String> r = new java.util.TreeMap<>();
        for (String line : (output == null ? "" : output).split("\n")) {
            Matcher m = TO_UPGRADE.matcher(line.trim());
            if (m.find() && validName(m.group(1)) && validVersion(m.group(3))) r.put(m.group(1), m.group(3));
        }
        return r;
    }

    /** From {@code pkg query '%n\t%v\t%k'}: name -> {version, "1" if locked}. */
    public static Map<String, String[]> installed(String output) {
        Map<String, String[]> r = new java.util.TreeMap<>();
        for (String line : (output == null ? "" : output).split("\n")) {
            String[] c = line.split("\t");
            if (c.length == 3 && validName(c[0].trim()) && validVersion(c[1].trim()))
                r.put(c[0].trim(), new String[]{c[1].trim(), c[2].trim()});
        }
        return r;
    }

    /** The installed packages, read now. */
    public static Map<String, String[]> installed() {
        return installed(run("pkg query '%n\t%v\t%k' 2>/dev/null", 60).output());
    }

    /** The upgrades available in the catalog already downloaded: -U, no network. */
    public static Result readUpgradable() {
        return run("pkg version -U -vRL= 2>&1", 180);
    }

    // ===================== utilities =====================

    private static JSONObject failure(String error) {
        return new JSONObject().put("success", false).put("measured", false).put("error", error)
                .put("changes", new JSONArray()).put("lockedPackages", new JSONArray()).put("pkgErrors", new JSONArray());
    }

    private static long number(String s) {
        try { return Long.parseLong(s.trim().split("\\s+")[0]); } catch (Exception e) { return -1; }
    }
}
