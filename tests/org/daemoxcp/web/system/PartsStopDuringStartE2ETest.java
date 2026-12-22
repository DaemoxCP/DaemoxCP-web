package org.daemoxcp.web.system;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * A stop of the panel while it starts never leaves its work part or its web part running alone. DaemoxCP Mail found it
 * on its VM on 16/12/2026 (#366): an update going back stopped the new panel a second after its start, while the root
 * part waited for the web part to answer; the root part stopped the web part only once it answered, so the web part
 * stayed on the panel's port with its daemon(8) ready to restart it. The web panel registered both of its parts' stops
 * the same way, only once each answered.
 *
 *  1. Stopped as soon as the root part runs, before any part is launched: nothing of the panel stays.
 *  2. Stopped once the work part's supervisor is there, before the root part says it answers: no work part stays.
 *  3. Stopped once the web part's supervisor is there, before the root part says it answers: no part stays, the port
 *     free.
 *  4. The stop at shutdown waits for a web part launched a moment before, whose supervisor writes its pidfile only
 *     after daemon(8) returned: a daemon(8) of the web part's user and title, started two seconds after the stop
 *     began, is waited for and stopped (the root part's own stopAtShutdown, the panel stopped meanwhile).
 *  5. The panel started again answers, both parts separated, as before the test.
 *
 * Each stop is "service daemoxcp_web stop", as an update's way back and an administrator do. Only on the VM, as root,
 * with the panel running separated (otherwise exit 2): it stops and starts the panel.
 *   java -De2e.vm=yes -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PartsStopDuringStartE2ETest
 */
public class PartsStopDuringStartE2ETest {

    static int failed = 0;
    static final Path LOG = Path.of("/var/db/daemoxcp-web/panel.log");
    static final Path ROOT_PID = Path.of("/var/run/daemoxcp_web.pid");
    static final String STARTED = "the web part answers on port";
    static final String WORK_STARTED = "Panel work part started as";
    static final String WEB_STARTED = "Panel web part started as";
    static final String PORT = "2096";

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        byte[] out = p.getInputStream().readAllBytes();
        if (!p.waitFor(180, TimeUnit.SECONDS)) p.destroyForcibly();
        return new String(out, StandardCharsets.UTF_8).trim();
    }

    static int pidIn(Path f) {
        try {
            String s = Files.readString(f).trim();
            return s.matches("[0-9]{1,10}") ? Integer.parseInt(s) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /** The pids of every web part of the panel (java ... --web-part run by daemoxcp_web), however started. */
    static String webParts() throws Exception {
        return run("pgrep", "-u", PanelSeparation.USER, "-f", "--", "--web-part").replace('\n', ' ');
    }

    /** The pids of every work part of the panel (java ... --work-part run by daemoxcp_work), however started. */
    static String workParts() throws Exception {
        return run("pgrep", "-u", WorkPart.USER, "-f", "--", "--work-part").replace('\n', ' ');
    }

    static boolean portFree() throws Exception {
        return run("sockstat", "-4", "-6", "-l", "-P", "tcp", "-p", PORT, "-q").isEmpty();
    }

    /** Nothing of either part: no supervisor, no java of a part, the panel's port free. */
    static boolean nothingLeft() throws Exception {
        return PanelSeparation.supervisor() <= 0 && WorkPart.supervisor() <= 0 && webParts().isEmpty() && workParts().isEmpty() && portFree();
    }

    static String left() throws Exception {
        return "web supervisor " + PanelSeparation.supervisor() + ", work supervisor " + WorkPart.supervisor() + ", web parts ["
                + webParts() + "], work parts [" + workParts() + "], port " + PORT + (portFree() ? " free" : " taken");
    }

    static long logLines() throws Exception {
        try (var lines = Files.lines(LOG, StandardCharsets.ISO_8859_1)) {
            return lines.count();
        }
    }

    static String logSince(long line) throws Exception {
        try (var lines = Files.lines(LOG, StandardCharsets.ISO_8859_1)) {
            return String.join("\n", lines.skip(line).toList());
        }
    }

    /** A part left by a failed check: stopped by its exact pids, so that the machine ends as it began. */
    static void clearLeftover() throws Exception {
        for (int s : new int[] {PanelSeparation.supervisor(), WorkPart.supervisor()})
            if (s > 0) run("kill", "-TERM", String.valueOf(s));
        for (int i = 0; i < 40 && (PanelSeparation.supervisor() > 0 || WorkPart.supervisor() > 0
                || !webParts().isEmpty() || !workParts().isEmpty()); i++) Thread.sleep(500);
        for (String pid : (webParts() + " " + workParts()).split(" ")) if (pid.matches("[0-9]{1,10}")) run("kill", "-KILL", pid);
    }

    /** Starts the panel and waits for its "started" line and the web part on the port. */
    static boolean startAndWait() throws Exception {
        long from = logLines();
        run("service", "daemoxcp_web", "start");
        for (int i = 0; i < 300; i++) {
            Thread.sleep(1000);
            if (logSince(from).contains(STARTED) && !portFree()) return true;
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        if (!"yes".equals(System.getProperty("e2e.vm"))) {
            System.out.println("Without -De2e.vm=yes this test does nothing: it stops and starts the panel.");
            return;
        }
        if (!"root".equals(System.getProperty("user.name")) || !Files.isRegularFile(Path.of("/usr/local/etc/rc.d/daemoxcp_web"))
                || !run("service", "daemoxcp_web", "status").contains("is running") || PanelSeparation.supervisor() <= 0
                || WorkPart.supervisor() <= 0) {
            System.out.println("This test needs root and the panel running separated (both parts' supervisors): not here.");
            System.exit(2);
        }

        try {
            stops();
        } finally {
            // Whatever happened above, the panel ends running, and nothing of a part left alone.
            if (!run("service", "daemoxcp_web", "status").contains("is running")) {
                clearLeftover();
                System.out.println("== 5. Started again ==");
                check("the panel starts and answers", startAndWait());
                check("separated, as before the test: both parts' supervisors", PanelSeparation.supervisor() > 0 && WorkPart.supervisor() > 0);
            }
        }
        System.out.println(failed == 0 ? "\nALL PASSED" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    static void stops() throws Exception {
        System.out.println("== 1. Stopped as soon as the root part runs ==");
        run("service", "daemoxcp_web", "stop");
        check("the panel stopped for the test: nothing of either part (" + left() + ")", nothingLeft());
        int webBefore = pidIn(PanelSeparation.supervisorPid()), workBefore = pidIn(WorkPart.supervisorPid());
        run("service", "daemoxcp_web", "start");
        int root = -1;
        for (int i = 0; i < 100 && root <= 0; i++) { root = pidIn(ROOT_PID); if (root <= 0) Thread.sleep(50); }
        check("the root part runs (pid " + root + ")", root > 0);
        run("service", "daemoxcp_web", "stop");
        Thread.sleep(3000);
        check("after the stop: nothing of either part (" + left() + ")", nothingLeft());
        clearLeftover();

        System.out.println("== 2. Stopped while the root part waits for the work part ==");
        long from = logLines();
        run("service", "daemoxcp_web", "start");
        int sup = -1;
        for (int i = 0; i < 2400 && sup <= 0; i++) {
            int s = WorkPart.supervisor();
            if (s > 0 && s != workBefore) sup = s;
            else Thread.sleep(25);
        }
        boolean inTheWindow = sup > 0 && !logSince(from).contains(WORK_STARTED);
        check("the work part's supervisor is there (pid " + sup + ") and the root part has not said it answers yet", inTheWindow);
        run("service", "daemoxcp_web", "stop");
        Thread.sleep(3000);
        check("after the stop: nothing of either part (" + left() + ")", nothingLeft());
        workBefore = sup;
        clearLeftover();

        System.out.println("== 3. Stopped while the root part waits for the web part ==");
        from = logLines();
        run("service", "daemoxcp_web", "start");
        sup = -1;
        for (int i = 0; i < 4800 && sup <= 0; i++) {
            int s = PanelSeparation.supervisor();
            if (s > 0 && s != webBefore) sup = s;
            else Thread.sleep(25);
        }
        inTheWindow = sup > 0 && !logSince(from).contains(WEB_STARTED);
        check("the web part's supervisor is there (pid " + sup + ") and the root part has not said it answers yet", inTheWindow);
        run("service", "daemoxcp_web", "stop");
        Thread.sleep(3000);
        check("after the stop: nothing of either part (" + left() + ")", nothingLeft());
        clearLeftover();

        System.out.println("== 4. The stop at shutdown waits for a web part launched a moment before ==");
        run("service", "daemoxcp_web", "stop");
        clearLeftover();
        Path saved = PanelSeparation.runDir;
        Path dir = Files.createTempDirectory(Path.of("/var/tmp"), "stop-at-shutdown.");
        // The web part's folder of its own user, as the panel makes it: its supervisor writes its pidfiles there.
        Path web = Files.createDirectories(dir.resolve("web"));
        Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx--x--x"));
        run("chown", PanelSeparation.USER + ":" + PanelSeparation.GROUP, web.toString());
        Path pidFile = dir.resolve("web").resolve("web-supervisor.pid"), childFile = dir.resolve("web").resolve("web.pid");
        PanelSeparation.runDir = dir;
        // The pids of what this test starts, read by the thread that starts it (the stop removes the pidfiles).
        java.util.concurrent.atomic.AtomicInteger lateSupervisor = new java.util.concurrent.atomic.AtomicInteger(-1);
        java.util.concurrent.atomic.AtomicInteger lateChild = new java.util.concurrent.atomic.AtomicInteger(-1);
        try {
            PanelSeparation.launched = true;
            Thread late = new Thread(() -> {
                try {
                    Thread.sleep(2000);
                    // As the panel launches it (PanelSeparation.command): daemon(8) as the web part's user, by chroot -u;
                    // -f, so that its supervisor and its sleep do not keep this test's pipe open (run reads to its end).
                    String out = run("/usr/sbin/chroot", "-u", PanelSeparation.USER, "-g", PanelSeparation.GROUP, "-G",
                            PanelSeparation.GROUP, "/", "/usr/sbin/daemon", "-f", "-P", pidFile.toString(), "-p", childFile.toString(),
                            "-t", PanelSeparation.TITLE, "/bin/sleep", "300");
                    if (!out.isEmpty()) System.out.println("  daemon(8): " + out);
                    for (int i = 0; i < 100 && (lateSupervisor.get() <= 0 || lateChild.get() <= 0); i++) {
                        if (lateSupervisor.get() <= 0) lateSupervisor.set(pidIn(pidFile));
                        if (lateChild.get() <= 0) lateChild.set(pidIn(childFile));
                        Thread.sleep(20);
                    }
                } catch (Exception e) {
                    System.out.println("  daemon(8) not started: " + e);
                }
            });
            late.start();
            long t0 = System.nanoTime();
            PanelSeparation.stopAtShutdown();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            late.join();
            Thread.sleep(1000);
            String left = run("pgrep", "-u", PanelSeparation.USER).replace('\n', ' ');
            check("it waited for the supervisor's pidfile (" + ms + " ms) and stopped it: no supervisor (was " + lateSupervisor.get()
                    + "), no process of " + PanelSeparation.USER + " left [" + left + "]",
                    ms >= 1500 && lateSupervisor.get() > 0 && PanelSeparation.supervisor() <= 0 && left.isEmpty());
        } finally {
            // What this test started, by its exact pids: the supervisor, then its sleep.
            int lateSup = lateSupervisor.get(), child = lateChild.get();
            if (lateSup > 0 && !run("ps", "-o", "pid=", "-p", String.valueOf(lateSup)).isEmpty()) run("kill", "-TERM", String.valueOf(lateSup));
            Thread.sleep(500);
            if (child > 0 && !run("ps", "-o", "pid=", "-p", String.valueOf(child)).isEmpty()) run("kill", "-KILL", String.valueOf(child));
            PanelSeparation.runDir = saved;
            run("rm", "-rf", dir.toString());
        }
    }
}
