package org.daemoxcp.web.system;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * What the panel is doing now, for the restart of the server: as long as a job runs, the panel does not schedule one
 * (the action "reboot_now"), as in DaemoxCP Mail.
 *
 * <p>A restart cuts a job off halfway: a pkg replacing the libraries, a certificate half issued, a database half
 * imported or half deleted, a configuration file rewritten without the reload. Nobody sees it until the next problem.
 * The scheduled restart then keeps the panel from starting a new one ({@link RestartLock}): together, nothing is left
 * half done.
 *
 * <p>The two turns (the packages', the Kafka operations') are asked directly. The other jobs live in their areas'
 * registries: each area says here how to find its running ones ({@link #watch}), when its class is loaded. An area
 * whose class was never loaded has started no job.
 */
public final class RunningWork {

    private RunningWork() {}

    private static final Logger LOGGER = Logger.getLogger(RunningWork.class.getName());

    /**
     * A job running for more than six hours is not a job, it is a defect: it must not keep the restart away forever,
     * and the restart is often the cure.
     */
    static final long STUCK_MS = 6 * 3_600_000L;

    private static final List<Supplier<String>> SOURCES = new CopyOnWriteArrayList<>();

    /** An area's running jobs: the first one described, or null when none runs. */
    public static void watch(Supplier<String> source) {
        SOURCES.add(source);
    }

    /** The first job running, described ("Security patches (os-patch-1764323)"), or null when the panel is idle. */
    public static String first() {
        String held = PackageQueue.holder();
        if (held != null) return held;
        held = KafkaOperation.holder();
        if (held != null) return held;
        for (Supplier<String> s : SOURCES) {
            String w;
            try {
                w = s.get();
            } catch (RuntimeException e) {
                // A registry that cannot be read could hold a job: "I don't know" does not count as "idle".
                LOGGER.log(Level.WARNING, "a job registry could not be read", e);
                return "?";
            }
            if (w != null) return w;
        }
        return null;
    }

    /** Is a job with this status, started then, still running? Pending counts: its thread is about to start. Pure. */
    public static boolean running(String status, long started, long now) {
        return ("running".equals(status) || "pending".equals(status)) && now - started < STUCK_MS;
    }

    /** "what (id)", or "(id)" with no description. */
    public static String described(String what, String id) {
        return (what == null || what.isBlank() ? "" : what.trim() + " ") + "(" + id + ")";
    }
}
