package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;

import org.daemoxcp.web.system.SystemStatus.Result;
import static org.daemoxcp.web.system.SystemStatus.run;

/**
 * The FreeBSD release upgrade, for the part the panel can do.
 *
 * <p>The real upgrade is interactive and involves two reboots, during which the panel does
 * not exist: that part is done by a person. The panel does the three things a person should
 * not have to do from memory — <strong>checking that it can start</strong>,
 * <strong>preparing the way back</strong> and <strong>writing the instructions with the real
 * values of this server</strong> — plus the check afterwards.
 *
 * <p>This class contains <strong>only read-only checks</strong>. Nothing here
 * modifies the system.
 *
 * <h2>The point that decides everything</h2>
 * A <em>minor</em> upgrade (15.0 → 15.1) <strong>does not change the package ABI</strong>.
 * pkg.conf(5) of this system describes the ABI as {@code FreeBSD:<maggiore>:<arch>}: the
 * minor number is not there. The Handbook requires the forced reinstall
 * ({@code pkg-static upgrade -f}) <em>"because of the ABI version change when upgrading
 * between major versions"</em> — so only for major upgrades. In a minor upgrade the
 * packages <strong>are not touched</strong>: redoing them would put the whole production
 * stack back at stake for no reason at all.
 */
public final class SystemUpgrade {

    private SystemUpgrade() { }

    /** The services this panel manages: noted BEFORE so they can be found again AFTER. */
    static final String[][] SERVICES = {
        {"nginx",         "Web server"},
        {"php-fpm",       "PHP-FPM"},
        {"php_fpm",       "server.os.svc.phpFpmAlt"},
        {"mysql-server",  "MySQL"},
        {"kafka",         "Kafka"},
        {"kafka_connect", "Debezium / Kafka Connect"},
    };

    static long number(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return -1; }
    }

    // ================= PREPARATION =================
    // The only part that WRITES, and only reversible things.

    /**
     * Where the panel keeps the backup copies of the system.
     *
     * <p>Outside any folder a service reads: a copy left inside the folder scanned by the
     * service being touched gets picked up by someone sooner or later.
     *
     * <p>The property {@code daemoxcp.web.backupFolder} exists so that this procedure can be
     * put to the test without writing into /var/db: it serves to exercise the steps that stop
     * (copy not credible, boot environment that does not appear in the list), which are
     * exactly the ones that cannot be left untested. In production it is not set and the
     * path below applies.
     */
    public static final String BACKUP_FOLDER =
            System.getProperty("daemoxcp.web.backupFolder", "/var/db/" + Product.SLUG + "/system");

    /** How the preparation reports what it is doing. The implementation is supplied by whoever runs it. */
    public interface JobLog {
        void write(String line);
        void progress(int step, int total);
    }

    /** Outcome of a step: whether it worked, what it wrote. */
    static boolean step(JobLog reg, String title, String command, int seconds,
                                 java.util.function.IntPredicate acceptableExitCode) {
        reg.write("$ " + command);
        Result e = run(command, seconds);
        // Raw output, always: an "I did not manage it" without the output is a dead end.
        if (!e.output().isEmpty()) reg.write(e.output());
        boolean ok = acceptableExitCode.test(e.exitCode());
        reg.write(ok ? I18n.tr("server.os.stepDone", java.util.Map.of("title", String.valueOf(title), "exitCode", String.valueOf(e.exitCode())))
                      : I18n.tr("server.os.step.1", java.util.Map.of("title", String.valueOf(title), "exitCode", String.valueOf(e.exitCode()))));
        return ok;
    }
}
