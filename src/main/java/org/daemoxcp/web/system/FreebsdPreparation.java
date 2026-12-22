package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.SystemStatus.Result;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.daemoxcp.web.system.SystemStatus.run;

/**
 * The preparation of a release upgrade: what is copied, checked and downloaded before the person's steps.
 *
 * <p>Split out of {@link SystemUpgrade} (CLASS-SPLIT.md, stage 4).
 */
public final class FreebsdPreparation {

    private FreebsdPreparation() {}

    /**
     * The command that makes the copy's folder: root's only, it and the folder of the copies (security review
     * 01/12/2026, F10). Under umask 077 the folders mkdir -p makes are 0700 too, and chmod closes them if they were
     * there already. {@code dir} is BACKUP_FOLDER plus a time read as digits.
     */
    static String folderCommand(String dir) {
        return "umask 077 && mkdir -p -m 700 " + dir + " && chmod 700 " + SystemUpgrade.BACKUP_FOLDER + " " + dir;
    }

    /** The command that copies /etc there: under umask 077 and 0600 after, as it holds master.passwd and the host's keys. */
    static String copyCommand(String dir) {
        return "umask 077 && tar -cf " + dir + "/etc.tar -C /etc . 2>&1 && chmod 600 " + dir + "/etc.tar";
    }

