package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.SystemStatus.Result;
import org.json.JSONObject;
import static org.daemoxcp.web.system.SystemStatus.run;

/**
 * FreeBSD's patches of the same release, applied, with or without a way back (what they would change is read by
 * "Check for updates" and FreeBSD's row of the Updates page since UPDATES-LIKE-MAIL.md stage 5).
 *
 * <p>Split out of {@link SystemUpgrade} (CLASS-SPLIT.md, stage 4).
 */
public final class FreebsdPatches {

    private FreebsdPatches() {}

    // ================= BASE SYSTEM PATCHES =================

    /**
     * Brings the base system to the latest patch level.
     *
     * <p>A single function, called both by the release upgrade preparation and by the
     * button that applies only the patches: two copies of the same command diverge, and the
     * one looked at less falls behind.
     *
     * <p>Three things come from the freebsd-update(8) manual of this system, and without them
     * it would not work from a detached process:
     * <ul>
     *   <li>{@code PAGER=cat} — by default the reports go through {@code less}, which waits for
     *       a key that will never arrive here;</li>
     *   <li>{@code --not-running-from-cron} — the manual gives it precisely for scripts
     *       without a terminal;</li>
     *   <li>{@code updatesready} and {@code install} exit with <strong>2</strong> when there is
     *       nothing to install: it is an answer, not a failure.</li>
     * </ul>
     *
     * @param wayBack the command to go back, already prepared by the caller, or an empty
     *                string: it is repeated in the log if something goes wrong
     */
    public static JSONObject applyPatch(SystemUpgrade.JobLog reg, String wayBack) {
        JSONObject r = new JSONObject();
        String base = "env PAGER=cat freebsd-update --not-running-from-cron";

        JSONObject before = SystemStatus.patchLevel();
        r.put("levelBefore", before.optString("level"));
        reg.write("  " + I18n.tr("server.os.startLevel", java.util.Map.of("l", String.valueOf(before.optString("level")))));

        boolean downloaded = SystemUpgrade.step(reg, "fetch", base + " fetch 2>&1", 1800, c -> c == 0);
        r.put("downloaded", downloaded);
        if (!downloaded) {
            reg.write(I18n.tr("server.os.applyPatch.1"));
            return r.put("success", false).put("installedPackages", false)
                    .put("error", I18n.tr("server.os.applyPatch.2"));
        }

        Result ready = run(base + " updatesready 2>&1", 120);
        reg.write("$ freebsd-update updatesready   -> " + I18n.tr("server.os.code", java.util.Map.of("c", String.valueOf(ready.exitCode()))));
        if (!ready.output().isEmpty()) reg.write(ready.output());
        if (ready.exitCode() == 2) {
            reg.write(I18n.tr("server.os.applyPatch.3"));
            return r.put("success", true).put("installedPackages", false)
                    .put("note", I18n.tr("server.os.applyPatch.4"));
        }

        boolean ok = SystemUpgrade.step(reg, "install", base + " install 2>&1", 1800, c -> c == 0 || c == 2);
        r.put("installedPackages", ok);
        if (!ok) {
            reg.write(I18n.tr("server.os.applyPatch.5"));
            if (!wayBack.isEmpty()) reg.write(I18n.tr("server.os.applyPatch.6", java.util.Map.of("wayBack", String.valueOf(wayBack))));
            reg.write(I18n.tr("server.os.applyPatch.7"));
            reg.write("    freebsd-update rollback");
            return r.put("success", false).put("error", I18n.tr("server.os.applyPatch.8"));
        }

        // The verdict is not read from the exit code: the level is read again.
        JSONObject after = SystemStatus.patchLevel();
        r.put("levelAfter", after.optString("level"));
        reg.write("  " + I18n.tr("server.os.levelAfter", java.util.Map.of("l", String.valueOf(after.optString("level"))))
                + (before.optString("level").equals(after.optString("level"))
                   ? "  (" + I18n.tr("server.os.levelUnchanged") + ")" : ""));

        JSONObject v = SystemStatus.version();
        boolean reboot = v.optBoolean("restartNeeded");
        r.put("restartNeeded", reboot);
        if (reboot) {
            reg.write("  " + v.optString("restartNote"));
            reg.write(I18n.tr("server.os.applyPatch.9"));
        }
        reg.write(I18n.tr("server.os.applyPatch.10"));
        return r.put("success", true);
    }

}
