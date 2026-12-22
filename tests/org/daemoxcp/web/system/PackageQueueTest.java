package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One job at a time on the packages, and the list for locking them again actually written.
 *
 * Review of the updates PR: two updates approved from two tabs started together and
 * overwrote each other's list on disk; and if the list could not be written (disk full,
 * /var/db not writable) the job unlocked anyway. Here we test that only one takes the turn
 * even with many trying at the same instant, that it is released even if the job fails,
 * and that the list does not overwrite the one of an interrupted job and, if it cannot be
 * written, says so.
 *
 * The texts of the server are compared in English, read by key from the language files.
 */
public class PackageQueueTest {

    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        // The list in a test folder, not in /var/db.
        Path d = Files.createTempDirectory("turn-test");
        Path f = d.resolve("panel-maintenance-locks");
        PackageQueue.list = f;
        // The cross-process lock and the running job's trace in the test folder too, and no pkg asked
        PackageQueue.turnLock = d.resolve("package-turn.lock");
        PackageQueue.snapshot = () -> new org.json.JSONObject();

        // --- The turn ---
        check("free at the start", PackageQueue.holder() == null);
        check("the first one takes it", PackageQueue.take("a", "maintenance") == null);
        String no = PackageQueue.take("b", "upgrade of kafka");
        check("the second one does not, and the message says who holds it", no != null && no.contains("(maintenance"));
        check("not even for the locks, while a job is running",
            PackageQueue.takeForLocks("c", "package locks") != null);
        PackageQueue.release("b");
        check("who does not hold it cannot release it", PackageQueue.holder() != null);
        PackageQueue.release("a");
        check("who holds it releases it", PackageQueue.holder() == null);

        // Many at the same instant: only one takes it.
        int n = 64;
        CountDownLatch cleared = new CountDownLatch(1), finished = new CountDownLatch(n);
        AtomicInteger taken = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            final String id = "t" + i;
            Thread.ofPlatform().start(() -> {
                try {
                    cleared.await();
                    if (PackageQueue.take(id, "job " + id) == null) taken.incrementAndGet();
                } catch (InterruptedException ignored) {
                } finally { finished.countDown(); }
            });
        }
        cleared.countDown();
        finished.await(10, TimeUnit.SECONDS);
        check(n + " together: only one takes the turn", taken.get() == 1);
        String holder = PackageQueue.holder();
        PackageQueue.release(holder.substring("job ".length(), holder.indexOf(',')));
        check("and then releases it", PackageQueue.holder() == null);

        // `start`: the turn is released when the job ends, even if it fails.
        CountDownLatch inside = new CountDownLatch(1), leave = new CountDownLatch(1);
        check("long job: takes the turn", PackageQueue.take("long", "long job") == null);
        PackageQueue.start("long", "test-long", () -> {
            inside.countDown();
            try { leave.await(); } catch (InterruptedException ignored) { }
        });
        inside.await(5, TimeUnit.SECONDS);
        check("while it runs, the turn stays its own", PackageQueue.take("other", "other") != null);
        leave.countDown();
        check("when the job is over, the turn is released", waitUntilFree());

        Thread.setDefaultUncaughtExceptionHandler((t, x) -> { });   // the intended exception does not clutter the output
        check("failing job: takes the turn", PackageQueue.take("broken", "broken job") == null);
        PackageQueue.start("broken", "test-broken", () -> { throw new IllegalStateException("test"); });
        check("even if it fails, the turn is released", waitUntilFree());

        // --- The list on disk ---
        check("new list: written", PackageQueue.writeState(List.of("kafka", "librdkafka")) == null);
        check("new list: right content", "kafka\nlibrdkafka\n".equals(Files.readString(f)));
        String e = PackageQueue.writeState(f, List.of("nginx"));
        check("list already there: refused", e != null && e.equals(I18n.tr("server.turn.listExists", Map.of("file", String.valueOf(f)))));
        check("list already there: NOT overwritten", "kafka\nlibrdkafka\n".equals(Files.readString(f)));
        Path noFolder = d.resolve("does-not-exist").resolve("panel-maintenance-locks");
        e = PackageQueue.writeState(noFolder, List.of("nginx"));
        // The sentence up to the error of the system, which is not the test's to fix.
        String cannotWrite = I18n.tr("server.turn.cannotWrite", Map.of("file", String.valueOf(noFolder)));
        cannotWrite = cannotWrite.substring(0, cannotWrite.indexOf("{err}"));
        check("folder that does not exist: refused, and it says why", e != null && e.startsWith(cannotWrite));
        check("folder that does not exist: no file left", !Files.exists(noFolder));

        // With the list of an unfinished job on disk, those packages could still be
        // unlockedPackages: no job that installs or upgrades starts. Putting the locks back does,
        // because that is exactly the remedy.
        String e2 = PackageQueue.take("upd", "upgrade of the unlocked packages");
        check("open list: an upgrade does not start", e2 != null && e2.equals(I18n.tr("server.turn.openList", Map.of("file", String.valueOf(f)))));
        check("open list: and the turn does not stay taken", PackageQueue.holder() == null);
        check("open list: the locks can be put back",
            PackageQueue.takeForLocks("lock", "package locks") == null);
        PackageQueue.release("lock");
        PackageQueue.clearState();
        check("closed list: the upgrade starts", PackageQueue.take("upd", "upgrade") == null);
        PackageQueue.release("upd");

        // The trace of a job that died (UPDATES-LIKE-MAIL.md stage 6): the running panel completes the job from it, so
        // no real job overwrites it; putting the locks back still goes.
        Files.writeString(PackageQueue.running(), new org.json.JSONObject().put("id", "dead-job").put("pid", 999_999_999L)
                .put("startedEpoch", 1L).toString());
        String e3 = PackageQueue.take("upd2", "upgrade");
        check("a dead job's trace: an upgrade does not start, and says why", e3 != null && e3.equals(I18n.tr("server.turn.interruptedPending")));
        check("a dead job's trace: the turn does not stay taken, the trace stays the dead job's",
            PackageQueue.holder() == null && "dead-job".equals(PackageQueue.runningRecord().optString("id")));
        check("a dead job's trace: the locks can be put back", PackageQueue.takeForLocks("lock2", "package locks") == null);
        PackageQueue.release("lock2");
        check("a dead job's trace: still there after that", "dead-job".equals(PackageQueue.runningRecord().optString("id")));
        check("its writer is not alive", !PackageQueue.otherWriterAlive(PackageQueue.runningRecord()));
        PackageQueue.deleteRunning();
        check("the trace completed and gone: the upgrade starts", PackageQueue.take("upd3", "upgrade") == null);
        PackageQueue.release("upd3");

        // The cross-process lock file stays (it is only ever locked, never removed); the trace is gone with the turn
        check("released: no running job's trace left", !Files.exists(PackageQueue.running()));
        Files.deleteIfExists(PackageQueue.turnLock);
        Files.delete(d);
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        if (failed > 0) System.exit(1);
    }

    private static boolean waitUntilFree() throws InterruptedException {
        for (int i = 0; i < 100 && PackageQueue.holder() != null; i++) Thread.sleep(50);
        return PackageQueue.holder() == null;
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "  ok   " : "  NO   ") + name);
        if (!ok) failed++;
    }
}
