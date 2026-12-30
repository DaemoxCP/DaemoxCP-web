package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * No hard link to another user's file: {@code security.bsd.hardlink_check_uid=1}, now and in /etc/sysctl.conf, at every
 * start (28/11/2026, security review, group B).
 *
 * <p>FreeBSD's default is 0: any user can give a file of root's a second name in a folder of its own, if both are on
 * the same file system ({@code sysctl -d}: "Unprivileged processes cannot create hard links to files owned by other
 * users" when it is 1). Measured on the VM: a site's user hard-linked a file of root's in /home/panel into its
 * public_html, and the site's "Fix permissions" (chown -R and chmod -R, as root) gave that file to the site's user,
 * who then wrote into it. /home/panel/daemoxcp-web.jar is on the same file system: root runs it. The same goes for
 * the mysql and kafka users with the files of root's on the root file system.
 *
 * <p>Root is not bound by it, nor is a user linking its own files. hardlink_check_gid is left alone: a site's files
 * are its own with group www, a group the site's user is not in, and it would lose its own hard links.
 */
public final class HardLinks {

    private static final Logger LOGGER = Logger.getLogger(HardLinks.class.getName());

    private HardLinks() {}

    static final String NAME = "security.bsd.hardlink_check_uid";
    static final String MARK = "# Written by DaemoxCP Web: no hard link to another user's file (sysctl -d " + NAME + ").";

    /** The settings file, and the running value; a test answers for both. */
    static Path sysctlConf = Path.of("/etc/sysctl.conf");
    static Function<String, String> read = name -> Shell.run(Duration.ofSeconds(10), "/sbin/sysctl", "-n", name).outputTrim();
    static Predicate<String> write = assignment -> Shell.run(Duration.ofSeconds(10), "/sbin/sysctl", assignment).success();

    /** At every start (RootPartStart.bootRepairs), as root. */
    public static void ensureAtBoot() { HandEdits.tend(place()); }

    private static void write() {
        try {
            List<String> done = apply();
            if (!done.isEmpty()) LOGGER.info("[HardLinks] DONE: " + String.join("; ", done));
        } catch (Throwable t) {
            LOGGER.warning("[HardLinks] not applied: " + t.getMessage());
        }
    }

    static final SysctlConf.Setting SETTING = new SysctlConf.Setting(NAME, "1", MARK);

    static HandEdits.Place place() { return SysctlConf.place("hard-links", sysctlConf, List.of(SETTING), HardLinks::write); }

    /** The running value and the file; what changed. */
    static List<String> apply() throws IOException {
        return SysctlConf.apply("HardLinks", sysctlConf, read, write, List.of(SETTING));
    }

    /**
     * The lines of sysctl.conf with {@code NAME=1}: a line that sets it otherwise is changed, none at all gets the mark
     * and the line at the end. Null if the text already says 1 and nothing else. Pure.
     */
    static List<String> withSetting(String text) {
        return SysctlConf.withSetting(text, SETTING);
    }
}
