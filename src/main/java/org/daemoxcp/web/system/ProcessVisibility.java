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
 * No user sees another user's processes: {@code security.bsd.see_other_uids=0} and {@code see_other_gids=0}, now and in
 * /etc/sysctl.conf, at every start (28/11/2026, security review, group C).
 *
 * <p>FreeBSD's default is 1: a site's PHP lists every process of the server with their command lines (ps -ax), the
 * other sites' included, and whatever they carry. security(7): these settings control "visibility and reachability of
 * subjects ... owned by a different uid" (and gid). FreeBSD's installer offers them as a hardening choice; the panel
 * keeps them whether or not that choice was made. Root sees everything still, and the panel's root part is root; its web
 * part looks at no other process.
 */
public final class ProcessVisibility {

    private static final Logger LOGGER = Logger.getLogger(ProcessVisibility.class.getName());

    private ProcessVisibility() {}

    static final List<SysctlConf.Setting> SETTINGS = List.of(
            new SysctlConf.Setting("security.bsd.see_other_uids", "0",
                    "# Written by DaemoxCP Web: no user sees another user's processes (security(7))."),
            new SysctlConf.Setting("security.bsd.see_other_gids", "0",
                    "# Written by DaemoxCP Web: nor the processes of another group (security(7))."));

    /** The settings file, and the running values; a test answers for both. */
    static Path sysctlConf = Path.of("/etc/sysctl.conf");
    static Function<String, String> read = name -> Shell.run(Duration.ofSeconds(10), "/sbin/sysctl", "-n", name).outputTrim();
    static Predicate<String> write = assignment -> Shell.run(Duration.ofSeconds(10), "/sbin/sysctl", assignment).success();

    /** At every start (RootPartStart.bootRepairs), as root. */
    public static void ensureAtBoot() { HandEdits.tend(place()); }

    private static void write() {
        try {
            List<String> done = apply();
            if (!done.isEmpty()) LOGGER.info("[ProcessVisibility] DONE: " + String.join("; ", done));
        } catch (Throwable t) {
            LOGGER.warning("[ProcessVisibility] not applied: " + t.getMessage());
        }
    }

    static HandEdits.Place place() { return SysctlConf.place("other-users", sysctlConf, SETTINGS, ProcessVisibility::write); }

    static List<String> apply() throws IOException {
        return SysctlConf.apply("ProcessVisibility", sysctlConf, read, write, SETTINGS);
    }
}