    /**
     * Prepares the upgrade: copy of /etc, inventory, verified boot environment, pending patches.
     *
     * <p>Everything it writes is reversible, and the way back is created <strong>and
     * checked</strong> before touching the system: creating the escape route and not verifying
     * it is like not having it.
     *
     * <p>It must run in a background job: {@code freebsd-update fetch} downloads and can take
     * longer than the proxy's limit.
     */
    public static JSONObject preparation(SystemUpgrade.JobLog reg, String target) {
        JSONObject r = new JSONObject();
        final int TOTAL = 5;
        // The version goes into the boot environment's name, in "bectl create" through sh -c: N.N only, as instructions()
        // checks it. Before, only a find() of "^N.N" was there, and "15.1;id" passed (stage 4 of the privilege separation).
        if (!FreebsdRelease.validTarget(target)) return r.put("success", false).put("error", I18n.tr("server.os.publication.1"));
        try {
            // --- 1. do not start if the preflight blocks ---
            reg.progress(1, TOTAL);
            reg.write(I18n.tr("server.os.preparation.1", java.util.Map.of("target", String.valueOf(target))));
            reg.write("");
            reg.write(I18n.tr("server.os.preparation.2", java.util.Map.of("total", String.valueOf(TOTAL))));
            JSONObject pf = FreebsdRelease.preflight(target);
            if (!pf.optBoolean("canProceed", false)) {
                JSONArray c = pf.optJSONArray("checkList");
                for (int i = 0; c != null && i < c.length(); i++) {
                    JSONObject o = c.getJSONObject(i);
                    if ("block".equals(o.optString("level")))
                        reg.write("  [" + I18n.tr("server.os.blocks") + "] " + o.optString("title") + ": " + o.optString("detail"));
                }
                reg.write(I18n.tr("server.os.preparation.3"));
                return r.put("success", false).put("error", I18n.tr("server.os.preparation.4"));
            }
            reg.write("  " + pf.optString("currentValue") + " -> " + target + "   ("
                    + I18n.tr("server.os.jumpAbi", java.util.Map.of("dir", String.valueOf(I18n.tr("sysPage.dir." + pf.optString("direction"))), "abi", String.valueOf(pf.optString("abi")))) + ")");

            String ts = run("date '+%Y%m%d-%H%M%S'", 15).output().trim();
            if (!ts.matches("[0-9]{8}-[0-9]{6}"))
                throw new IllegalStateException("cannot read the system date");
            String dir = SystemUpgrade.BACKUP_FOLDER + "/" + ts;
            r.put("folder", dir);
            // Root's only (security review 01/12/2026, F10): the copy of /etc holds master.passwd and the SSH host's
            // private keys. Made under umask 077, the folders 0700 and etc.tar 0600; UpgradeCopies closes the older ones.
            if (!run(folderCommand(dir), 20).succeeded())
                throw new IllegalStateException("cannot create " + dir);

            // --- 2. copy of /etc and inventory ---
            reg.progress(2, TOTAL);
            reg.write("");
            reg.write(I18n.tr("server.os.preparation.5", java.util.Map.of("total", String.valueOf(TOTAL), "dir", String.valueOf(dir))));
            // tar's errors are NOT thrown away: they are the only thing that says WHICH file
            // was not read. Before, they ended up in /dev/null and only "it failed" was left.
            Result copy = run(copyCommand(dir), 600);
            if (!copy.output().isEmpty()) reg.write(copy.output());
            if (!copy.succeeded())
                throw new IllegalStateException("the copy of /etc failed (code "
                        + copy.exitCode() + "). Above is what tar wrote: it shows "
                        + "which file it could not read.");
            long entries = -1;
            try { entries = Long.parseLong(run("tar -tf " + dir + "/etc.tar 2>/dev/null | wc -l", 120)
                    .output().trim()); } catch (Exception ignored) { }
            // A copy is validated by reading it back, not by trusting tar's exit code.
            if (entries < 50)
                throw new IllegalStateException("the copy of /etc holds only " + entries
                        + " entries: not credible, stopping without touching anything else");
            reg.write("  /etc -> " + dir + "/etc.tar  (" + I18n.tr("server.os.etcEntries", java.util.Map.of("n", String.valueOf(entries))) + ")");

            run("pkg query '%n %v' > " + dir + "/packages.txt 2>/dev/null", 120);
            run("freebsd-version -kru > " + dir + "/version.txt 2>/dev/null", 30);
            run("bectl list > " + dir + "/environments-before.txt 2>&1", 30);
            JSONArray services = pf.optJSONArray("services");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; services != null && i < services.length(); i++) {
                JSONObject s2 = services.getJSONObject(i);
                sb.append(s2.optString("name")).append(' ')
                  .append(s2.optBoolean("active") ? "active" : "stopped").append('\n');
            }
            java.nio.file.Files.writeString(java.nio.file.Path.of(dir + "/services-before.txt"), sb.toString());
            r.put("services", services);
            reg.write(I18n.tr("server.os.preparation.8"));
            reg.write("  " + I18n.tr("server.os.servicesNoted", java.util.Map.of("list", String.valueOf(sb.toString().replace("\n", "  ").trim()))));

            // --- 3. the boot environment, created AND verified ---
            reg.progress(3, TOTAL);
            reg.write("");
            reg.write(I18n.tr("server.os.preparation.9", java.util.Map.of("total", String.valueOf(TOTAL))));
            String beName = "before-jump-" + target.replace('.', '-') + "-" + ts;
            r.put("environment", beName);
            if (!SystemUpgrade.step(reg, "bectl create", "bectl create " + beName + " 2>&1", 300, c -> c == 0))
                throw new IllegalStateException("bectl create failed: without a boot environment "
                        + "there is no way back, so stopping here");
            // The test that matters: the environment EXISTS in the list. Creating it and
            // not checking it is like not having it.
            Result list = run("bectl list 2>&1", 30);
            reg.write("$ bectl list");
            reg.write(list.output());
            // The name compared whole (BootEnvironments): until 18/12/2026 a line that began with it passed, so another
            // boot environment whose name starts with this one would have been taken for the way back.
            if (!BootEnvironments.exists(beName))
                throw new IllegalStateException("bectl create exited with 0 but the environment " + beName
                        + " does NOT appear in bectl list: no way back, stopping");
            reg.write(I18n.tr("server.os.preparation.12", java.util.Map.of("beName", String.valueOf(beName))));
            String wayBack = "bectl activate " + beName + " && shutdown -r now";
            r.put("backCommand", wayBack);
            reg.write(I18n.tr("server.os.preparation.13", java.util.Map.of("wayBack", String.valueOf(wayBack))));

            // --- 4. outstanding patches ---
            reg.progress(4, TOTAL);
            reg.write("");
            reg.write(I18n.tr("server.os.preparation.14", java.util.Map.of("total", String.valueOf(TOTAL))));
            JSONObject patch = FreebsdPatches.applyPatch(reg, wayBack);
            r.put("patch", patch);

            // --- 5. what changed ---
            reg.progress(5, TOTAL);
            reg.write("");
            reg.write(I18n.tr("server.os.preparation.15", java.util.Map.of("total", String.valueOf(TOTAL))));
            JSONObject after = SystemStatus.version();
            r.put("versionAfter", after);
            reg.write("  " + I18n.tr("server.os.kernelState", java.util.Map.of("inst", String.valueOf(after.optString("kernelInstalled")), "run", String.valueOf(after.optString("kernelRunning")), "u", String.valueOf(after.optString("userland")))));
            if (after.optBoolean("restartNeeded")) {
                reg.write(I18n.tr("server.os.preparation.16"));
                reg.write(I18n.tr("server.os.preparation.17"));
                r.put("restartNeeded", true);
            }
            reg.write("");
            reg.write(I18n.tr("server.os.preparation.18"));
            reg.write(I18n.tr("server.os.copiesIn", java.util.Map.of("dir", String.valueOf(dir))));
            reg.write(I18n.tr("server.os.preparation.19", java.util.Map.of("wayBack", String.valueOf(wayBack))));
            reg.write(I18n.tr("server.os.preparation.20"));
            reg.write(I18n.tr("server.os.preparation.21"));
            return r.put("success", true);
        } catch (Exception e) {
            reg.write("");
            reg.write(I18n.tr("server.os.preparation.22", java.util.Map.of("message", String.valueOf(e.getMessage()))));
            return r.put("success", false).put("error", String.valueOf(e.getMessage()));
        }
    }
}
