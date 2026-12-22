package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.SystemStatus.Result;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.daemoxcp.web.system.SystemStatus.run;

/**
 * The server's restart: scheduled in some minutes, refused and why, cancelled.
 *
 * <p>Split out of {@link SystemUpgrade} (CLASS-SPLIT.md, stage 4).
 */
public final class ServerReboot {

    private ServerReboot() {}


    // ================= SERVER RESTART =================

    /** A command's absolute path: from rc.d the PATH does not have everything. */
    private static String commandPath(String name, String... candidates) {
        Result e = run("command -v " + name + " 2>/dev/null", 10);
        if (e.succeeded() && !e.isEmpty()) return e.output().trim();
        for (String c : candidates) if (run("test -x " + c, 10).succeeded()) return c;
        return "";
    }

    /**
     * Reboots the server, or (with {@code run=false}) only says what would happen.
     *
     * <p>Three refusals, and none of them is generic caution:
     * <ul>
     *   <li><strong>Without automatic start, no reboot.</strong> The panel would stay
     *       down and would have to be started again from SSH — which is exactly what you cannot
     *       do if you are rebooting from the panel.</li>
     *   <li><strong>If {@code /var/run/noshutdown} exists</strong>, shutdown(8) says that it "exits
     *       without executing any action on the system". Someone put it there to prevent
     *       reboots: the panel says so and stops, instead of running over it with {@code -f}.</li>
     *   <li><strong>If it does not find shutdown or daemon</strong>, it does not try to guess.</li>
     * </ul>
     *
     * <p>The command starts <em>detached</em>: {@code shutdown -r +N} does not return until it is
     * time, and an HTTP request that waited would time out. And the proof that it was scheduled
     * is <strong>not</strong> the exit code of {@code daemon}, which exits successfully
     * anyway: it is that the {@code shutdown} process <em>exists</em>.
     */
    public static JSONObject reboot(boolean run, int minutes) {
        JSONObject r = new JSONObject();
        try {
            if (minutes < 0 || minutes > 60) minutes = 1;
            r.put("minutes", minutes);

            JSONObject v = SystemStatus.version();
            r.put("version", v);
            if (v.optBoolean("restartNeeded"))
                r.put("reason", v.optString("restartNote"));

            // 1. does the panel come back up by itself?
            JSONObject panel = RcService.status();
            boolean rcOk = panel.optBoolean("exists") && panel.optBoolean("on");
            r.put("panel", panel).put("rcActive", rcOk).put("rcTried", panel.optBoolean("tried"));

            // 2. what stops
            JSONArray services = new JSONArray();
            for (String[] sv : SystemUpgrade.SERVICES) {
                if (!run("test -f /usr/local/etc/rc.d/" + sv[0] + " -o -f /etc/rc.d/" + sv[0], 10).succeeded())
                    continue;
                if (run("service " + sv[0] + " status >/dev/null 2>&1", 20).succeeded())
                    services.put(new JSONObject().put("name", sv[0]).put("description", I18n.tr(sv[1])));
            }
            r.put("services", services);
            r.put("effect", I18n.tr("server.os.reboot.1", java.util.Map.of("length", String.valueOf(services.length()))));

            // 3. is there something that prevents the shutdown?
            boolean noshutdown = run("test -f /var/run/noshutdown", 10).succeeded();
            r.put("noshutdown", noshutdown);

            // 4. is one already scheduled?
            String pending = run(RestartLock.PGREP + " 2>/dev/null | head -1", 20).output().trim();
            r.put("alreadyScheduled", pending);
            if (pending.matches("[0-9]{1,7}"))
                r.put("pendingCommand", run("ps -o command= -p " + pending + " 2>/dev/null", 20).output().trim());
            // The newest one now: the proof below is a NEWER process, not the one that was already there.
            String newestBefore = run(RestartLock.PGREP_NEWEST + " 2>/dev/null", 20).output().trim();

            // 5. a job running would be cut off halfway: as long as there is one, no restart (RunningWork).
            String busy = RunningWork.first();
            if (busy != null)
                r.put("busy", busy).put("busyNote", I18n.tr("server.restartLock.busy", java.util.Map.of("what", busy)));

            String shutdown = commandPath("shutdown", "/sbin/shutdown", "/usr/sbin/shutdown");
            String daemon = commandPath("daemon", "/usr/sbin/daemon", "/sbin/daemon");
            r.put("shutdownPath", shutdown.isEmpty() ? I18n.tr("server.os.reboot.2") : shutdown)
             .put("daemonPath", daemon.isEmpty() ? I18n.tr("server.os.reboot.2") : daemon);

            if (!run) return r.put("success", true).put("executed", false);

            // ---- from here on we act ----
            String refusal = refusalReason(rcOk, noshutdown, !shutdown.isEmpty(), !daemon.isEmpty());
            if (!refusal.isEmpty())
                return r.put("success", false).put("executed", false)
                        .put("refusalReason", refusal).put("error", explainRefusal(refusal));
            if (busy != null)
                return r.put("success", false).put("executed", false).put("error", r.getString("busyNote"));

            String log = "/var/db/" + Product.SLUG + "/reboot.log";
            run("mkdir -p /var/db/" + Product.SLUG, 20);
            run("rm -f " + log, 15);
            // Detached, and with the output to a file: if shutdown refuses, the reason must stay
            // written somewhere. Sending it to /dev/null would mean that a reboot that did not
            // happen has no explanation at all.
            run(daemon + " -f -o " + log + " " + shutdown + " -r +" + minutes
                    + " 'Restart requested by " + Product.NAME + "'", 30);

            // The proof: daemon exits with success anyway, so that says nothing. What counts
            // is that the shutdown process EXISTS: a new one, when another was already scheduled.
            run("sleep 2", 15);
            String pid = run(RestartLock.PGREP_NEWEST + " 2>/dev/null", 20).output().trim();
            String output = run("cat " + log + " 2>/dev/null", 20).output().trim();
            r.put("output", output);
            if (!pid.matches("[0-9]{1,7}") || pid.equals(newestBefore)) {
                return r.put("success", false).put("executed", false)
                        .put("error", I18n.tr("server.os.rb.notScheduled")
                            + "  " + (output.isEmpty() ? I18n.tr("server.os.rb.silent")
                                                : I18n.tr("server.os.rb.wrote", java.util.Map.of("out", String.valueOf(output)))));
            }
            // Until the machine comes back the panel changes nothing (RestartLock): from now on.
            RestartLock.record(pid, System.currentTimeMillis() + minutes * 60_000L);
            return r.put("success", true).put("executed", true).put("pid", pid)
                    .put("note", minutes == 1
                        ? I18n.tr("server.os.rb.scheduled.one", java.util.Map.of("pid", String.valueOf(pid)))
                        : I18n.tr("server.os.rb.scheduled.other", java.util.Map.of("n", String.valueOf(minutes), "pid", String.valueOf(pid))));
        } catch (Exception e) {
            return r.put("success", false).put("error", String.valueOf(e.getMessage()));
        }
    }

