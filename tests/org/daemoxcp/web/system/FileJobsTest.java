package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The long work on a site's files (FileJobs, 23/12/2026): a request gets the outcome when it comes soon, and a number to
 * ask with when it does not; one at a time for a site; nobody else's to ask about. No files are touched.
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.FileJobsTest
 */
public class FileJobsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static JSONObject done(int n) { return new JSONObject().put("success", true).put("copied", n); }

    static String code(JSONObject r) { return r.optString("code"); }

    /** Asked until it ends, as the page does; the last answer. */
    static JSONObject ended(String site, String admin, String id) {
        JSONObject r = FileJobs.state(site, admin, id);
        for (int i = 0; i < 20 && r.has("running"); i++) r = FileJobs.state(site, admin, id);
        return r;
    }

    /** A panel with a backup going, whose program (sleep) says nothing and lasts. */
    public static class Stopped {
        public static void main(String[] args) throws Exception {
            FileJobs.waitFor = Duration.ZERO;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> RunningWork.stopAll().forEach(System.out::println))); // as the root part does, before it closes the database
            FileJobs.run("a.example.net", "anna", FileJobs.BACKUP, () -> {
                SiteFiles.Outcome o = SiteFiles.launch(List.of("/bin/sleep", "600"), java.util.Map.of(), new byte[0], null, Duration.ofMinutes(10));
                System.out.println("ended " + o.exit());
                return done(0);
            });
            ProcessHandle child = null;
            for (int i = 0; i < 200 && child == null; i++) {
                Thread.sleep(50);
                child = ProcessHandle.current().children().filter(h -> h.info().command().orElse("").endsWith("sleep")).findFirst().orElse(null);
            }
            System.out.println(child == null ? "no program" : String.valueOf(child.pid()));
            Thread.sleep(600_000);
        }
    }

    public static void main(String[] args) throws Exception {
        String site = "blog.example.net", other = "shop.example.net";
        FileJobs.waitFor = Duration.ofSeconds(20);   // what ends soon ends: also with the whole suite running on the same machine

        System.out.println("== 1. What ends soon ==");
        JSONObject quick = FileJobs.run(site, "anna", "copy", () -> done(3));
        check("its outcome, no number (" + quick + ")", quick.optInt("copied") == 3 && !quick.has("running"));
        check("  nothing is left going", FileJobs.going(site, "anna") == null && !FileJobs.working(site));
        check("one that throws: failed, and nothing left going", code(FileJobs.run(site, "anna", "copy", () -> { throw new IllegalStateException("a test's"); })).equals("failed")
                && !FileJobs.working(site));
        check("  one that ends with an error of Java's: the same", code(FileJobs.run(site, "anna", "copy", () -> { throw new StackOverflowError("a test's"); })).equals("failed")
                && !FileJobs.working(site));
        check("  one that answers nothing: the same", code(FileJobs.run(site, "anna", "copy", () -> null)).equals("failed"));

        System.out.println("\n== 2. What takes long ==");
        FileJobs.waitFor = Duration.ofMillis(300);
        CountDownLatch end = new CountDownLatch(1);
        JSONObject slow = FileJobs.run(site, "anna", "extract", () -> { end.await(); return done(9); });
        String id = slow.optString("running");
        check("a number to ask with (" + slow.keySet() + ")", slow.optBoolean("success") && id.matches("[0-9a-f]{64}"));
        check("  said to be going, to who started it alone", id.equals(FileJobs.going(site, "anna")) && FileJobs.going(site, "bruno") == null
                && FileJobs.going(other, "anna") == null && FileJobs.working(site) && !FileJobs.working(other));
        check("  asked: still running", FileJobs.state(site, "anna", id).optString("running").equals(id));
        check("  asked by another administrator, for another site, with another number: no such work",
                code(FileJobs.state(site, "bruno", id)).equals("jobGone") && code(FileJobs.state(other, "anna", id)).equals("jobGone")
                        && code(FileJobs.state(site, "anna", "0".repeat(64))).equals("jobGone") && code(FileJobs.state(site, "anna", null)).equals("jobGone"));
        check("another on the same site meanwhile, however its name is written: refused, by anybody", code(FileJobs.run(site, "anna", "copy", () -> done(1))).equals("busy")
                && code(FileJobs.run("Blog.Example.Net", "bruno", "delete", () -> done(1))).equals("busy"));
        check("  one on another site goes", FileJobs.run(other, "anna", "copy", () -> done(1)).optInt("copied") == 1);
        check("  a short change on the same site goes", FileJobs.inTurn(site, () -> done(1)).optInt("copied") == 1);
        end.countDown();
        JSONObject r = ended(site, "anna", id);
        check("it ends: its outcome, with what it was (" + r + ")", r.optInt("copied") == 9 && r.optString("kind").equals("extract"));
        check("  asked again: the same", FileJobs.state(site, "anna", id).optInt("copied") == 9);
        check("  the site is free", !FileJobs.working(site) && FileJobs.run(site, "bruno", "copy", () -> done(2)).optInt("copied") == 2);

        System.out.println("\n== 3. A site being made or deleted ==");
        VirtualHost.busy.add(site);
        AtomicInteger ran = new AtomicInteger();
        check("refused, nothing begun, nothing left going", code(FileJobs.run(site, "anna", "copy", () -> done(ran.incrementAndGet()))).equals("busy")
                && ran.get() == 0 && !FileJobs.working(site));
        VirtualHost.busy.remove(site);
        check("  once that has ended: it goes", FileJobs.run(site, "anna", "copy", () -> done(ran.incrementAndGet())).optInt("copied") == 1);

        System.out.println("\n== 4. Two at a time on the server ==");
        CountDownLatch open = new CountDownLatch(1), third = new CountDownLatch(1);
        List<String> ids = List.of(FileJobs.run("a.example.net", "anna", "copy", () -> { open.await(); return done(1); }).optString("running"),
                FileJobs.run("b.example.net", "anna", "copy", () -> { open.await(); return done(1); }).optString("running"),
                FileJobs.run("c.example.net", "anna", "copy", () -> { third.countDown(); return done(1); }).optString("running"));
        check("the third waits for its turn, and is said to be running", !third.await(200, TimeUnit.MILLISECONDS) && FileJobs.state("c.example.net", "anna", ids.get(2)).has("running"));
        open.countDown();
        check("  then all three end", ended("a.example.net", "anna", ids.get(0)).optInt("copied") == 1 && ended("b.example.net", "anna", ids.get(1)).optInt("copied") == 1
                && ended("c.example.net", "anna", ids.get(2)).optInt("copied") == 1);

        CountDownLatch zips = new CountDownLatch(1);
        List<String> two = List.of(FileJobs.run("a.example.net", "anna", FileJobs.BACKUP, () -> { zips.await(); return done(1); }).optString("running"),
                FileJobs.run("b.example.net", "anna", FileJobs.BACKUP, () -> { zips.await(); return done(1); }).optString("running"));
        check("two backups going: a folder's deletion on a third site does not wait for them", FileJobs.run("c.example.net", "anna", "delete", () -> done(5)).optInt("copied") == 5);
        String busy = RunningWork.first();
        check("  the server and the panel are not restarted meanwhile: said what is going (" + busy + ")", busy != null && busy.contains("example.net") && busy.endsWith("(backup)"));
        zips.countDown();
        ended("a.example.net", "anna", two.get(0));
        ended("b.example.net", "anna", two.get(1));
        check("  ended: nothing of these is going", RunningWork.first() == null);

        System.out.println("\n== 5. The short changes of a site, one after the other ==");
        AtomicInteger inside = new AtomicInteger(), most = new AtomicInteger();
        Thread[] all = new Thread[8];
        for (int i = 0; i < all.length; i++) {
            all[i] = new Thread(() -> FileJobs.inTurn(site, () -> {
                most.accumulateAndGet(inside.incrementAndGet(), Math::max);
                try { Thread.sleep(30); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                inside.decrementAndGet();
                return done(1);
            }));
            all[i].start();
        }
        for (Thread t : all) t.join();
        check("eight at once: never two inside (" + most.get() + ")", most.get() == 1);
        FileJobs.turnWait = Duration.ofMillis(200);
        CountDownLatch held = new CountDownLatch(1), in = new CountDownLatch(1);
        Thread holder = new Thread(() -> FileJobs.inTurn(site, () -> {
            in.countDown();
            try { held.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return done(1);
        }));
        holder.start();
        in.await();
        check("  one that would wait too long: refused, not left hanging", code(FileJobs.inTurn(site, () -> done(1))).equals("busy"));
        check("  another site's does not wait for it", FileJobs.inTurn(other, () -> done(1)).optInt("copied") == 1);
        check("  whoever deletes the site is told it is not free; another site is", !FileJobs.idle(site) && FileJobs.idle(other));
        held.countDown();
        holder.join();
        check("  once it has ended: free", FileJobs.idle(site));
        VirtualHost.busy.add(site);
        check("  the site being deleted: no short change begins", code(FileJobs.inTurn(site, () -> done(ran.incrementAndGet()))).equals("busy") && ran.get() == 1);
        VirtualHost.busy.remove(site);

        System.out.println("\n== 6. The panel stopped with a work going ==");
        Process stopped = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"),
                Stopped.class.getName()).redirectErrorStream(true).start();
        String pid = stopped.inputReader().readLine();
        check("another program with a backup going, its program started (pid " + pid + ")", pid.matches("[0-9]+") && ProcessHandle.of(Long.parseLong(pid)).isPresent());
        stopped.toHandle().destroy(); // not destroy(): it would close what it says too
        String line = stopped.inputReader().readLine(), told = stopped.inputReader().readLine();
        check("  what is stopped with it is said (" + told + ")", "backup of the files of a.example.net".equals(told));
        stopped.waitFor(20, TimeUnit.SECONDS);
        check("  stopped: the program it had started is stopped too, and its end is said (" + line + ")", line != null && line.startsWith("ended"));
        check("  no longer there", ProcessHandle.of(Long.parseLong(pid)).filter(ProcessHandle::isAlive).isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
