package org.daemoxcp.web.system;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Kafka Connect back after a restart (KafkaConnectAtBoot, 29/11/2026).
 *
 *  1. a restart: Kafka waited for, Connect not running: started once Kafka listens, and said;
 *  2. the race measured on the VM: Kafka waited for, Connect alive at the first looks and giving up at the third:
 *     started all the same;
 *  3. a panel restarted on a running server (Kafka listening at once): one look at Connect, nothing said;
 *  4. not enabled, or Kafka not installed: left alone, not even looked at;
 *  5. Kafka that never listens: said when Connect is down, nothing when it runs; a start that fails: said;
 *  6. the Kafka turn held by another operation: Connect not started behind its back, and said;
 *  7. a work of the start that holds the turn and waits for Connect (24/12/2026, a power cut): a Connect that gives up
 *     meanwhile is started by that wait, once, as soon as Kafka listens; one stopped for good, or that cannot be
 *     started, ends the wait at once;
 *  8. a Kafka whose service runs and does not listen yet is waited for longer than a stopped one.
 *
 * From the project root, reading the update program; no command, no socket:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaConnectAtBootTest
 */
public class KafkaConnectAtBootTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static boolean installed, enabled, running, startWorks, kafkaService;
    /** answersAfter: Connect, running, answers from that question on (1-based), or after its start here. */
    static int listensAfter, probes, looks, diesAtLook, answersAfter, asked;
    static final List<String> did = java.util.Collections.synchronizedList(new ArrayList<>());

    static long starts() { synchronized (did) { return did.stream().filter("start"::equals).count(); } }

    /** diesAtLook: Connect runs until that look (1-based), then not; 0 = as "running" says. */
    static void set(boolean inst, boolean en, boolean run, int listenAfter, boolean works, int dies) {
        installed = inst; enabled = en; running = run; listensAfter = listenAfter; startWorks = works; diesAtLook = dies;
        probes = 0; looks = 0; did.clear(); kafkaService = false; answersAfter = Integer.MAX_VALUE; asked = 0;
    }

    /** BOOT_TIMEOUT of the update program, in seconds. */
    static int bootTimeout() throws Exception {
        String program = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/upgrade/daemoxcp-web-update.sh"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^BOOT_TIMEOUT=(\\d+)").matcher(program);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    public static void main(String[] args) throws Exception {
        var sInstalled = KafkaConnectAtBoot.installed; var sEnabled = KafkaConnectAtBoot.enabled; var sRunning = KafkaConnectAtBoot.running;
        var sListens = KafkaConnectAtBoot.kafkaListens; var sStart = KafkaConnectAtBoot.start; Duration sPause = KafkaConnectAtBoot.pause;
        var sRuns = KafkaConnectAtBoot.kafkaRuns; var sConnectors = KafkaConnectAtBoot.connectors; Duration sLonger = KafkaConnectAtBoot.waitWhileKafkaRuns;
        try {
            KafkaConnectAtBoot.installed = () -> installed;
            KafkaConnectAtBoot.enabled = () -> enabled;
            KafkaConnectAtBoot.running = () -> {
                looks++;
                did.add("look");
                if (diesAtLook > 0 && looks >= diesAtLook && !did.contains("start")) running = false;
                return running;
            };
            KafkaConnectAtBoot.kafkaListens = () -> { did.add("probe"); return ++probes > listensAfter; };
            KafkaConnectAtBoot.start = () -> { did.add("start"); if (startWorks) running = true; return startWorks; };
            KafkaConnectAtBoot.pause = Duration.ofMillis(1);
            KafkaConnectAtBoot.kafkaRuns = () -> kafkaService;
            KafkaConnectAtBoot.connectors = () -> running && (++asked >= answersAfter || did.contains("start")) ? List.of("one") : null;

            System.out.println("== 1. A restart, Connect down ==");
            set(true, true, false, 3, true, 0);
            String r = KafkaConnectAtBoot.run();
            check("Kafka waited for (3 probes), then Connect started, and said (" + r + ")", r != null && r.startsWith("DONE")
                    && did.subList(0, 4).stream().allMatch("probe"::equals) && did.contains("start") && did.indexOf("start") > 4);

            System.out.println("\n== 2. The race: Connect alive at first, giving up after Kafka listens ==");
            set(true, true, true, 2, true, 3);
            r = KafkaConnectAtBoot.run();
            check("started when it gave up, at the third look (" + r + ", " + did + ")", r != null && r.startsWith("DONE") && did.contains("start"));
            set(true, true, true, 2, true, 0);
            r = KafkaConnectAtBoot.run();
            check("  alive through all the looks: nothing done, nothing said (" + looks + " looks)", r == null && !did.contains("start")
                    && looks == KafkaConnectAtBoot.WATCHES);

            System.out.println("\n== 3. The panel restarted on a running server ==");
            set(true, true, true, 0, true, 0);
            check("Kafka listening at once: one look, nothing said", KafkaConnectAtBoot.run() == null && looks == 1 && !did.contains("start"));

            System.out.println("\n== 4. Left alone ==");
            set(true, false, false, 0, true, 0);
            check("not enabled (the administrator stopped it for good): not even looked at", KafkaConnectAtBoot.run() == null && did.isEmpty());
            set(false, true, false, 0, true, 0);
            check("Kafka not installed: nothing", KafkaConnectAtBoot.run() == null && did.isEmpty());

            System.out.println("\n== 5. Kafka never listens, a failing start ==");
            set(true, true, false, Integer.MAX_VALUE, true, 0);
            long t0 = System.nanoTime();
            r = KafkaConnectAtBoot.runFor(Duration.ofMillis(200));
            check("Connect down: not started, said, after the wait (" + r + ")", r != null && r.startsWith("NOT started") && !did.contains("start")
                    && System.nanoTime() - t0 >= Duration.ofMillis(200).toNanos());
            set(true, true, true, Integer.MAX_VALUE, true, 0);
            check("  Connect running all the same: nothing said", KafkaConnectAtBoot.runFor(Duration.ofMillis(50)) == null);
            set(true, true, false, 0, false, 0);
            r = KafkaConnectAtBoot.run();
            check("the start fails: said (" + r + ")", r != null && r.startsWith("NOT started") && r.contains("start failed"));

            System.out.println("\n== 6. The Kafka turn ==");
            String other = "test-other-operation";
            KafkaOperation.take(other, "another operation");
            try {
                set(true, true, false, 0, true, 0);
                r = KafkaConnectAtBoot.run();
                check("held by another operation: Connect not started behind its back, said (" + r + ")", r != null && r.contains("kept the turn")
                        && !did.contains("start"));
            } finally {
                KafkaOperation.release(other);
            }
            set(true, true, false, 0, true, 0);
            check("  released after its own start: the turn free again", KafkaConnectAtBoot.run().startsWith("DONE") && KafkaOperation.holder() == null);

            System.out.println("\n== 7. A work of the start that holds the turn waits for Connect ==");
            String work = "test-start-work";
            KafkaOperation.take(work, "the start's Kafka work");
            Thread boot = null;
            try {
                set(true, true, true, 0, true, 0);
                answersAfter = 4;
                check("Connect alive and slow: its connectors once it answers, not started again",
                        List.of("one").equals(KafkaConnectAtBoot.connectorsWithTurn(Duration.ofSeconds(20))) && starts() == 0);
                // The power cut: Kafka listens at the sixth probe, Connect gives up at the third look; meanwhile the look of the
                // start (run) wants the same turn.
                set(true, true, true, 5, true, 3);
                String[] other7 = {"not ended"};
                boot = new Thread(() -> {
                    try { other7[0] = KafkaConnectAtBoot.run(); } catch (InterruptedException e) { other7[0] = "interrupted"; }
                });
                boot.start();
                t0 = System.nanoTime();
                List<String> names = KafkaConnectAtBoot.connectorsWithTurn(Duration.ofSeconds(20));
                check("Connect gives up during the wait: started by who holds the turn, once Kafka listens (" + names + ")",
                        List.of("one").equals(names) && starts() == 1 && System.nanoTime() - t0 < Duration.ofSeconds(10).toNanos());
                KafkaOperation.release(work);
                boot.join(20_000);
                check("  the look of the start finds it running: nothing done twice, nothing said (" + other7[0] + ")", other7[0] == null && starts() == 1);
                check("  and the turn is free", KafkaOperation.holder() == null);
                KafkaOperation.take(work, "the start's Kafka work");
                set(true, true, true, 6, true, 2);
                KafkaConnectAtBoot.connectorsWithTurn(Duration.ofSeconds(20));
                check("  not before Kafka listens (" + did + ")", starts() == 1 && did.subList(0, did.indexOf("start")).stream().filter("probe"::equals).count() == 7);
                set(true, false, true, 0, true, 2);
                t0 = System.nanoTime();
                check("stopped for good (not enabled any more): not started, the wait over at once",
                        KafkaConnectAtBoot.connectorsWithTurn(Duration.ofSeconds(20)) == null && starts() == 0
                                && System.nanoTime() - t0 < Duration.ofSeconds(5).toNanos());
                set(true, true, true, 0, false, 2);
                t0 = System.nanoTime();
                check("its start fails: tried once, the wait over at once",
                        KafkaConnectAtBoot.connectorsWithTurn(Duration.ofSeconds(20)) == null && starts() == 1
                                && System.nanoTime() - t0 < Duration.ofSeconds(5).toNanos());
                set(true, true, true, 0, true, 0);
                t0 = System.nanoTime();
                check("alive and never answering: the wait ends when it must", KafkaConnectAtBoot.connectorsWithTurn(Duration.ofMillis(200)) == null
                        && starts() == 0 && System.nanoTime() - t0 >= Duration.ofMillis(200).toNanos());
                check("  the turn still of who took it", KafkaOperation.holder() != null);
            } finally {
                KafkaOperation.release(work);
                if (boot != null) boot.join(20_000);
            }

            System.out.println("\n== 8. A Kafka that reads its data again ==");
            KafkaConnectAtBoot.waitWhileKafkaRuns = Duration.ofSeconds(20);
            set(true, true, false, 60, true, 0);
            kafkaService = true;
            r = KafkaConnectAtBoot.runFor(Duration.ofMillis(20));
            check("its service runs: waited for past the short wait, then Connect started (" + r + ")", r != null && r.startsWith("DONE") && probes >= 61);
            KafkaConnectAtBoot.waitWhileKafkaRuns = Duration.ofMillis(300);
            set(true, true, false, Integer.MAX_VALUE, true, 0);
            kafkaService = true;
            t0 = System.nanoTime();
            r = KafkaConnectAtBoot.runFor(Duration.ofMillis(20));
            check("  never listening: the long wait ends too, and it is said (" + r + ")", r != null && r.startsWith("NOT started") && starts() == 0
                    && System.nanoTime() - t0 >= Duration.ofMillis(300).toNanos());
            KafkaConnectAtBoot.waitWhileKafkaRuns = Duration.ofSeconds(20);
            set(true, true, false, Integer.MAX_VALUE, true, 0);
            t0 = System.nanoTime();
            r = KafkaConnectAtBoot.runFor(Duration.ofMillis(50));
            check("  its service stopped: the short wait only", r != null && r.startsWith("NOT started") && System.nanoTime() - t0 < Duration.ofSeconds(5).toNanos());
            check("the long wait under what the update program gives to a start's work", sLonger.toSeconds() + 120 <= bootTimeout());
        } finally {
            KafkaConnectAtBoot.kafkaRuns = sRuns; KafkaConnectAtBoot.connectors = sConnectors; KafkaConnectAtBoot.waitWhileKafkaRuns = sLonger;
            KafkaConnectAtBoot.installed = sInstalled; KafkaConnectAtBoot.enabled = sEnabled; KafkaConnectAtBoot.running = sRunning;
            KafkaConnectAtBoot.kafkaListens = sListens; KafkaConnectAtBoot.start = sStart; KafkaConnectAtBoot.pause = sPause;
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