    /**
     * Can it reboot? Returns the identifier of the reason why NOT, or an empty string.
     *
     * <p>It is a function of its own because that way it can be tested: how those
     * four conditions are found out depends on absolute FreeBSD paths, but the decision drawn
     * from them does not. And the decision is what counts: it is the only point of the panel
     * that can leave the server unreachable.
     */
    static String refusalReason(boolean rcOk, boolean noshutdown,
                                boolean shutdownFound, boolean daemonFound) {
        if (!rcOk) return "rc";
        if (noshutdown) return "noshutdown";
        if (!shutdownFound) return "shutdown";
        if (!daemonFound) return "daemon";
        return "";
    }

    static String explainRefusal(String reason) {
        return switch (reason) {
            case "rc" -> I18n.tr("server.os.rb.noRc");
            case "noshutdown" -> I18n.tr("server.os.rb.noshutdown");
            case "shutdown" -> I18n.tr("server.os.rb.noShutdownCmd");
            case "daemon" -> I18n.tr("server.os.rb.noDaemon");
            default -> "";
        };
    }

    /**
     * Cancels a scheduled reboot.
     *
     * <p>shutdown(8): "A scheduled shutdown can be canceled by killing the shutdown process (a
     * SIGTERM should suffice)". The proof that it is cancelled is not the exit code of
     * {@code kill}, but that the process is no longer there.
     */
    public static JSONObject cancelReboot() {
        JSONObject r = new JSONObject();
        try {
            // Every one: a restart scheduled twice (from the panel and from SSH) is cancelled only when none is left.
            String[] pids = run(RestartLock.PGREP + " 2>/dev/null", 20).output().trim().split("\\s+");
            String pid = pids[0];
            if (!pid.matches("[0-9]{1,7}"))
                return r.put("success", true).put("wasThere", false)
                        .put("note", I18n.tr("server.os.cancelReboot.1"));
            String command = run("ps -o command= -p " + pid + " 2>/dev/null", 20).output().trim();
            for (String p : pids)
                if (p.matches("[0-9]{1,7}")) run("kill " + p, 20);
            run("sleep 1", 10);
            String stillScheduled = run(RestartLock.PGREP + " 2>/dev/null | head -1", 20).output().trim();
            boolean cleared = stillScheduled.isEmpty();
            if (cleared) RestartLock.cleared(); else RestartLock.forget();
            return r.put("success", cleared).put("wasThere", true).put("pid", pid).put("command", command)
                    .put("note", cleared
                        ? I18n.tr("server.os.cancelReboot.2", java.util.Map.of("pid", String.valueOf(pid), "command", String.valueOf(command)))
                        : I18n.tr("server.os.cancelReboot.3", java.util.Map.of("stillScheduled", String.valueOf(stillScheduled), "stillScheduled2", String.valueOf(stillScheduled))))
                    .put("error", cleared ? "" : I18n.tr("server.os.cancelReboot.4"));
        } catch (Exception e) {
            return r.put("success", false).put("error", String.valueOf(e.getMessage()));
        }
    }
}
