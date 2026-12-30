package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.SystemStatus.Result;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.daemoxcp.web.system.SystemStatus.run;

/**
 * The release upgrade's guided continuation: its state across restarts, what freebsd-update asks, the old libraries
 * it leaves, and the next round.
 *
 * <p>Split out of {@link SystemUpgrade} (CLASS-SPLIT.md, stage 4).
 */
public final class VersionJump {
    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(VersionJump.class.getName());


    private VersionJump() {}


    // ================= GUIDED CONTINUATION OF THE JUMP =================

    /** Where the panel remembers the jump's progress, to find it again after a reboot. */
    static java.nio.file.Path jumpState = java.nio.file.Path.of(SystemUpgrade.BACKUP_FOLDER, "version-jump.json");
    /**
     * The same state as written until 24/11/2026: an Italian file name and Italian keys (r26). A jump started before
     * the upgrade of the panel and waiting for its reboot must still be found: it is read from there, with its keys
     * under the new names, and written back under the new name.
     */
    private static final String LEGACY_JUMP_STATE = SystemUpgrade.BACKUP_FOLDER + "/salto.json";
    private static final String[][] LEGACY_JUMP_KEYS = {{"fase", "phase"}, {"passi", "steps"}, {"bersaglio", "target"}, {"quando", "when"}};
    /** The keys of each round recorded in "steps", in the same old file. */
    private static final String[][] LEGACY_STEP_KEYS = {{"giro", "round"}, {"chiede", "asks"}};
    /**
     * The phases and what freebsd-update asks, as written until 24/11/2026 (r26), in version-jump.json too: a jump
     * started before the upgrade of the panel is still found in its phase.
     */
    private static final java.util.Map<String, String> LEGACY_JUMP_VALUES = java.util.Map.of(
            "attende-riavvio", "awaiting-reboot", "finito", "finished", "chiede-ricostruzione", "needs-rebuild",
            "troppi-giri", "too-many-rounds", "ricostruisci", "rebuild", "riavvia", "reboot", "ancora", "again");

    // ---------- which libraries disappear, and who still needs them ----------

    /**
     * The filter for versioned shared libraries: {@code .../lib.../nome.so.N}.
     *
     * <p>Passed to awk with {@code -v}, that is as a <strong>string</strong> and not as a
     * literal between slashes. Written as {@code /.../}, awk would close the regex at the
     * first slash it meets, even inside {@code [^/]}, and would reject everything with
     * "nonterminated character class" &mdash; leaving two empty lists and a comparison of
     * nothing with nothing that looks every bit like a "no conflicts".
     */
    private static final String LIBRARIES_REGEX = "/lib.*/[^/]*\\.so\\.[0-9]+$";

    /**
     * The same check typed by hand, for when the panel cannot do it.
     *
     * <p>These are the two real commands, not a description: if the panel says "I could not
     * check" it must leave something runnable in your hands, otherwise it is a dead end.
     * The comparison is done by {@code comm} on whole strings, never by {@code grep}: a name
     * like {@code libc++.so.1} contains {@code +} and in a regex it would be skipped silently.
     */
    static final String MANUAL_COMMANDS =
        "server.os.manualCommands";

    /** The phases of a jump that stopped half way: continuing it is what they wait for. */
    static final java.util.Set<String> JUMP_HALF_WAY = java.util.Set.of("installing", "awaiting-reboot", "needs-rebuild", "too-many-rounds");
    /** At most this many times a jump goes on by itself: one that never ends waits for a person. */
    static final int BY_ITSELF = 3;

    /**
     * What {@code freebsd-update install} is asking for, read by whoever runs it.
     *
     * <p><strong>The exit code is useless here.</strong> In the source of freebsd-update
     * (releng/15.0) both the "reboot and call me again" message and the "rebuild the packages"
     * one end with {@code exit 0}, exactly like the regular end: the only thing that tells the
     * three cases apart is the English text at the end of the output.
     *
     * <p><strong>The order of the checks matters.</strong> The rebuild message ALSO contains
     * "run ... install again": reading only that half, you carry on silently while the other
     * half asked you to rebuild the third-party software. It really happened on the mail panel
     * on 31/08/2026. That is why "rebuild" is checked first: two instructions in one sentence,
     * and reading only one of them is worse than reading none.
     *
     * <p>When in doubt the answer is "again": running it again when not needed costs one
     * command and does no harm, stopping too early leaves the system half done.
     *
     * @return {@code "rebuild"}, {@code "reboot"}, {@code "finished"} or {@code "again"}
     */
    static String whatFreebsdUpdateAsks(String output) {
        String u = output == null ? "" : output.toLowerCase();
        if (u.contains("rebuild all installed 3rd party software")
                || u.contains("removing old shared object files")) return "rebuild";
        if (u.contains("please reboot")) return "reboot";
        if (u.contains("no updates are available to install")
                || u.contains("no updates needed")) return "finished";
        return "again";
    }

