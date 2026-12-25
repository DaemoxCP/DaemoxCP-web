package org.daemoxcp.web.system;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.daemoxcp.web.util.Shell;

/**
 * The scheduled restart: until the machine comes back up the panel changes nothing, as in DaemoxCP Mail.
 *
 * <p>The owner, on 2026-11-09, while scheduling the restart of the production server: "when I set the schedule for the
 * restart, you must not let me do anything in the panel until it restarts, otherwise unpleasant things could happen".
 * A job started one minute before the shutdown stays half done (a pkg replacing the libraries, a configuration file
 * rewritten without the reload), and nobody sees it until the next restart.
 *
 * <p>How: every request that can change something ({@code Access.changes}) is refused as long as the {@code shutdown}
 * process exists (scheduled from the panel or from SSH: the same process). What remains: reads, cancelling the restart,
 * restarting right away, confirming who you are (cancelling needs it) ({@link #exempt}). The check runs where the
 * handlers do (Access.guard): the root part, or the panel in one piece, which see the shutdown process; the web part
 * does not ({@code security.bsd.see_other_uids=0}) and serves no request that changes anything.
 *
 * <p>The time: the one written by the panel when it schedules it ({@link #AT}, valid only for the same process), or
 * derived from the command ({@code shutdown -r +N}: started so many seconds ago, plus N minutes). For the other formats
 * we know there is one, not when.
 */
public final class RestartLock {

    private RestartLock() {}

    private static final Logger LOGGER = Logger.getLogger(RestartLock.class.getName());

    /** Where the panel writes the process and the time of the restart it schedules: "pid milliseconds". */
    static Path AT = Path.of("/var/db/daemoxcp-web/reboot-at");

    /**
     * Which shutdown processes are a restart: the host's root's, real user 0 and in no jail. Security review 01/12/2026,
     * F6: until then any process named "shutdown" counted, so any user (a site's PHP in its jail too, with a copy of
     * sleep under that name) could lock every administrator out of every change, and fake the proof of a restart. The
     * real user, not the effective one: a setuid program linked under that name runs with effective user 0.
     */
    public static final String PGREP = "pgrep -U 0 -j none -x shutdown";
    /** The newest of them. */
    public static final String PGREP_NEWEST = "pgrep -n -U 0 -j none -x shutdown";

    /** The status. known false: it could not be read (pgrep did not answer). at 0: the time is unknown. */
    public record State(boolean scheduled, long at, boolean known) {
        public static final State NONE = new State(false, 0, true);
        public static final State UNKNOWN = new State(false, 0, false);
    }

    /**
     * What remains possible with the scheduled restart, by route and action: cancelling it, restarting right away (a
     * new time), and confirming who you are, which cancelling asks for (an empty set: every action of the route).
     */
    static final Map<String, Set<String>> EXEMPT = Map.of(
            "/system_api", Set.of("reboot_cancel", "reboot_now"),
            "/api/stepup", Set.of());

    public static boolean exempt(String route, String action) {
        if (route == null) return false;
        Set<String> s = EXEMPT.get(route);
        if (s == null) return false;
        return s.isEmpty() || (action != null && s.contains(action));
    }

    private static volatile State cached;
    private static volatile long cachedAt;
    /** A few seconds: a page that saves three things in a row does not launch three pgrep. */
    static long ttlMs = 3000;      // a variable only for the tests

    /** How the status is read: pgrep and ps. The tests put a scheduled restart in its place. */
    static java.util.function.LongFunction<State> reader = RestartLock::read;

    /** The status now (root only). */
    public static State current() {
        long now = System.currentTimeMillis();
        State c = cached;
        if (c != null && now - cachedAt < ttlMs) return c;
        State s = reader.apply(now);
        cached = s;
        cachedAt = now;
        return s;
    }

    /**
     * Is a restart scheduled, or not known? Then the panel starts nothing by itself until it has happened: it would be cut
     * halfway. What waits goes on after it.
     */
    public static boolean ahead() {
        State r = current();
        // The update of the panel's Java stops the panel too, in a moment (JavaUpdate).
        return !r.known() || r.scheduled() || JavaUpdate.running();
    }

    /** After scheduling or cancelling it: the next request reads it again. */
    public static void forget() {
        cachedAt = 0;
    }

    /** How pgrep is run. The tests put answers of their own in its place. */
    static volatile java.util.function.Supplier<Shell.Result> pgrep = () -> Shell.run(Duration.ofSeconds(10), ("/bin/" + PGREP).split(" "));
    /** The pause before pgrep is asked again. */
    static volatile long againAfterMs = 300;

