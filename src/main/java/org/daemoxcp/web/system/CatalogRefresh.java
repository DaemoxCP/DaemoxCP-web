package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;

/**
 * "pkg update" for the pages: the server's catalog and each PHP jail's, one update at a time, with the time it really
 * takes.
 *
 * <p>Since pkg 2.9 an update also downloads the list of every package's files (the repository's "filesite") and loads
 * it into the catalog: minutes (384 seconds measured on the test VM on 17/12/2026, more than two minutes on DaemoxCP
 * Mail's real server, where the 120 seconds it was given ran out at every try). Until this class the Updates page ran
 * {@code pkg update -q} through {@code sh -c} with a five-minute limit (none outside the slow reads): the limit stopped
 * the shell, not pkg, which went on by itself holding the catalog's lock while the page went on to a simulation that
 * started a catalog update of its own and waited for that lock. The jails' reads gave it two minutes, the jails'
 * updates five, so with pkg 2.9 a jail's catalog never got refreshed and an update could find "nothing to do".
 *
 * <p>Now each update runs in a thread of its own, with pkg itself as the process (no shell between: the limit stops
 * pkg) and {@link #LIMIT_SECONDS} as its limit. It holds the package turn, like every package job: a job asked
 * meanwhile is refused with the usual message ("a package job is already running (download of the package catalog,
 * ...)") instead of finding pkg's lock taken. A page waits for it at most {@link #PAGE_WAIT_SECONDS}, since a request
 * through Cloudflare ends after 100 seconds and the page still has its own work after the update; whoever stops
 * waiting does not stop the update: it ends by itself, and the next look finds the catalog fresh. Two that ask for the
 * same catalog together wait for the same update. The simulations after it use {@code -U}, the catalog as it is.
 */
public final class CatalogRefresh {

    private static final Logger LOGGER = Logger.getLogger(CatalogRefresh.class.getName());

    private CatalogRefresh() {}

    /** The limit of every "pkg update" of the panel, here and in the jobs that run one (PkgBranch, the jails' jobs). */
    public static final int LIMIT_SECONDS = 1800;

    /** The longest a page waits for the update before answering with the catalog there is. */
    public static final int PAGE_WAIT_SECONDS = 45;

    /** How the catalog stands for whoever asked. */
    public enum Outcome {
        /** Updated now (by this request or by one that ended while it waited). */
        REFRESHED,
        /** pkg update ended with an error, or did not end within its limit: the previous catalog stays. */
        FAILED,
        /** Still downloading when the wait ended: it goes on by itself, the previous catalog for now. */
        STILL_RUNNING,
        /** Another package job holds the turn: no update now, the previous catalog. */
        BUSY;

        /** The word the pages read ("refreshed", "running", "busy", "failed"). */
        public String word() {
            return switch (this) {
                case REFRESHED -> "refreshed";
                case STILL_RUNNING -> "running";
                case BUSY -> "busy";
                case FAILED -> "failed";
            };
        }
    }

    /** The update itself, true if it succeeded: the jail's name, or null for the server. A test puts another one in. */
    interface Update {
        boolean run(String jail, int limitSeconds);
    }

    static volatile Update update = (jail, limit) -> Shell.run(Duration.ofSeconds(limit), command(jail)).success();

    /** The command of one update: pkg itself, never a shell. */
    static String[] command(String jail) {
        return jail == null
                ? new String[] {"/usr/sbin/pkg", "update", "-q"}
                : new String[] {"/usr/sbin/pkg", "-j", jail, "update", "-q"};
    }

    /** The update running now for each catalog, or the last one (done). Touched only with the class lock. */
    private static final Map<String, CompletableFuture<Boolean>> CURRENT = new HashMap<>();

    /** The server's catalog refreshed, waiting for it at most waitSeconds. */
    public static Outcome refresh(int waitSeconds) {
        return refresh(null, waitSeconds);
    }

    /**
     * A catalog refreshed (jail: a PHP jail's name, null for the server's) and waited for at most waitSeconds. Never
     * more than one update of the same catalog at a time: one asked while another runs waits for that one.
     */
    public static Outcome refresh(String jail, int waitSeconds) {
        String key = jail == null ? "" : jail;
        CompletableFuture<Boolean> running;
        synchronized (CatalogRefresh.class) {
            CompletableFuture<Boolean> last = CURRENT.get(key);
            if (last == null || last.isDone()) {
                String id = "catalog-" + (jail == null ? "" : jail + "-") + System.currentTimeMillis();
                String refusal = PackageQueue.take(id, jail == null ? I18n.tr("server.catalog.turn")
                        : I18n.tr("server.catalog.turnJail", Map.of("jail", jail)));
                if (refusal != null) return Outcome.BUSY;
                CompletableFuture<Boolean> mine = new CompletableFuture<>();
                CURRENT.put(key, mine);
                try {
                    PackageQueue.start(id, "catalog-refresh", () -> {
                        long start = System.nanoTime();
                        boolean ok = false;
                        try {
                            ok = update.run(jail, LIMIT_SECONDS);
                        } finally {
                            long s = (System.nanoTime() - start) / 1_000_000_000L;
                            LOGGER.info("[CatalogRefresh] pkg update" + (jail == null ? "" : " in the jail " + jail)
                                    + (ok ? " done" : " failed") + " in " + s + " s");
                            mine.complete(ok);
                        }
                    });
                } catch (RuntimeException | Error e) {
                    // The turn is already released by start
                    mine.complete(false);
                    throw e;
                }
            }
            running = CURRENT.get(key);
        }
        try {
            return running.get(Math.max(0, waitSeconds), TimeUnit.SECONDS) ? Outcome.REFRESHED : Outcome.FAILED;
        } catch (TimeoutException e) {
            return Outcome.STILL_RUNNING;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.STILL_RUNNING;
        } catch (ExecutionException e) {
            return Outcome.FAILED;
        }
    }
}