    private static java.util.List<String> linesOf(String text) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String l : text.split("\n")) {
            String t = l.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** The versioned libraries listed in a freebsd-update index, or null if awk did not answer. */
    private static java.util.TreeSet<String> librariesFromIndex(String path) {
        Result e = run("awk -F'|' -v r='" + LIBRARIES_REGEX + "' "
                + "'$2==\"f\" && $1 ~ r {print $1}' " + path + " 2>&1", 120);
        if (!e.succeeded() || e.output().contains("awk:")) return null;
        return new java.util.TreeSet<>(linesOf(e.output()));
    }

    /**
     * The result of {@link #removedLibraries()} as lines to read, for the log.
     *
     * <p>First the numbers the verdict comes from, then the verdict: the other way round
     * you read the conclusion and no longer check where it comes from.
     */
    static String librariesSummary(JSONObject lib) {
        StringBuilder b = new StringBuilder();
        if (!lib.optBoolean("measured")) {
            b.append(I18n.tr("server.os.lib.notChecked")).append("\n");
            b.append(lib.optString("why")).append('\n');
            b.append("\n").append(I18n.tr("server.os.lib.dontKnow")).append("\n");
            b.append("\n").append(I18n.tr("server.os.lib.sameFromSsh")).append("\n").append(I18n.tr(MANUAL_COMMANDS));
            return b.toString();
        }
        b.append(I18n.tr("server.os.lib.workDir", java.util.Map.of("dir", String.valueOf(lib.optString("folder"))))).append('\n');
        b.append("  INDEX-OLD ").append(I18n.tr("server.os.lib.indexLine", java.util.Map.of("n", String.valueOf(lib.optLong("linesOld")), "l", String.valueOf(lib.optInt("librariesOld"))))).append('\n');
        b.append("  INDEX-NEW ").append(I18n.tr("server.os.lib.indexLine", java.util.Map.of("n", String.valueOf(lib.optLong("linesNew")), "l", String.valueOf(lib.optInt("librariesNew"))))).append('\n');
        b.append("  ").append(I18n.tr("server.os.lib.removed", java.util.Map.of("n", String.valueOf(lib.optInt("removedCount"))))).append('\n');
        JSONArray removed = lib.optJSONArray("removed");
        if (removed != null) for (int i = 0; i < removed.length(); i++) b.append("    ").append(removed.getString(i)).append('\n');
        b.append("  ").append(I18n.tr("server.os.lib.packages", java.util.Map.of("p", String.valueOf(lib.optLong("packages")), "l", String.valueOf(lib.optInt("requests"))))).append('\n');
        b.append("  ").append(I18n.tr("server.os.lib.conflicts", java.util.Map.of("n", String.valueOf(lib.optInt("conflictCount"))))).append('\n');
        b.append('\n');
        if (lib.optBoolean("safe")) {
            b.append(I18n.tr("server.os.lib.safe")).append("\n");
        } else {
            b.append(I18n.tr("server.os.lib.unsafe")).append("\n");
            JSONArray c = lib.optJSONArray("hasConflicts");
            if (c != null) for (int i = 0; i < c.length(); i++) {
                JSONObject o = c.getJSONObject(i);
                b.append("    ").append(o.optString("library")).append("  ->  ")
                 .append(o.optJSONArray("packages")).append('\n');
            }
            if (lib.has("command")) {
                b.append("\n").append(I18n.tr("server.os.lib.reinstall")).append("\n    ").append(lib.optString("command")).append('\n');
            }
        }
        b.append('\n').append(lib.optString("limit"));
        return b.toString();
    }

    /**
     * What {@code freebsd-update install} is about to delete, and whether anyone still needs it.
     *
     * <p>When freebsd-update prints <em>"rebuild all installed 3rd party software"</em> it has
     * not looked at anything: that message comes out every time it has to remove even a single
     * shared library, whoever uses it. The real question is a different one, and it has an
     * exact answer: <strong>among the libraries that will disappear, is there one that an
     * installed package needs?</strong>
     *
     * <p>We do not guess, we read. freebsd-update has already written the two lists in
     * {@code INDEX-OLD} and {@code INDEX-NEW} inside its working folder: what disappears is what
     * is in the first and not in the second &mdash; it is exactly the calculation that
     * {@code install_delete()} does in its source. On the other side, {@code pkg query %B} says
     * which libraries the installed packages declare they use. The intersection of the two, by
     * file name, is the answer.
     *
     * <p>The comparison is between <strong>whole strings</strong>, never with regular expressions:
     * a name like {@code libc++.so.1} contains {@code +}, which in a regex is an operator,
     * and it would be skipped silently. A library skipped silently is the one thing
     * this check cannot afford.
     *
     * <p>Every intermediate count goes out in the response. If one is zero where it cannot be
     * &mdash; no lines in the indexes, no versioned library in thousands of lines, installed
     * packages but no required library &mdash; the response is {@code measured=false} with the
     * reason, <strong>not</strong> "no conflicts". An empty list from success and an empty list
     * from a failure look too much alike to be shown the same way.
     *
     * <p>It only reads: no command here modifies the system.
     *
     * @return {@code measured}, and if true: {@code removed}, {@code hasConflicts} (with the
     *         packages that use them), {@code safe} and all the counts the verdict comes from
     */
    public static JSONObject removedLibraries() {
        JSONObject r = new JSONObject().put("success", true).put("measured", false)
                .put("manual", I18n.tr(MANUAL_COMMANDS));
        try {
            Result ls = run("ls -1dt /var/db/freebsd-update/*-install 2>/dev/null", 30);
            java.util.List<String> folders = linesOf(ls.output());
            // This system's own, not a PHP jail's (they share the folder)
            folders = folders.stream().filter(f -> f.endsWith("/" + FreebsdHalfway.HOST + "-install")).toList();
            if (folders.isEmpty()) {
                return r.put("why", I18n.tr("server.os.removedLibraries.1"));
            }
            String dir = folders.get(0);
            if (!dir.matches("/var/db/freebsd-update/[0-9a-f]+-install")) {
                return r.put("why", I18n.tr("server.os.removedLibraries.2", java.util.Map.of("dir", String.valueOf(dir))));
            }
            r.put("folder", dir).put("foldersFound", folders.size());

            long linesOld = SystemUpgrade.number(run("wc -l < " + dir + "/INDEX-OLD 2>/dev/null", 60).output());
            long linesNew = SystemUpgrade.number(run("wc -l < " + dir + "/INDEX-NEW 2>/dev/null", 60).output());
            r.put("linesOld", linesOld).put("linesNew", linesNew);
            if (linesOld <= 0 || linesNew <= 0) {
                return r.put("why", I18n.tr("server.os.lib.unreadable", java.util.Map.of("old", String.valueOf(linesOld <= 0 ? I18n.tr("server.os.lib.noLines") : I18n.tr("server.os.lib.lines", java.util.Map.of("n", String.valueOf(linesOld)))), "new", String.valueOf(linesNew <= 0 ? I18n.tr("server.os.lib.noLines") : I18n.tr("server.os.lib.lines", java.util.Map.of("n", String.valueOf(linesNew)))))));
            }

            java.util.TreeSet<String> oldLibraries = librariesFromIndex(dir + "/INDEX-OLD");
            java.util.TreeSet<String> newLibraries   = librariesFromIndex(dir + "/INDEX-NEW");
            if (oldLibraries == null || newLibraries == null) {
                return r.put("why", I18n.tr("server.os.removedLibraries.3"));
            }
            r.put("librariesOld", oldLibraries.size()).put("librariesNew", newLibraries.size());
            if (oldLibraries.isEmpty()) {
                return r.put("why", I18n.tr("server.os.removedLibraries.4", java.util.Map.of("linesOld", String.valueOf(linesOld))));
            }

            java.util.TreeSet<String> removedLibraries = new java.util.TreeSet<>(oldLibraries);
            removedLibraries.removeAll(newLibraries);
            JSONArray list = new JSONArray();
            java.util.TreeSet<String> removedNames = new java.util.TreeSet<>();
            for (String p : removedLibraries) {
                list.put(p);
                removedNames.add(p.substring(p.lastIndexOf('/') + 1));
            }
            r.put("removed", list).put("removedCount", removedLibraries.size());

            // The count is taken from the lines, not from "wc -l" at the end of a pipe: if pkg
            // fails, wc prints 0 anyway and that zero looks too much like "no packages".
            // The exit code is also checked here, where it is still pkg's and not sort's.
            Result pn = run("pkg query -a '%n' 2>&1", 120);
            if (!pn.succeeded()) {
                return r.put("why", I18n.tr("server.os.removedLibraries.5", java.util.Map.of("exitCode", String.valueOf(pn.exitCode()), "output", String.valueOf(pn.output()))));
            }
            long packages = linesOf(pn.output()).size();
            r.put("packages", packages);

            Result pb = run("pkg query -a '%B' 2>&1", 120);
            if (!pb.succeeded()) {
                return r.put("why", I18n.tr("server.os.removedLibraries.6", java.util.Map.of("exitCode", String.valueOf(pb.exitCode()), "output", String.valueOf(pb.output()))));
            }
            java.util.TreeSet<String> neededLibraries = new java.util.TreeSet<>(linesOf(pb.output()));
            r.put("requests", neededLibraries.size());
            if (packages > 0 && neededLibraries.isEmpty()) {
                return r.put("why", I18n.tr("server.os.removedLibraries.7", java.util.Map.of("packages", String.valueOf(packages))));
            }

            java.util.TreeSet<String> hasConflicts = new java.util.TreeSet<>(removedNames);
            hasConflicts.retainAll(neededLibraries);

            JSONArray detail = new JSONArray();
            java.util.TreeSet<String> toReinstall = new java.util.TreeSet<>();
            if (!hasConflicts.isEmpty()) {
                Result pm = run("pkg query -a '%n %B' 2>&1", 180);
                if (!pm.succeeded()) {
                    // The conflicts (hasConflicts) are certain; I just cannot tell whose they are.
                    // We say so, instead of dropping the conflicts along with the package names.
                    r.put("unknownNames", I18n.tr("server.os.removedLibraries.8", java.util.Map.of("exitCode", String.valueOf(pm.exitCode()), "output", String.valueOf(pm.output()))));
                }
                for (String line : linesOf(pm.output())) {
                    int sp = line.indexOf(' ');
                    if (sp <= 0) continue;
                    String name = line.substring(0, sp);
                    String lib = line.substring(sp + 1).trim();
                    if (hasConflicts.contains(lib)) toReinstall.add(name);
                }
                for (String lib : hasConflicts) {
                    JSONArray who = new JSONArray();
                    for (String line : linesOf(pm.output())) {
                        int sp = line.indexOf(' ');
                        if (sp > 0 && line.substring(sp + 1).trim().equals(lib)) {
                            who.put(line.substring(0, sp));
                        }
                    }
                    detail.put(new JSONObject().put("library", lib).put("packages", who));
                }
            }
            r.put("hasConflicts", detail).put("conflictCount", hasConflicts.size());

            StringBuilder cmd = new StringBuilder();
            for (String n : toReinstall) {
                if (cmd.length() > 0) cmd.append(' ');
                cmd.append(n);
            }
            if (cmd.length() > 0) r.put("command", "pkg install -f " + cmd);

            return r.put("measured", true).put("safe", hasConflicts.isEmpty())
                    .put("limit", I18n.tr("server.os.removedLibraries.9"));
        } catch (Exception e) {
            // The kind on the page, the rest in the panel's log (rule r19: no exception's text to the page).
            LOGGER.log(java.util.logging.Level.WARNING, "the check of the libraries a version jump removes stopped", e);
            return r.put("why", I18n.tr("server.os.removedLibraries.10", java.util.Map.of("kind", e.getClass().getSimpleName())));
        }
    }

    /**
     * The jump's state, read whole (StateFiles): a file that cannot be read is put aside as
     * version-jump.json.unreadable-time and read as no state, instead of being written over by the next round.
     */
    private static JSONObject readJumpState() {
        // The new file too: a jump started between the two renames has the new keys and the old phases.
        StateFiles.Read now = StateFiles.read(jumpState);
        if (now.found()) return fromLegacyJumpState(now.state());
        StateFiles.Read legacy = StateFiles.read(java.nio.file.Path.of(LEGACY_JUMP_STATE));
        return legacy.found() ? fromLegacyJumpState(legacy.state()) : new JSONObject();
    }

    /** The newest state of a jump put aside because it could not be read, or null: the card names it. */
    static java.nio.file.Path stateSetAside() {
        java.nio.file.Path newest = null;
        try (var files = java.nio.file.Files.newDirectoryStream(java.nio.file.Path.of(SystemUpgrade.BACKUP_FOLDER),
                "{version-jump.json,salto.json}.unreadable-*")) {
            for (java.nio.file.Path f : files)
                if (newest == null || f.getFileName().toString().compareTo(newest.getFileName().toString()) > 0) newest = f;
        } catch (java.io.IOException e) {
            return null;
        }
        return newest;
    }

    /** The state with its old keys and old phases under the new names; where both keys are there, the new name wins. */
    static JSONObject fromLegacyJumpState(JSONObject st) {
        for (String[] k : LEGACY_JUMP_KEYS) renameKey(st, k[0], k[1]);
        renameValue(st, "phase");
        JSONArray steps = st.optJSONArray("steps");
        for (int i = 0; steps != null && i < steps.length(); i++) {
            JSONObject step = steps.optJSONObject(i);
            if (step == null) continue;
            for (String[] k : LEGACY_STEP_KEYS) renameKey(step, k[0], k[1]);
            renameValue(step, "asks");
        }
        return st;
    }

    private static void renameValue(JSONObject o, String key) {
        String now = LEGACY_JUMP_VALUES.get(o.optString(key));
        if (now != null) o.put(key, now);
    }

    private static void renameKey(JSONObject o, String from, String to) {
        if (!o.has(from)) return;
        Object value = o.remove(from);
        if (!o.has(to)) o.put(to, value);
    }

    static void writeJumpState(JSONObject st) {
        try {
            // Root's only, as the copies of /etc it holds (security review 01/12/2026, F10).
            java.nio.file.Files.createDirectories(jumpState.getParent(), java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            st.put("when", run("date '+%Y-%m-%d %H:%M:%S'", 15).output().trim());
            // Whole or not at all (StateFiles): until 18/12/2026 written in place, so a stop half way left a file the
            // next round read as "no jump", and wrote over.
            StateFiles.write(jumpState, st, "rw-------");
            // Written under the new name: the old file, if a jump started before 24/11/2026 left one, has no more use.
            java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(LEGACY_JUMP_STATE));
        } catch (Exception ignored) {
            // If the state cannot be written the jump works anyway: only the record of how
            // far it had got is lost.
        }
    }

    /**
     * Why the jump cannot be continued now, in words, or null: there must be one to continue, a jump stopped
     * half way, or one prepared ("before-jump-" boot environment, the way back "Prepare the jump" makes). Without it
     * "Continue" ran freebsd-update install on whatever had been downloaded (the patches' preview downloads too),
     * without the confirmation and the way back of the patches (found on the VM, 28/11/2026). And its release must be here.
     */
    public static String continuationRefusal(String target) {
        JSONObject st = readJumpState();
        if (JUMP_HALF_WAY.contains(st.optString("phase", ""))) return null;
        if (!hasPreparedJump(run("bectl list -H 2>/dev/null", 30).output())) return I18n.tr("server.os.proceed.notPrepared");
        return nothingToInstall(st, target, VersionJump::installable, () -> version().optString("userland"));
    }

    // ---------- is the new release here to be installed? ----------

    /**
     * Has freebsd-update something of a new release here, downloaded or half installed? The download is a person's step at
     * the terminal (freebsd-update asks its questions there): without it "Continue" ran freebsd-update install on nothing,
     * and the panel wrote "finished" with the server still on the release of before (found on 23/12/2026).
     */
    private static boolean installable() {
        return OsPatchSteps.halfway() != FreebsdHalfway.Left.NOTHING || releaseBegun();
    }

    /** Is a server on that userland still behind the release it was to move to? Not known: no. */
    static boolean behind(String userland, String target) {
        return java.util.Set.of("minor", "major").contains(FreebsdRelease.direction(release(userland), release(target)));
    }

    /** "Finished", written by a panel before 1.0.3 with nothing downloaded: the server is still on the release of before. */
    static boolean falseEnd(JSONObject st, String userland) {
        return "finished".equals(st.optString("phase", "")) && behind(userland, st.optString("target"));
    }

    /** The words for a move that cannot go on because its release is not here. */
    private static String notHere(String target, String userland) {
        return I18n.tr("server.os.proceed.notHere", java.util.Map.of("target", release(target), "now", userland));
    }

    /**
     * Why a move that has not begun cannot begin now, in words, or null. One already begun is never refused here: from there
     * one only goes forward, or back with the boot environment.
     */
    static String nothingToInstall(JSONObject st, String asked, java.util.function.BooleanSupplier installable,
                                   java.util.function.Supplier<String> userland) {
        if (JUMP_HALF_WAY.contains(st.optString("phase", "")) || installable.getAsBoolean()) return null;
        String now = userland.get(), target = release(asked).isEmpty() ? release(st.optString("target")) : release(asked);
        java.util.List<FreebsdSupport.Release> newer = target.isEmpty() ? FreebsdSupport.targets(release(now)) : java.util.List.of();
        if (!newer.isEmpty()) target = newer.get(0).series();
        return behind(now, target) ? notHere(target, now) : null;
    }

    /**
     * True while a jump waits half way (its restart, its packages, too many rounds): the panel's update waits for it
     * (PanelUpdate), as its program does by itself, since a boot environment made then would hold a system between two
     * versions. It only reads.
     */
    static boolean halfWay() {
        return JUMP_HALF_WAY.contains(readJumpState().optString("phase", ""));
    }

    /** The phases from which a jump goes on by itself: the others wait for a person, or for nothing. */
    private static final java.util.Set<String> GOES_ON = java.util.Set.of("awaiting-reboot", "installing");

    /**
     * Must the jump go on by itself now? Yes when it waited for a restart that has been made, or was interrupted while it
     * installed: a server between two versions gets no patches, and nobody may come back to press "Continue" (the owner's
     * rule, 23/12/2026). Each time is counted; the caller holds the package turn or starts nothing.
     */
    public static boolean goesOnByItself() {
        JSONObject st = readJumpState();
        return goesOnByItself(st, JobResume.bootEnvironment, VersionJump::begun, () -> restartFirst(st, version()));
    }

    /**
     * Must the server restart before anything else is installed? Yes when the installed kernel is not the running one, except
     * when that kernel was stopped while it was being installed: freebsd-update compares every file again and finishes it,
     * and a restart now would start a kernel with only part of its modules.
     */
    private static boolean restartFirst(JSONObject st, JSONObject version) {
        return version.optBoolean("restartNeeded") && !kernelHalfway(st);
    }

    /** The jump had begun ("half way", and not waiting for its restart) and freebsd-update has not finished the new kernel. */
    static boolean kernelHalfway(JSONObject st) {
        String phase = st.optString("phase", "");
        return JUMP_HALF_WAY.contains(phase) && !"awaiting-reboot".equals(phase) && releaseBegun()
                && !java.nio.file.Files.exists(FreebsdHalfway.pending().resolve("kerneldone"));
    }

    /** Is what freebsd-update has downloaded a new release, not patches? */
    private static boolean releaseBegun() {
        return java.nio.file.Files.exists(FreebsdHalfway.pending().resolve("kernelfirst"));
    }

    /** The versions; not measured, nothing goes on and nothing is settled: as if a restart were needed. */
    private static JSONObject version() {
        JSONObject v = SystemStatus.version();
        return v.put("kernel", v.optString("kernelInstalled")).put("restartNeeded", !v.optBoolean("measured") || v.optBoolean("restartNeeded"));
    }

    /**
     * The decision, from the state on the disk; the system is asked only when it matters. Never on another boot environment
     * than the one the jump was changing: freebsd-update makes one of its own before it installs, with this state inside,
     * and whoever goes back to it does not want the new release. A state that does not say which one (older panels) waits
     * for a person.
     *
     * @param begun is that release really there to be finished? The phase alone does not say it: a jump finished at the
     *              terminal leaves it as it was, and the patches downloaded since would be installed unasked
     */
    static boolean goesOnByItself(JSONObject st, java.util.function.Supplier<String> booted,
                                  java.util.function.Predicate<String> begun, java.util.function.BooleanSupplier restartNeeded) {
        return GOES_ON.contains(st.optString("phase", "")) && st.optInt("byItself", 0) < BY_ITSELF
                && st.has("runsIn") && st.optString("runsIn").equals(booted.get())
                && !restartNeeded.getAsBoolean() && begun.test(st.optString("target"));
    }

    /** Is an upgrade to that release begun here: halfway, or stopped before its kernel was whole ("kernelfirst")? */
    static boolean begun(String target) {
        if (OsPatchSteps.halfway() != FreebsdHalfway.Left.NOTHING) return true;
        String ready = readyRelease();
        return releaseBegun() && !ready.isEmpty() && ready.equals(release(target));
    }

    /** The release freebsd-update has downloaded ("15.2"), "" if it does not say. */
    private static String readyRelease() {
        return release(OsPatch.target(OsPatchSteps.read(OsPatchSteps.workDir.resolve("tag"))));
    }

    private static String release(String version) {
        return version == null ? "" : version.replaceAll("-RELEASE.*$", "");
    }

    /**
     * The state says "half way" and the system says otherwise: someone went back to another boot environment, where the jump
     * has not begun and the state is the copy that environment was made with; or finished the jump at the terminal; or has
     * freebsd-update hold something else by now. Left as it was, the state would stop the panel's own updates for ever, and
     * "Continue" would install whatever has been downloaded since.
     */
    public static void settle() {
        JSONObject st = readJumpState(), before = new JSONObject(st.toString());
        String now = outside(st, VersionJump::begun, VersionJump::version);
        if (now.isEmpty() && wentBack(st, JobResume.bootEnvironment, () -> OsPatchSteps.halfway() != FreebsdHalfway.Left.NOTHING)) now = "not-begun";
        if (now.isEmpty()) return;
        if (now.equals("finished")) st.put("phase", "finished");
        else {
            st.remove("phase");
        }
        // The system was asked for some seconds: if someone has pressed "Continue" meanwhile, that state is the true one.
        if (!readJumpState().similar(before)) return;
        LOGGER.info("[VersionJump] the state said \"" + before.optString("phase") + "\" (" + before.optString("target") + ", boot environment "
                + before.optString("runsIn", "not said") + "), the system says: " + now);
        writeJumpState(st);
    }

    /**
     * What the system says of a jump whose state says "half way": "finished" (the server is on that release or a newer one),
     * "not-begun" (still on the old one, kernel included, and freebsd-update has nothing of the new one), or "": it is half
     * way, or it cannot be said.
     */
    static String outside(JSONObject st, java.util.function.Predicate<String> begun, java.util.function.Supplier<JSONObject> version) {
        String target = release(st.optString("target"));
        if (!JUMP_HALF_WAY.contains(st.optString("phase", "")) || begun.test(target)) return "";
        JSONObject now = version.get();
        String userland = release(now.optString("userland"));
        if (now.optBoolean("restartNeeded", true) || userland.isEmpty() || !userland.equals(release(now.optString("kernel")))) return "";
        return switch (FreebsdRelease.direction(userland, target)) {
            case "same", "backward" -> "finished";
            case "minor", "major" -> "not-begun";
            default -> target.isEmpty() ? "finished" : "";      // an old state that does not say which release: nothing is half way
        };
    }

    /** The decision: the system is asked only when the state says a jump goes on by itself. */
    static boolean wentBack(JSONObject st, java.util.function.Supplier<String> booted, java.util.function.BooleanSupplier halfway) {
        if (!GOES_ON.contains(st.optString("phase", "")) || st.optString("runsIn").isEmpty()) return false;
        String now = booted.get();
        return !now.isEmpty() && !now.equals(st.optString("runsIn")) && !halfway.getAsBoolean();
    }

    /** One more time by itself, written before it starts. */
    public static void countByItself() {
        JSONObject st = readJumpState();
        writeJumpState(st.put("byItself", st.optInt("byItself", 0) + 1));
    }

    /**
     * The patches' step installed the kernel of a new release (someone had prepared it with freebsd-update) and waits for a
     * restart: from there it goes on by itself, as a jump made from the page does.
     */
    static void goOnAfterRestart(String target) {
        JSONObject st = readJumpState();
        if (!JUMP_HALF_WAY.contains(st.optString("phase", ""))) st = new JSONObject().put("steps", new JSONArray());
        writeJumpState(st.put("phase", "awaiting-reboot").put("byItself", 0).put("target", release(target))
                .put("runsIn", JobResume.bootEnvironment.get()).put("language", I18n.current()));
    }

    /** The jump that waited was finished by the patches' step (FreebsdHalfway): nothing waits any more. */
    static void finishedElsewhere() {
        if (halfWay()) writeJumpState(readJumpState().put("phase", "finished"));
    }

    /** True if bectl list -H names a boot environment "Prepare the jump" made. Pure. */
    static boolean hasPreparedJump(String bectlList) {
        if (bectlList == null) return false;
        for (String line : bectlList.split("\n")) {
            if (line.trim().split("\\s+")[0].startsWith("before-jump-")) return true;
        }
        return false;
    }

    /** The language the jump was started in: what goes on by itself keeps it. */
    public static String language() {
        return I18n.normalize(readJumpState().optString("language"));
    }

    /** The state is of a jump that is finished, and freebsd-update has downloaded a release newer than this one. */
    static boolean anotherJump(JSONObject st, String userland) {
        return "finished".equals(st.optString("phase")) && releaseBegun()
                && java.util.Set.of("minor", "major").contains(FreebsdRelease.direction(userland, readyRelease()));
    }

    /** How far along the jump is, for the card. It only reads. */
    public static JSONObject versionJumpStatus() {
        JSONObject st = readJumpState();
        JSONObject v = SystemStatus.version();
        // The jump before this one is finished, and freebsd-update holds a newer release: this is another jump.
        if (anotherJump(st, v.optString("userland")) || falseEnd(st, v.optString("userland"))) st.remove("phase");
        java.nio.file.Path aside = st.has("phase") ? null : stateSetAside();
        String notNow = st.has("phase") ? null : continuationRefusal("");
        return new JSONObject().put("success", true)
                .put("state", st)
                .put("notNow", notNow == null ? "" : notNow)
                .put("setAside", aside == null ? "" : aside.toString())
                .put("started", st.has("phase"))
                .put("phase", st.optString("phase", ""))
                .put("version", v)
                .put("restartNeeded", restartFirst(st, v))
                .put("file", jumpState.toString());
    }

    /**
     * Moves the jump forward: repeats {@code freebsd-update install} until it has finished,
     * stopping by itself when a human decision is needed.
     *
     * <p>It stops in three cases, and in two of them it is <strong>not</strong> a fault:
     * <ul>
     *   <li>a reboot is needed — the state is written to disk, so that after the reboot the
     *       panel knows where to resume;</li>
     *   <li>freebsd-update asks to rebuild the third-party software, because its last run takes the old libraries
     *       away: those still in use are kept aside and it goes on (FreebsdHalfway); it stops only if that cannot be
     *       done;</li>
     *   <li>six rounds and it has not finished yet — at that point something is wrong, and
     *       going on blindly is worse than calling a person.</li>
     * </ul>
     */
    public static JSONObject proceed(SystemUpgrade.JobLog reg, String target) {
        JSONObject r = new JSONObject();
        try {
            JSONObject st = readJumpState();
            JSONArray steps = st.optJSONArray("steps") == null ? new JSONArray() : st.getJSONArray("steps");
            // What freebsd-update holds says which release it is; the page's choice only before that.
            String ready = releaseBegun() ? readyRelease() : "";
            if (!ready.isEmpty()) st.put("target", ready);
            else if (FreebsdRelease.validTarget(target)) st.put("target", target);

            reg.write(I18n.tr("server.os.proceed.1"));
            JSONObject before = SystemStatus.version();
            reg.write(I18n.tr("server.os.kernelLine", java.util.Map.of("inst", String.valueOf(before.optString("kernelInstalled")), "run", String.valueOf(before.optString("kernelRunning")), "u", String.valueOf(before.optString("userland")))));
            reg.write("");

            // First of all: if the installed kernel is not the running one, going on would
            // mean installing on top of a kernel that has not yet gone into service.
            if (restartFirst(st, before)) {
                reg.write(I18n.tr("server.os.proceed.2"));
                reg.write(I18n.tr("server.os.proceed.3"));
                reg.write(I18n.tr("server.os.proceed.4"));
                reg.write(I18n.tr("server.os.proceed.5"));
                // After it the jump goes on by itself, as the words above say.
                st.put("phase", "awaiting-reboot").put("steps", steps).put("byItself", 0).put("language", I18n.current())
                        .put("runsIn", JobResume.bootEnvironment.get());
                writeJumpState(st);
                return r.put("success", false).put("phase", "awaiting-reboot")
                        .put("error", I18n.tr("server.os.proceed.6"));
            }

            // Interrupted from here on, it goes on by itself (goesOnByItself); a new jump counts from the beginning.
            if (!GOES_ON.contains(st.optString("phase"))) st.put("byItself", 0);
            if (st.optString("target").isEmpty()) st.put("target", readyRelease());
            st.put("phase", "installing").put("steps", steps).put("language", I18n.current())
                    .put("runsIn", JobResume.bootEnvironment.get());
            writeJumpState(st);
            String base = "env PAGER=cat freebsd-update --not-running-from-cron";
            for (int round = 1; round <= 6; round++) {
                reg.progress(round, 6);
                // The last run takes the old libraries away. Left to a person it could wait for months, and no patch
                // arrives meanwhile (23/12/2026): it is made, with those still in use kept aside. Asked before every
                // round, not only after freebsd-update's words: a jump interrupted there begins again from here.
                if (OsPatchSteps.halfway() == FreebsdHalfway.Left.LIBRARIES) {
                    JSONObject lib = removedLibraries();
                    reg.write(librariesSummary(lib));
                    String why = FreebsdHalfway.keepWanted(reg::write);
                    reg.write("");
                    if (why != null) {
                        reg.write(why);
                        st.put("phase", "needs-rebuild");
                        writeJumpState(st);
                        return r.put("success", false).put("phase", "needs-rebuild")
                                .put("error", why)
                                .put("libraries", lib);
                    }
                }
                reg.write("--- freebsd-update install (" + I18n.tr("server.os.round", java.util.Map.of("n", String.valueOf(round))) + ") ---");
                Result e = run(base + " install 2>&1", 3600);
                if (!e.output().isEmpty()) reg.write(e.output());
                String asks = whatFreebsdUpdateAsks(e.output());
                JSONObject after = SystemStatus.version();
                steps.put(new JSONObject().put("round", round).put("exitCode", e.exitCode())
                        .put("asks", asks)
                        .put("kernel", after.optString("kernelInstalled"))
                        .put("userland", after.optString("userland")));
                st.put("steps", steps);
                reg.write(I18n.tr("server.os.proceed.7", java.util.Map.of("asks", String.valueOf(asks), "exitCode", String.valueOf(e.exitCode()))));

                switch (asks) {
                    case "finished" -> {
                        reg.write("");
                        // "Nothing to install" is the end only on the new release
                        if (behind(after.optString("userland"), st.optString("target"))) {
                            String why = notHere(st.optString("target"), after.optString("userland"));
                            reg.write(why);
                            st.remove("phase");
                            writeJumpState(st);
                            return r.put("success", false).put("phase", "").put("error", why);
                        }
                        reg.write(I18n.tr("server.os.proceed.8"));
                        st.put("phase", "finished");
                        writeJumpState(st);
                        reg.write("");
                        reg.write(I18n.tr("server.os.proceed.9"));
                        reg.write(I18n.tr("server.os.proceed.10"));
                        return r.put("success", true).put("phase", "finished").put("rounds", round)
                                .put("version", after);
                    }
                    case "reboot" -> {
                        reg.write("");
                        reg.write(I18n.tr("server.os.proceed.11"));
                        reg.write(I18n.tr("server.os.proceed.12"));
                        reg.write(I18n.tr("server.os.proceed.13"));
                        reg.write(I18n.tr("server.os.proceed.14"));
                        st.put("phase", "awaiting-reboot");
                        writeJumpState(st);
                        return r.put("success", true).put("phase", "awaiting-reboot").put("rounds", round)
                                .put("note", I18n.tr("server.os.proceed.15"))
                                .put("version", after);
                    }
                    // The next run takes the old release's libraries away: see before each round.
                    case "rebuild" -> reg.write("");
                    default -> reg.write(I18n.tr("server.os.proceed.again"));
                }
            }

            st.put("phase", "too-many-rounds");
            writeJumpState(st);
            reg.write("");
            reg.write(I18n.tr("server.os.proceed.23"));
            reg.write(I18n.tr("server.os.proceed.24"));
            return r.put("success", false).put("phase", "too-many-rounds")
                    .put("error", I18n.tr("server.os.proceed.25"));
        } catch (Exception e) {
            reg.write(I18n.tr("server.os.preparation.22", java.util.Map.of("message", String.valueOf(e.getMessage()))));
            return r.put("success", false).put("error", String.valueOf(e.getMessage()));
        }
    }
}
