package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * A job on the server's software (packages, FreeBSD, the PHP jails) that the page follows while it happens: DaemoxCP
 * Mail's job (UpdateManager.Job), the same rules (UPDATES-LIKE-MAIL.md, stage 1).
 *
 * <p>What it adds to the KafkaJob the web panel's package jobs used until 21/12/2026:
 * <ul>
 *   <li>the outcome is seen only once the end is written ({@link #visibleStatus}): a job writes "completed" as soon as
 *       pkg exits with 0 and then still compares, locks again and checks the services, each of which can turn it into
 *       an error; the page stopped at the first "completed" it saw;</li>
 *   <li>every line also on disk ({@link JobJournal}), between a start and an end line, so a restart of the panel or of
 *       the server does not wipe what happened;</li>
 *   <li>what must be done before the end (the way back's cleanup) runs before the end is written;</li>
 *   <li>its duration in seconds (KafkaJob's "elapsedSeconds" holds milliseconds).</li>
 * </ul>
 */
public final class UpdateJob {

    private static final Logger LOGGER = Logger.getLogger(UpdateJob.class.getName());

    /** The jobs this panel knows, by id: the page asks for one by its id. */
    static final Map<String, UpdateJob> JOBS = new ConcurrentHashMap<>();

    // The panel refuses to restart while one of these runs (RunningWork): a restart in the middle of pkg upgrade
    // leaves packages unlocked and services stopped.
    static {
        RunningWork.watch(() -> {
            // The one on the package turn is told by the turn (PackageQueue.holder).
            for (UpdateJob j : JOBS.values())
                if (j.finishedAt == 0 && !j.id.equals(PackageQueue.holderId())) return RunningWork.described(j.label, j.id);
            return null;
        });
    }

    public final String id;
    public final String type;
    /** What the job is, in the language of whoever started it ("Update everything"). */
    public final String label;
    public volatile String status = "pending";
    public volatile String errorMessage = "";
    /** What it began goes on outside the panel after its end (JavaUpdate): its way back stays, whatever changed so far. */
    public volatile boolean handedOver;
    /** The final message of a job that went well, shown as it is. */
    public volatile String outcome = "";
    public volatile int step;
    public volatile int total;
    public final long startedAt = System.currentTimeMillis();
    public volatile long finishedAt;
    private final StringBuilder log = new StringBuilder();
    /**
     * The on-disk log, or null if it could not be opened. Opened at the first line, not when the job is born: a job
     * refused because the turn is another's writes nothing (in DaemoxCP Mail such jobs left a log with a start and no
     * end, which Diagnostics counted among the unfinished: its finding 206).
     */
    private Path journal;
    private boolean journalOpened;
    /** What runs before the end is written, once: the way back's cleanup (bectl can take minutes). */
    private final List<Runnable> beforeEnd = new ArrayList<>();

    private UpdateJob(String id, String type, String label) {
        this.id = id;
        this.type = type;
        this.label = label;
    }

    /** A new job, known to the panel from now on; the id is the turn's (PackageQueue). */
    public static UpdateJob create(String id, String type, String label) {
        UpdateJob j = new UpdateJob(id, type, label);
        JOBS.put(id, j);
        return j;
    }

    /** The job with this id, or null. */
    public static UpdateJob get(String id) {
        return id == null ? null : JOBS.get(id);
    }

    private Path journal() {
        if (!journalOpened) {
            journalOpened = true;
            journal = JobJournal.open(id, type, startedAt);
        }
        return journal;
    }

    /** A line of the job's log: on the page (the last 150-200 KB) and on disk (all of it). */
    public synchronized void write(String line) {
        log.append('[').append(java.time.LocalTime.now().withNano(0)).append("] ").append(line).append('\n');
        // A pkg upgrade of a hundred packages writes thousands of lines: the page keeps the last ones, the disk all.
        if (log.length() > 200_000) log.delete(0, log.length() - 150_000);
        JobJournal.append(journal(), line);
    }

    /**
     * Runs a command with its output in the job's log, line by line as it comes. The script is fixed text, the values
     * its positional parameters ($0 "sh", as Shell.runShellWith). A command that does not end in time is stopped and
     * the log says so.
     *
     * @param captured if not null, receives the output too (to read pkg's messages at the end)
     * @return the exit code
     */
    public int run(String script, int seconds, StringBuilder captured, String... values) {
        return run(script, seconds, captured, null, values);
    }

    /**
     * As {@link #run(String, int, StringBuilder, String...)}, writing in the log only the lines {@code shown} accepts
     * (all if null); the others still go to {@code captured}. freebsd-update's lists of thousands of files would push
     * everything else out of the page's log (measured on the VM on 21/12/2026, from p0 to p8): the caller counts them.
     */
    public int run(String script, int seconds, StringBuilder captured, java.util.function.Predicate<String> shown, String... values) {
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, "sh"));
        command.addAll(java.util.Arrays.asList(values));
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.pour(java.time.Duration.ofSeconds(seconds),
                command, Map.of(), l -> {
                    if (shown == null || shown.test(l)) write("  " + l);
                    if (captured != null) captured.append(l).append('\n');
                });
        if (r.timedOut()) write(I18n.tr("server.updateJob.timedOut", Map.of("seconds", String.valueOf(seconds))));
        return r.exitCode();
    }

    public void advance(int s, int t) {
        this.step = s;
        this.total = t;
    }

    /** The job went wrong: its status and the message, said in its log too. The end is written by finish(). */
    public void fail(String message) {
        errorMessage = message == null ? "" : message;
        status = "error";
        if (!errorMessage.isEmpty()) write(errorMessage);
    }

    /** The job went well, with the message to show. The end is written by finish(). */
    public void complete(String message) {
        outcome = message == null ? "" : message;
        status = "completed";
    }

    /**
     * The end: the time, and in the on-disk log the status, the error, the outcome and the duration. Once only:
     * whoever writes it second changes nothing. What waits for the end runs first, outside the lock (the page asks for
     * the status meanwhile).
     */
    public void finish() {
        synchronized (this) {
            if (finishedAt != 0) return;
        }
        runBeforeEnd();
        synchronized (this) {
            if (finishedAt != 0) return;
            // A job that ends without an outcome of its own did not finish its work: an error, never "running".
            if (!"completed".equals(status) && !"error".equals(status)) {
                status = "error";
                if (errorMessage.isEmpty()) errorMessage = I18n.tr("server.updateJob.noOutcome");
            }
            finishedAt = System.currentTimeMillis();
            JobJournal.end(journal(), status, errorMessage, outcome, (finishedAt - startedAt) / 1000);
        }
    }

    /** To be done before the end is written, once only. */
    public void beforeEnd(Runnable r) {
        synchronized (this) {
            beforeEnd.add(r);
        }
    }

    private void runBeforeEnd() {
        List<Runnable> todo;
        synchronized (this) {
            todo = new ArrayList<>(beforeEnd);
            beforeEnd.clear();
        }
        for (Runnable r : todo) {
            try {
                r.run();
            } catch (RuntimeException e) {
                LOGGER.warning("[UpdateJob " + id + "] before the end: " + e);
            }
        }
    }

    /**
     * The status as whoever waits for the job must see it: an outcome only once the end is written, "running" until
     * then. The end first, then the status: the job writes the status BEFORE the end, so whoever sees the end also
     * sees the status of that moment (DaemoxCP Mail, measured on its VM on 2026-10-23: a probe that stopped at the
     * first "completed" found 14 packages out of 39 still to lock again).
     */
    public String visibleStatus() {
        long f = finishedAt;
        String s = status;
        return f == 0 && ("completed".equals(s) || "error".equals(s)) ? "running" : s;
    }

    /** Whether the end is written. */
    public boolean finished() {
        return finishedAt != 0;
    }

    public synchronized JSONObject toJson() {
        long end = finishedAt > 0 ? finishedAt : System.currentTimeMillis();
        return new JSONObject()
                .put("id", id).put("type", type).put("label", label).put("status", visibleStatus())
                .put("step", step).put("total", total)
                .put("percent", total > 0 ? step * 100 / total : 0)
                // The names the page of today reads (KafkaJob's), until the page of stage 5
                .put("currentStep", step).put("totalSteps", total)
                .put("progressPercent", total > 0 ? step * 100 / total : 0)
                .put("errorMessage", errorMessage)
                .put("result", outcome)
                .put("startedUtc", JobJournal.utc(startedAt))
                .put("elapsedSeconds", (end - startedAt) / 1000)
                .put("consoleLog", log.toString());
    }

    /**
     * The job for the page. "unknown": the panel no longer knows it (it restarted); the page stops asking and points to
     * the on-disk log instead of asking forever.
     */
    public static JSONObject status(String id) {
        UpdateJob j = get(id);
        return j == null
                ? new JSONObject().put("success", false).put("unknown", true).put("error", I18n.tr("server.updateJob.unknown"))
                : new JSONObject().put("success", true).put("job", j.toJson());
    }
}
