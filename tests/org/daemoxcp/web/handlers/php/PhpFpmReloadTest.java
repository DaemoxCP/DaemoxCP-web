package org.daemoxcp.web.handlers.php;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * PHP-FPM's reload a moment after a restart (30/11/2026). The master writes its pid file a moment after the restart's
 * command ends, and a reload in that moment failed: once in a round, "I could not reload PHP-FPM" when the OPcache was
 * emptied a few seconds after two restarts.
 *
 * <p>Measured on the VM: the reload makes the master run itself again with a new pid, and the pid file names the new one
 * a moment later (within 50 ms). So the reload returns once the file names the new master, and a check is "a running
 * master is in the pid file", never "the same pid". And the test never puts a pid file back over one PHP-FPM has written
 * meanwhile: the first version of this test did, and left a stale pid.
 *
 * <ol>
 *   <li>A reload of a running PHP-FPM: done, and when it says done the pid file names the new running master.</li>
 *   <li>The moment after a restart, reproduced: the pid file away for two seconds while the reload is asked. The reload
 *       fails once, waits for PHP-FPM to answer, and is done the second time; a running master in the pid file.</li>
 *   <li>Without PHP-FPM answering at all (the pid file away for the whole reload): false, not a hang.</li>
 * </ol>
 * Of the first PHP whose PHP-FPM runs: the server's, or once the sites moved a version's jail (PHP-JAILS.md stage 4),
 * its pid file below the jail's folder. As root on a machine with PHP-FPM running (the VM); elsewhere it says so and checks nothing.
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.php.PhpFpmReloadTest
 */
public class PhpFpmReloadTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The PHP the sites use (PhpTarget.preferred: the server's, or since PHP-JAILS.md stage 4 a jail's), and its pid file. */
    static org.daemoxcp.web.system.PhpTarget target;
    static Path PID;

    /** The pid the file names, or "" (read here: the test runs against the jar before the fix too). */
    static String pidInFile() {
        try {
            return Files.readString(PID).trim();
        } catch (Exception e) {
            return "";
        }
    }

    /** True when the pid file names a running PHP-FPM master. */
    static boolean masterInPidFile() {
        try {
            long pid = Long.parseLong(Files.readString(PID).trim());
            return ProcessHandle.of(pid).map(ph -> ph.isAlive() && ph.info().commandLine().orElse("").contains("php-fpm")).orElse(false);
        } catch (Exception e) {
            return false;
        }
    }

    /** The pid file away for {@code millis}, put back by a thread of its own; the thread, to join. */
    static Thread away(Path aside, long millis) throws Exception {
        Files.move(PID, aside, StandardCopyOption.REPLACE_EXISTING);
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException ignored) { }
            try {
                // Back only where PHP-FPM wrote nothing meanwhile: never an old pid over a new one.
                if (Files.exists(PID)) Files.deleteIfExists(aside);
                else Files.move(aside, PID);
            } catch (Exception e) {
                System.out.println("  the pid file NOT put back: " + e);
            }
        });
        t.start();
        return t;
    }

    public static void main(String[] args) throws Exception {
        // The first PHP whose PHP-FPM runs, the server's first (the panel's database is not open here, so the choice
        // of the page, PhpTarget.preferred, cannot be read).
        target = null;
        if ("root".equals(System.getProperty("user.name"))) {
            for (java.util.Map<String, Object> m : org.daemoxcp.web.system.PhpTarget.all()) {
                org.daemoxcp.web.system.PhpTarget c = org.daemoxcp.web.system.PhpTarget.of(String.valueOf(m.get("id")));
                if (c != null && PhpFpm.checkPhpFpmRunning(c) && Files.isRegularFile(c.file(PhpFpm.PID_FILE))) { target = c; break; }
            }
        }
        PID = target == null ? null : target.file(PhpFpm.PID_FILE);
        if (target == null) {
            System.out.println("PHP-FPM is not running here, or this is not root: nothing checked.");
            return;
        }
        Path aside = PID.resolveSibling("php-fpm.pid.test-aside");
        System.out.println("PHP-FPM of " + target.describe() + ", its pid file " + PID);
        try {
            System.out.println("== 1. A reload of a running PHP-FPM ==");
            String before = pidInFile();
            boolean reloaded = PhpFpm.reloadPhpFpm(target);
            String after = pidInFile();
            check("done, and when it says done the pid file names the new running master (" + before + " -> " + after + ")",
                    reloaded && !after.equals(before) && masterInPidFile() && PhpFpm.checkPhpFpmRunning(target));

            System.out.println("\n== 2. The moment after a restart: no pid file for two seconds ==");
            Thread t = away(aside, 2000);
            long start = System.currentTimeMillis();
            boolean done = PhpFpm.reloadPhpFpm(target);
            t.join();
            check("done the second time, after waiting for PHP-FPM (" + (System.currentTimeMillis() - start) / 1000 + " s), a running master in"
                    + " the pid file", done && masterInPidFile() && PhpFpm.checkPhpFpmRunning(target));

            System.out.println("\n== 3. PHP-FPM not answering at all ==");
            // The pid file away for the whole reload, however long its commands take (12/12/2026: away for 14 s, a first
            // reload command of 5 s on the loaded VM made the wait end after the file was back, and the reload rightly
            // succeeded the second time).
            Files.move(PID, aside, StandardCopyOption.REPLACE_EXISTING);
            start = System.currentTimeMillis();
            done = PhpFpm.reloadPhpFpm(target);
            long took = System.currentTimeMillis() - start;
            if (Files.exists(PID)) Files.deleteIfExists(aside);
            else Files.move(aside, PID);
            check("false after the wait (" + took / 1000 + " s), not a hang; running again once its pid file is back",
                    !done && took < 30000 && PhpFpm.checkPhpFpmRunning(target) && masterInPidFile());
        } finally {
            if (!Files.exists(PID) && Files.exists(aside)) Files.move(aside, PID);
            Files.deleteIfExists(aside);
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
