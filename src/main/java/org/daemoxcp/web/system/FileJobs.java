package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The work on a site's files that may take minutes: a large folder copied or deleted, an archive opened, a site's backup.
 *
 * <p>It runs on a thread of its own in the root part. The request waits for it {@link #waitFor}, long enough for nearly all
 * of them; past that the page gets the work's number and asks how it goes. Until 23/12/2026 the request lasted as long as
 * the work: the root part's operations answer within two minutes, Cloudflare's proxy within a hundred seconds, so a large
 * copy was said to have failed while it was still going, and every other page of the panel waited behind it.
 *
 * <p>One at a time for a site; on the server two backups, and two of the others, at a time. A site with one going is not
 * deleted nor given a user of its own (SiteOps), and neither the panel nor the server is restarted from the pages meanwhile
 * (RunningWork). When the panel is stopped all the same, what they had started is stopped with it.
 */
public final class FileJobs {

    private static final Logger LOGGER = Logger.getLogger(FileJobs.class.getName());

    private FileJobs() {}

    /** How long a request waits for the end before it answers with the number. */
    static Duration waitFor = Duration.ofSeconds(20);
    /** How long the outcome stays, for a page that asks for it. */
    static final Duration KEPT = Duration.ofHours(1);
    /**
     * How long a short operation waits for its turn, on the site and on the server together: with the minute its program has
     * at most, less than the hundred seconds an answer has behind Cloudflare.
     */
    static Duration turnWait = Duration.ofSeconds(30);

    private record Job(String id, String site, String admin, String kind, AtomicLong started, CompletableFuture<JSONObject> outcome, AtomicLong ended) {}

    private static final Map<String, Job> JOBS = new ConcurrentHashMap<>();
    /** The job each site has going. */
    private static final Map<String, Job> GOING = new ConcurrentHashMap<>();
    private static final Semaphore AT_ONCE = new Semaphore(2, true);
    /** The backups apart: hours for a large site, and a folder's deletion would wait for them. */
    private static final Semaphore BACKUPS = new Semaphore(2, true);
    public static final String BACKUP = "backup";
    private static final Map<String, ReentrantLock> TURNS = new ConcurrentHashMap<>();
    /** The quick operations at once, each a small program of its own: a page that asks many at a time does not fill the memory. */
    private static final Semaphore QUICK = new Semaphore(4, true);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static volatile boolean stopping = false;

    static {
        RunningWork.watch(() -> {
            long now = System.currentTimeMillis();
            for (Job j : GOING.values())
                if (RunningWork.running("running", j.started.get(), now))
                    return RunningWork.described(org.daemoxcp.web.i18n.I18n.tr("server.w.fm.workOn", Map.of("site", j.site)), j.kind);
            return null;
        });
        RunningWork.atStop(FileJobs::stopAtShutdown);
    }

    /** Whether the panel is stopping: nothing new is started. */
    static boolean stopping() { return stopping; }

    /**
     * The panel stopping (or the server): the programs of the works going are stopped, or they would go on alone, without
     * anybody who knows it, and a site could be deleted under them by the panel started again. Before the database is closed
     * (RootPartStart), and waited for: their lines are written.
     */
    private static List<String> stopAtShutdown() {
        stopping = true;
        List<String> stopped = GOING.values().stream().map(j -> j.kind + " of the files of " + j.site).toList();
        SiteFiles.stopRunning();
        for (long until = System.nanoTime() + Duration.ofSeconds(5).toNanos(); !GOING.isEmpty() && System.nanoTime() < until; ) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                break;
            }
        }
        return stopped;
    }

    /**
     * {@code work} started for the site: its outcome when it ends in time, otherwise {@code {"success": true, "running": id}}.
     * Refused ({@code busy}) while another is going on the same site, or while the site is being made or deleted. The work
     * writes its own line in the register: it ends after the request does.
     */
    public static JSONObject run(String site, String admin, String kind, Callable<JSONObject> work) {
        forgetOld();
        byte[] r = new byte[32];
        RANDOM.nextBytes(r);
        Job job = new Job(HexFormat.of().formatHex(r), site, admin, kind, new AtomicLong(System.currentTimeMillis()), new CompletableFuture<>(), new AtomicLong());
        Semaphore room = kind.equals(BACKUP) ? BACKUPS : AT_ONCE;
        String key = key(site);
        if (GOING.putIfAbsent(key, job) != null) return SiteFilesWorker.refusal("busy");
        // After taking the place: a deletion looks here after it has marked the name, so one of the two always sees the other.
        if (VirtualHost.busy.contains(key)) {
            GOING.remove(key, job);
            return SiteFilesWorker.refusal("busy");
        }
        JOBS.put(job.id, job);
        Thread t = new Thread(() -> {
            JSONObject out = null;
            try {
                room.acquire();
                try {
                    job.started.set(System.currentTimeMillis()); // until now it waited for its place
                    if (!stopping) out = work.call();
                } finally {
                    room.release();
                }
            } catch (Exception | Error e) {
                LOGGER.log(Level.WARNING, "[FileJobs] " + kind + " on " + site + " did not finish", e);
            } finally {
                GOING.remove(key, job);
                job.ended.set(System.currentTimeMillis());
                job.outcome.complete(out != null ? out : SiteFilesWorker.refusal("failed"));
            }
        }, "site-files-job");
        t.setDaemon(true);
        t.start();
        try {
            return job.outcome.get(waitFor.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return running(job);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return running(job);
        } catch (ExecutionException e) {
            return SiteFilesWorker.refusal("failed");
        }
    }

    private static JSONObject running(Job j) {
        return new JSONObject().put("success", true).put("running", j.id).put("kind", j.kind);
    }

    /**
     * How a work goes, for the administrator who started it: still {@code running}, or its outcome. {@code jobGone} when
     * there is none by that number: ended more than an hour ago, or the panel was started again meanwhile.
     */
    public static JSONObject state(String site, String admin, String id) {
        Job j = id == null ? null : JOBS.get(id);
        if (j == null || !j.admin.equals(admin) || !key(j.site).equals(key(site))) return SiteFilesWorker.refusal("jobGone");
        try {
            // A moment's wait: a page that asks just before the end gets the end.
            return new JSONObject(j.outcome.get(1, TimeUnit.SECONDS).toString()).put("kind", j.kind);
        } catch (TimeoutException e) {
            return running(j);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return running(j);
        } catch (ExecutionException e) {
            return SiteFilesWorker.refusal("failed");
        }
    }

    /** The number of the work this administrator has going on the site, for a page opened again; null without one. */
    public static String going(String site, String admin) {
        Job j = GOING.get(key(site));
        return j == null || !j.admin.equals(admin) ? null : j.id;
    }

    /** Whether the site has one going, whoever started it. */
    public static boolean working(String site) {
        return GOING.containsKey(key(site));
    }

    /**
     * Whether nothing goes on in the site's files, once the short change in progress has ended: asked by who deletes the
     * site or gives it a user, after marking its name ({@link VirtualHost#busy}), so that nothing new begins.
     */
    static boolean idle(String site) {
        ReentrantLock turn = turn(site);
        try {
            if (!turn.tryLock(turnWait.toMillis(), TimeUnit.MILLISECONDS)) return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        turn.unlock();
        return !working(site);
    }

    private static ReentrantLock turn(String site) { return TURNS.computeIfAbsent(key(site), k -> new ReentrantLock(true)); }

    /**
     * A short change of a site's files, one after the other for a site: two saves of a file never look at it at once.
     * Refused ({@code busy}) while the site is being made, deleted or given its user.
     */
    static JSONObject inTurn(String site, java.util.function.Supplier<JSONObject> change) {
        long until = System.nanoTime() + turnWait.toNanos();
        ReentrantLock turn = turn(site);
        try {
            if (!turn.tryLock(turnWait.toMillis(), TimeUnit.MILLISECONDS)) return SiteFilesWorker.refusal("busy");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SiteFilesWorker.refusal("busy");
        }
        try {
            if (VirtualHost.busy.contains(key(site))) return SiteFilesWorker.refusal("busy");
            return quick(change, until);
        } finally {
            turn.unlock();
        }
    }

    /** A quick operation, a few at a time on the server. */
    static JSONObject quick(java.util.function.Supplier<JSONObject> work) { return quick(work, System.nanoTime() + turnWait.toNanos()); }

    private static JSONObject quick(java.util.function.Supplier<JSONObject> work, long until) {
        try {
            if (!QUICK.tryAcquire(Math.max(0, until - System.nanoTime()), TimeUnit.NANOSECONDS)) return SiteFilesWorker.refusal("busy");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SiteFilesWorker.refusal("busy");
        }
        try {
            return work.get();
        } finally {
            QUICK.release();
        }
    }

    private static String key(String site) {
        return site == null ? "" : site.toLowerCase(java.util.Locale.ROOT);
    }

    /** The outcomes nobody will ask for any more: ended an hour ago. */
    private static void forgetOld() {
        long old = System.currentTimeMillis() - KEPT.toMillis();
        JOBS.values().removeIf(j -> j.ended.get() != 0 && j.ended.get() < old);
    }
}
