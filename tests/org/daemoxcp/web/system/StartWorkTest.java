package org.daemoxcp.web.system;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * StartWork (VHOST-OVERHAUL.md stage 7, the bench of before, 12/12/2026): the start's work in threads of their own
 * counted, and its end said in one line, once, after the line of the start; the update (daemoxcp-web-update) waits
 * for that line before it reads a start's migrations. The PHP jails' check at start waits only right after the server's
 * boot. In the sources: the start's five threads counted, the line said after both lines of a start, the upgrade
 * waiting for it.
 *
 * Runs anywhere; created by Pietro Giuseppe D'Amico.
 */
public class StartWorkTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** What the panel printed while r ran (StartWork prints its line on the standard output, like the start's line). */
    static String printed(ThrowingRunnable r) throws Exception {
        PrintStream keep = System.out;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        System.setOut(new PrintStream(b, true, StandardCharsets.UTF_8));
        try {
            r.run();
        } finally {
            System.out.flush();
            System.setOut(keep);
        }
        return b.toString(StandardCharsets.UTF_8);
    }

    interface ThrowingRunnable { void run() throws Exception; }

    static int count(String text, String line) {
        int n = 0;
        for (String l : text.split("\n")) if (l.equals(line)) n++;
        return n;
    }

    static final String OVER = "DaemoxCP Web: the work at start is over";

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The line ==");
        check("the line the upgrade waits for: \"" + StartWork.OVER + "\"", StartWork.OVER.equals(OVER));

        StartWork.reset();
        String out = printed(StartWork::started);
        check("no thread of the start's work: said as soon as the start is", count(out, OVER) == 1 && StartWork.said());
        out = printed(StartWork::started);
        check("  said once only", count(out, OVER) == 0);

        StartWork.reset();
        CountDownLatch a = new CountDownLatch(1), b = new CountDownLatch(1);
        CountDownLatch aDone = new CountDownLatch(1), bDone = new CountDownLatch(1);
        Thread[] t = new Thread[2];
        out = printed(() -> {
            t[0] = StartWork.start("test-a", () -> { await(a); aDone.countDown(); });
            t[1] = StartWork.start("test-b", () -> { await(b); bDone.countDown(); });
            StartWork.started();
        });
        check("two threads running: not said at the start", count(out, OVER) == 0 && !StartWork.said());
        out = printed(() -> { a.countDown(); t[0].join(5000); });
        check("  one over: not said", count(out, OVER) == 0 && !StartWork.said());
        out = printed(() -> { b.countDown(); t[1].join(5000); });
        check("  the last over: said, once", count(out, OVER) == 1 && StartWork.said());
        check("  the threads are daemons named as asked", t[0].isDaemon() && t[0].getName().equals("test-a") && t[1].getName().equals("test-b"));

        StartWork.reset();
        CountDownLatch c = new CountDownLatch(1);
        Thread[] u = new Thread[1];
        out = printed(() -> {
            u[0] = StartWork.start("test-throws", () -> { await(c); throw new IllegalStateException("on purpose"); });
            StartWork.started();
            c.countDown();
            u[0].join(5000);
        });
        check("a thread that ends with an exception is over too: said", count(out, OVER) == 1);

        StartWork.reset();
        out = printed(() -> {
            Thread x = StartWork.start("test-early", () -> { });
            x.join(5000);
        });
        check("a thread over before the start's line: not said before it", count(out, OVER) == 0 && !StartWork.said());
        out = printed(StartWork::started);
        check("  said with it", count(out, OVER) == 1);
        StartWork.reset();
        for (boolean fails : new boolean[]{false, true}) {
            CountDownLatch after = new CountDownLatch(1), begun = new CountDownLatch(1);
            int[] times = {0};
            StartWork.last = () -> { times[0]++; begun.countDown(); await(after); if (fails) throw new IllegalStateException("on purpose"); };
            out = printed(() -> { StartWork.started(); begun.await(5, java.util.concurrent.TimeUnit.SECONDS); });
            check("the last work of the start (" + (fails ? "failing" : "well") + "): done before the line", begun.getCount() == 0 && count(out, OVER) == 0);
            out = printed(() -> {
                after.countDown();
                for (Thread x : Thread.getAllStackTraces().keySet()) if (x.getName().equals("start-last")) x.join(5000);
                StartWork.started();
            });
            check("  then the line, and once only", count(out, OVER) == 1 && times[0] == 1);
            StartWork.reset();
        }

        System.out.println("\n== 2. The PHP jails' check waits only right after a boot ==");
        Duration w = Duration.ofSeconds(90);
        check("up 10 s: waits 80 s", PhpJails.waitAtStart(w, Duration.ofSeconds(10)).equals(Duration.ofSeconds(80)));
        check("up an hour (an upgrade, a restart of the panel): waits nothing", PhpJails.waitAtStart(w, Duration.ofHours(1)).isZero());
        check("up 90 s exactly: nothing", PhpJails.waitAtStart(w, Duration.ofSeconds(90)).isZero());
        check("the uptime unknown (zero): the whole 90 s", PhpJails.waitAtStart(w, Duration.ZERO).equals(w));
        if (System.getProperty("os.name").equals("FreeBSD")) {
            Duration up = PhpJails.sinceBoot();
            check("the server's uptime read from kern.boottime: " + up.toSeconds() + " s", up.toSeconds() > 0 && up.toDays() < 3650);
        }

        System.out.println("\n== 3. In the sources ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web");
        String jails = Files.readString(src.resolve("system/PhpJails.java")), start = Files.readString(src.resolve("RootPartStart.java"));
        String[][] threads = {{"system/PhpJails.java", "\"php-jails-at-start\""}, {"system/PhpJails.java", "\"php-jails-interrupted\""}, {"system/SiteUserGrants.java", "\"site-user-grants\""},
                {"system/KafkaAuth.java", "\"kafka-auth\""}, {"system/KafkaConnectAtBoot.java", "\"kafka-connect-at-boot\""},
                {"handlers/kafka/DebeziumTls.java", "\"debezium-ca\""}};
        for (String[] th : threads) {
            String f = Files.readString(src.resolve(th[0]));
            check("the start's thread " + th[1] + " counted (StartWork.start)", f.contains("StartWork.start(" + th[1] + ", () -> {") && !f.contains("new Thread(") || th[0].endsWith("DebeziumTls.java")
                    && f.contains("StartWork.start(" + th[1] + ", () -> {"));
        }
        check("the jails' check waits for the boot only (waitAtStart), not 90 s at every start",
                jails.contains("Thread.sleep(waitAtStart(bootWait, sinceBoot.get()).toMillis());") && !jails.contains("Thread.sleep(bootWait.toMillis())"));
        check("a PHP-FPM left held still let go at start, before the thread", jails.indexOf("SitePhp.letGoHeld(v)") > 0
                && jails.indexOf("SitePhp.letGoHeld(v)") < jails.indexOf("StartWork.start(\"php-jails-at-start\""));
        int web = start.indexOf(": the web part answers on port "), one = start.indexOf(" server started on port ");
        check("said after each line of a start: separated, and in one process", web > 0 && one > 0
                && start.indexOf("StartWork.started();", web) > web && start.indexOf("StartWork.started();", web) < start.indexOf("AtStop.run(", web)
                && start.indexOf("StartWork.started();", one) > one && start.indexOf("StartWork.started();", one) - one < 300);
        String up = Files.readString(Path.of("src/main/resources/upgrade/daemoxcp-web-update.sh"));
        int boot = up.indexOf("\nboot() {"), end = up.indexOf("\n}\n", boot);
        String bootFn = boot > 0 && end > boot ? up.substring(boot, end) : "";
        check("the update waits for the line (" + OVER + "), and a start that failed only without it",
                up.contains("grep -qF \"" + OVER + "\" \"$1\"") && bootFn.contains("work_over \"$WORK/$1.log\" && return 0")
                        && bootFn.contains("not_started \"$WORK/$1.log\" && return 3")
                        && up.contains("\nnot_started() {\n    grep -qE '\\[(startWebServer|PanelSeparation)\\] NOT STARTED' \"$1\"\n}\n")
                        && !bootFn.contains("start_finished \"$WORK/$1.log\" && return 0")
                        && up.contains("[ $r -eq 0 ] || fail \"$(boot_failure $r first-start)\""));

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    static void await(CountDownLatch l) {
        try {
            if (!l.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("not released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
