package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The version-jump state saved before 24/11/2026 (r26): an Italian file name, Italian keys and Italian phases. A jump
 * started before the panel's upgrade and waiting for its reboot must be found again, so the old keys and the old
 * phases (and what freebsd-update asked) are read under the new names, inside the recorded rounds too, and a key
 * already under its new name is never overwritten by the old one.
 *
 * Usage: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.VersionJumpStateTest
 */
public class VersionJumpStateTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        // Input in the old format, written by an earlier version: the Italian keys and values stay as they
        // are, because they are exactly what the code must still read.
        JSONObject old = new JSONObject("""
                {"fase": "attende-riavvio", "bersaglio": "15.2", "quando": "2026-11-20 10:00:00",
                 "passi": [{"giro": 1, "exitCode": 0, "chiede": "riavvia", "kernel": "15.2-RELEASE", "userland": "15.1-RELEASE-p7"}]}
                """);
        JSONObject st = VersionJump.fromLegacyJumpState(old);
        check("the phase is read under its new name, with its new value", "awaiting-reboot".equals(st.optString("phase")));
        check("the target is read under its new name", "15.2".equals(st.optString("target")));
        check("the time is read under its new name", "2026-11-20 10:00:00".equals(st.optString("when")));
        JSONArray steps = st.optJSONArray("steps");
        check("the recorded rounds are read under their new name", steps != null && steps.length() == 1);
        JSONObject round = steps == null ? new JSONObject() : steps.getJSONObject(0);
        check("a round keeps its number under the new name", round.optInt("round", -1) == 1);
        check("a round keeps what freebsd-update asked under the new name and value", "reboot".equals(round.optString("asks")));
        check("the keys that did not change are kept", "15.2-RELEASE".equals(round.optString("kernel")) && round.has("exitCode"));
        check("no old key is left at the top", !st.has("fase") && !st.has("bersaglio") && !st.has("quando") && !st.has("passi"));
        check("no old key is left in a round", !round.has("giro") && !round.has("chiede"));

        // Old key and new key together, both with old values (old format, kept as it is).
        JSONObject both = VersionJump.fromLegacyJumpState(new JSONObject("{\"fase\": \"finito\", \"phase\": \"troppi-giri\"}"));
        check("where both names are there the new one wins", "too-many-rounds".equals(both.optString("phase")));
        check("and the old one goes away", !both.has("fase"));

        JSONObject current = VersionJump.fromLegacyJumpState(new JSONObject("{\"phase\": \"finished\", \"steps\": [{\"round\": 2, \"asks\": \"again\"}]}"));
        check("a state already under the new names and values stays as it is",
                "finished".equals(current.optString("phase")) && current.getJSONArray("steps").getJSONObject(0).optInt("round") == 2
                        && "again".equals(current.getJSONArray("steps").getJSONObject(0).optString("asks")) && current.length() == 2);

        // New keys with old values (old format, kept as it is).
        JSONObject between = VersionJump.fromLegacyJumpState(new JSONObject("{\"phase\": \"chiede-ricostruzione\", \"steps\": [{\"round\": 1, \"asks\": \"ricostruisci\"}]}"));
        check("the new keys with the old values (a jump started between the two renames): the values are read in English",
                "needs-rebuild".equals(between.optString("phase")) && "rebuild".equals(between.getJSONArray("steps").getJSONObject(0).optString("asks")));
        check("a value the panel never wrote is left as it is",
                "something-else".equals(VersionJump.fromLegacyJumpState(new JSONObject("{\"phase\": \"something-else\"}")).optString("phase")));

        check("an empty state stays empty", VersionJump.fromLegacyJumpState(new JSONObject()).isEmpty());

        // Continuing a jump (28/11/2026): only one stopped half way, or one prepared (its "before-jump-" boot environment).
        check("the phases a jump stops in half way are the ones continuing waits for",
                VersionJump.JUMP_HALF_WAY.equals(java.util.Set.of("installing", "awaiting-reboot", "needs-rebuild", "too-many-rounds")));
        check("a prepared jump: its boot environment in bectl list -H",
                VersionJump.hasPreparedJump("default\tNR\t/\t4.2G\t2026-10-12 02:01\nbefore-jump-15-2-20261128-180000\t-\t-\t20M\t2026-11-28 18:00\n"));
        check("no prepared jump: only the system, freebsd-update's and the panel's other boot environments",
                !VersionJump.hasPreparedJump("default\tNR\t/\t4.2G\t-\n15.1-RELEASE_2026-11-24_153742\t-\t-\t854M\t-\n"
                        + "before-patches-20261128-180059\t-\t-\t1M\t-\nbefore-panel-upgrade-2026-11-28-165933\t-\t-\t17M\t-\n"));
        check("  nor a name that only contains it", !VersionJump.hasPreparedJump("old-before-jump-x\t-\t-\t1M\t-\n") && !VersionJump.hasPreparedJump(null));

        // What goes on by itself, and what waits for a person (23/12/2026).
        java.util.function.BiFunction<String, Integer, JSONObject> state = (phase, times) -> new JSONObject().put("phase", phase).put("byItself", times)
                .put("runsIn", "default").put("target", "15.2");
        java.util.function.Supplier<String> here = () -> "default";
        java.util.function.Predicate<String> begun = t -> true;
        check("after its restart the jump goes on by itself", VersionJump.goesOnByItself(state.apply("awaiting-reboot", 0), here, begun, () -> false));
        check("  and so does one interrupted while it installed", VersionJump.goesOnByItself(state.apply("installing", 0), here, begun, () -> false));
        check("  not before the restart it asks for", !VersionJump.goesOnByItself(state.apply("awaiting-reboot", 0), here, begun, () -> true));
        check("  three times at most: one that never ends waits for a person",
                VersionJump.goesOnByItself(state.apply("installing", 2), here, begun, () -> false) && !VersionJump.goesOnByItself(state.apply("installing", 3), here, begun, () -> false));
        boolean[] asked = new boolean[1];
        boolean others = false;
        for (String phase : new String[]{"", "prepared", "finished", "needs-rebuild", "too-many-rounds", "error"})
            others |= VersionJump.goesOnByItself(state.apply(phase, 0), () -> { asked[0] = true; return "default"; }, x -> asked[0] = true, () -> { asked[0] = true; return false; });
        check("  every other phase stays where it is, and the system is not even asked", !others && !asked[0]);
        check("  never on another boot environment: whoever went back to it does not want the new release",
                !VersionJump.goesOnByItself(state.apply("installing", 0), () -> "15.1-RELEASE_2026-12-23_020000", begun, () -> false));
        JSONObject older = state.apply("awaiting-reboot", 0);
        older.remove("runsIn");
        check("  nor when the state does not say which one it was (written by an older panel)", !VersionJump.goesOnByItself(older, here, begun, () -> false)
                && !VersionJump.goesOnByItself(older, () -> "", begun, () -> false));
        check("  nor when freebsd-update has nothing of that release to finish: only patches, that nobody approved",
                !VersionJump.goesOnByItself(state.apply("awaiting-reboot", 0), here, t -> !t.equals("15.2"), () -> false));

        // Gone back: the state copied into that boot environment is not a jump half way.
        check("gone back to a boot environment where the jump has not begun: its state is no longer half way",
                VersionJump.wentBack(state.apply("installing", 0), () -> "before", () -> false));
        check("  not where the jump runs, nor where freebsd-update is really half way, nor when the boot environment is not known",
                !VersionJump.wentBack(state.apply("installing", 0), here, () -> false) && !VersionJump.wentBack(state.apply("installing", 0), () -> "before", () -> true)
                        && !VersionJump.wentBack(state.apply("installing", 0), () -> "", () -> false) && !VersionJump.wentBack(older, () -> "before", () -> false));
        check("  and the phases that wait for a person stay", !VersionJump.wentBack(state.apply("needs-rebuild", 0), () -> "before", () -> false)
                && !VersionJump.wentBack(state.apply("finished", 0), () -> "before", () -> false));

        // The state says half way, the system otherwise: from every phase, or the panel's own updates would wait for ever.
        java.util.function.BiFunction<String, Boolean, java.util.function.Supplier<JSONObject>> runs = (userland, restart) ->
                () -> new JSONObject().put("userland", userland).put("kernel", userland).put("restartNeeded", restart);
        java.util.function.Predicate<String> nothing = t -> false;
        boolean closed = true, stopped = true;
        for (String phase : new String[]{"installing", "awaiting-reboot", "too-many-rounds", "needs-rebuild"}) {
            closed &= VersionJump.outside(state.apply(phase, 0), nothing, runs.apply("15.2-RELEASE-p1", false)).equals("finished");
            stopped &= VersionJump.outside(state.apply(phase, 0), nothing, runs.apply("15.1-RELEASE-p8", false)).equals("not-begun");
        }
        check("finished at the terminal, from every phase: on that release, no restart needed, nothing left", closed);
        check("  on a newer one too", VersionJump.outside(state.apply("installing", 0), nothing, runs.apply("15.3-RELEASE", false)).equals("finished"));
        check("  and an old state that does not say which release", VersionJump.outside(new JSONObject().put("phase", "too-many-rounds"), nothing, runs.apply("15.2-RELEASE", false)).equals("finished"));
        check("still whole on the old release, and freebsd-update holds something else: not begun", stopped);
        check("  not before the restart, nor while freebsd-update has something of it left, nor when the system cannot be read",
                VersionJump.outside(state.apply("awaiting-reboot", 0), nothing, runs.apply("15.2-RELEASE", true)).isEmpty()
                        && VersionJump.outside(state.apply("installing", 0), begun, runs.apply("15.2-RELEASE", false)).isEmpty()
                        && VersionJump.outside(state.apply("installing", 0), nothing, JSONObject::new).isEmpty());
        check("  nor with a new kernel under the old programs: that is half way", VersionJump.outside(state.apply("installing", 0), nothing,
                () -> new JSONObject().put("userland", "15.1-RELEASE-p8").put("kernel", "15.2-RELEASE").put("restartNeeded", false)).isEmpty());
        check("  and nobody asks the system for a jump that is finished, or only prepared", VersionJump.outside(state.apply("finished", 0), nothing, () -> { throw new IllegalStateException(); }).isEmpty()
                && VersionJump.outside(state.apply("prepared", 0), nothing, () -> { throw new IllegalStateException(); }).isEmpty());

        // "Continue" without the release downloaded: refused with what to do, never "finished" (23/12/2026).
        java.util.function.Supplier<String> on151 = () -> "15.1-RELEASE-p8";
        JSONObject none = new JSONObject();
        String why = VersionJump.nothingToInstall(none, "15.2", () -> false, on151);
        check("the release not downloaded: said, with the command and where the server is", why != null
                && why.contains("freebsd-update -r 15.2-RELEASE upgrade") && why.contains("15.1-RELEASE-p8"));
        check("  also when the page does not say which: the state's, or the newest there is",
                String.valueOf(VersionJump.nothingToInstall(new JSONObject().put("phase", "prepared").put("target", "15.2"), "", () -> false, on151)).contains("-r 15.2-RELEASE")
                        && String.valueOf(VersionJump.nothingToInstall(none, "", () -> false, on151)).contains("-r 15."));
        check("  after a jump that is finished, the next one too", String.valueOf(VersionJump.nothingToInstall(
                new JSONObject().put("phase", "finished").put("target", "15.2"), "15.3", () -> false, () -> "15.2-RELEASE")).contains("-r 15.3-RELEASE"));
        check("  not with the release here, nor for a jump already begun, nor on that release",
                VersionJump.nothingToInstall(none, "15.2", () -> true, () -> { throw new IllegalStateException(); }) == null
                        && VersionJump.nothingToInstall(state.apply("installing", 0), "15.2", () -> false, () -> { throw new IllegalStateException(); }) == null
                        && VersionJump.nothingToInstall(none, "15.2", () -> false, () -> "15.2-RELEASE") == null);
        check("the end is only on the new release", VersionJump.behind("15.1-RELEASE-p8", "15.2") && VersionJump.behind("14.4-RELEASE", "15.1-RELEASE")
                && !VersionJump.behind("15.2-RELEASE", "15.2") && !VersionJump.behind("15.3-RELEASE", "15.2") && !VersionJump.behind("", "15.2") && !VersionJump.behind("15.1-RELEASE", ""));
        check("a \"finished\" of a panel of before, with the server still on the old release, is not the end",
                VersionJump.falseEnd(state.apply("finished", 0), "15.1-RELEASE-p8") && !VersionJump.falseEnd(state.apply("finished", 0), "15.2-RELEASE")
                        && !VersionJump.falseEnd(state.apply("finished", 0), "") && !VersionJump.falseEnd(state.apply("installing", 0), "15.1-RELEASE-p8"));

        // Is there an upgrade to that release to finish? Only one freebsd-update began.
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("jump-begun"), wasDir = OsPatchSteps.workDir;
        OsPatchSteps.workDir = dir;
        try {
            java.nio.file.Path pending = java.nio.file.Files.createDirectories(FreebsdHalfway.pending());
            java.nio.file.Files.writeString(dir.resolve("tag"), "freebsd-update|arm64|15.2-RELEASE|1|abc|1790000000\n");
            check("patches downloaded, no release begun: nothing to finish", !VersionJump.begun("15.2"));
            java.nio.file.Files.createFile(pending.resolve("kernelfirst"));
            check("stopped before its kernel was whole: to finish, if it is that release", VersionJump.begun("15.2") && VersionJump.begun("15.2-RELEASE") && !VersionJump.begun("15.3") && !VersionJump.begun(""));
            check("  the kernel stopped halfway is finished before any restart, whatever the phase", VersionJump.kernelHalfway(state.apply("installing", 0))
                    && VersionJump.kernelHalfway(state.apply("needs-rebuild", 0)) && !VersionJump.kernelHalfway(state.apply("awaiting-reboot", 0))
                    && !VersionJump.kernelHalfway(state.apply("prepared", 0)) && !VersionJump.kernelHalfway(new JSONObject()));
            check("  after a jump that is finished, a newer release downloaded is another jump", VersionJump.anotherJump(state.apply("finished", 0), "15.1-RELEASE-p8")
                    && !VersionJump.anotherJump(state.apply("finished", 0), "15.2-RELEASE") && !VersionJump.anotherJump(state.apply("installing", 0), "15.1-RELEASE-p8"));
            java.nio.file.Files.createFile(pending.resolve("kerneldone"));
            check("its kernel installed: to finish", VersionJump.begun("15.2") && VersionJump.begun(""));
        } finally {
            OsPatchSteps.workDir = wasDir;
            try (var files = java.nio.file.Files.walk(dir)) {
                for (java.nio.file.Path f : files.sorted(java.util.Comparator.reverseOrder()).toList()) java.nio.file.Files.delete(f);
            }
        }

        System.out.println(failed == 0 ? "VersionJumpStateTest: all passed" : "VersionJumpStateTest: " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
