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

    public static void main(String[] args) {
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
                VersionJump.JUMP_HALF_WAY.equals(java.util.Set.of("awaiting-reboot", "needs-rebuild", "too-many-rounds")));
        check("a prepared jump: its boot environment in bectl list -H",
                VersionJump.hasPreparedJump("default\tNR\t/\t4.2G\t2026-10-12 02:01\nbefore-jump-15-2-20261128-180000\t-\t-\t20M\t2026-11-28 18:00\n"));
        check("no prepared jump: only the system, freebsd-update's and the panel's other boot environments",
                !VersionJump.hasPreparedJump("default\tNR\t/\t4.2G\t-\n15.1-RELEASE_2026-11-24_153742\t-\t-\t854M\t-\n"
                        + "before-patches-20261128-180059\t-\t-\t1M\t-\nbefore-panel-upgrade-2026-11-28-165933\t-\t-\t17M\t-\n"));
        check("  nor a name that only contains it", !VersionJump.hasPreparedJump("old-before-jump-x\t-\t-\t1M\t-\n") && !VersionJump.hasPreparedJump(null));

        System.out.println(failed == 0 ? "VersionJumpStateTest: all passed" : "VersionJumpStateTest: " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