    static State read(long now) {
        Shell.Result r = pgrep.get();
        // pgrep: 0 found, 1 none; anything else is an error, and "I don't know" does not count as "no restart". Asked
        // again once, each time said in the log (06/12/2026: the browser's flows met one refusal of a new site in many,
        // "I could not tell whether a server restart is scheduled", and no log said why).
        if (!answered(r)) {
            LOGGER.warning("The restart's state not read (pgrep: " + said(r) + "): asked again");
            try {
                Thread.sleep(againAfterMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return State.UNKNOWN;
            }
            r = pgrep.get();
            if (!answered(r)) {
                LOGGER.warning("The restart's state unknown (pgrep: " + said(r) + "): every change refused until it is read");
                return State.UNKNOWN;
            }
        }
        String out = r.output() == null ? "" : r.output().trim();
        if (r.exitCode() == 1) return State.NONE;
        // Two of them (one from the panel, one from SSH): the first to fire counts, and one with no known time could be it.
        long at = Long.MAX_VALUE;
        for (String pid : out.split("\\s+")) {
            long t = recordedAt(pid);
            if (t == 0) {
                Shell.Result p = Shell.run(Duration.ofSeconds(10), "/bin/ps", "-o", "etimes=", "-o", "command=", "-p", pid);
                if (p.success() && p.output() != null) t = atFromPs(p.output().trim(), now);
            }
            at = earliest(at, t);
        }
        return new State(true, at == Long.MAX_VALUE ? 0 : at, true);
    }

    /** Whether pgrep answered: 0 with the process numbers it found and nothing else, or 1 with nothing at all. Pure. */
    static boolean answered(Shell.Result r) {
        String out = r.output() == null ? "" : r.output().trim();
        return !r.timedOut() && ((r.exitCode() == 0 && out.matches("[0-9]{1,7}(\\s+[0-9]{1,7})*")) || (r.exitCode() == 1 && out.isEmpty()));
    }

    /** What pgrep answered, for the log: its exit code and its first line, printable, 160 characters at most. Pure. */
    static String said(Shell.Result r) {
        String out = r.output() == null ? "" : r.output().trim();
        String first = out.isEmpty() ? "" : out.split("\\R", 2)[0];
        first = first.replaceAll("[^\\x20-\\x7E]", "?");
        if (first.length() > 160) first = first.substring(0, 160) + "...";
        return "exit " + r.exitCode() + (r.timedOut() ? ", timed out" : "") + (first.isEmpty() ? "" : ", \"" + first + "\"");
    }

    /** The time of the first restart among those seen so far: 0 (unknown) wins, since it could come first. Pure. */
    static long earliest(long soFar, long next) {
        if (soFar == 0 || next == 0) return 0;
        return Math.min(soFar, next);
    }

    /** The time written by the panel, if it belongs to this process. */
    private static long recordedAt(String pid) {
        try {
            if (!Files.isRegularFile(AT)) return 0;
            String[] f = Files.readString(AT, StandardCharsets.UTF_8).trim().split("\\s+");
            if (f.length == 2 && f[0].equals(pid) && f[1].matches("[0-9]{1,15}")) return Long.parseLong(f[1]);
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "reboot-at unreadable", e);
        }
        return 0;
    }

    /**
     * From a ps line ("seconds command"): the time for "shutdown -r +N" and "shutdown -r now", 0 for the other formats
     * (an absolute time: we know there is a restart, not when). Pure.
     */
    static long atFromPs(String line, long now) {
        String[] f = line.trim().split("\\s+");
        if (f.length < 2 || !f[0].matches("[0-9]{1,10}")) return 0;
        long started = now - Long.parseLong(f[0]) * 1000;
        for (int i = 2; i < f.length; i++) {
            String a = f[i];
            if (a.startsWith("-")) continue;
            if (a.equals("now")) return started;
            if (a.matches("\\+[0-9]{1,5}")) return started + Long.parseLong(a.substring(1)) * 60_000;
            return 0;
        }
        return 0;
    }

    /** The panel has just scheduled it: process and time, to state it correctly. */
    public static void record(String pid, long at) {
        try {
            if (pid == null || !pid.matches("[0-9]{1,7}")) return;
            Files.createDirectories(AT.getParent());
            Files.writeString(AT, pid + " " + at + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "reboot-at not written: the time of the restart will be read from ps", e);
        }
        forget();
    }

    /** Cancelled: the time no longer counts. */
    public static void cleared() {
        try {
            Files.deleteIfExists(AT);
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "reboot-at not removed", e);
        }
        forget();
    }
}
