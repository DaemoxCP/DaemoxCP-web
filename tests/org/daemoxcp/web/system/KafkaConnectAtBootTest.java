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
 *  6. the Kafka turn held by another operation: Connect not started behind its back, and said.
 *
 * Runs anywhere (no command, no socket):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaConnectAtBootTest
 */
public class KafkaConnectAtBootTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static boolean installed, enabled, running, startWorks;
    static int listensAfter, probes, looks, diesAtLook;
    static final List<String> did = new ArrayList<>();

    /** diesAtLook: Connect runs until that look (1-based), then not; 0 = as "running" says. */
    static void set(boolean inst, boolean en, boolean run, int listenAfter, boolean works, int dies) {
        installed = inst; enabled = en; running = run; listensAfter = listenAfter; startWorks = works; diesAtLook = dies;
        probes = 0; looks = 0; did.clear();
    }

    public static void main(String[] args) throws Exception {
        var sInstalled = KafkaConnectAtBoot.installed; var sEnabled = KafkaConnectAtBoot.enabled; var sRunning = KafkaConnectAtBoot.running;
        var sListens = KafkaConnectAtBoot.kafkaListens; var sStart = KafkaConnectAtBoot.start; Duration sPause = KafkaConnectAtBoot.pause;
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
        } finally {
            KafkaConnectAtBoot.installed = sInstalled; KafkaConnectAtBoot.enabled = sEnabled; KafkaConnectAtBoot.running = sRunning;
            KafkaConnectAtBoot.kafkaListens = sListens; KafkaConnectAtBoot.start = sStart; KafkaConnectAtBoot.pause = sPause;
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
