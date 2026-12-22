package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Kafka Connect stopped for sure (KafkaConnectStop, 19/12/2026).
 *
 *  1. ps's lines: only the kafka user's JVM with Connect's main class is Connect, and daemon(8) titled kafka_connect
 *     its supervisor; Kafka's broker (the same user, another main class), another user's process with the same
 *     command, a shell with the class name as text, a longer class name, and lines that are not processes, never;
 *  2. a stop that ends well: nothing ended by force, nothing said;
 *  3. a stop that hangs (the rc.d stop runs out of its time, the JVM stays): the JVM ended by force by its exact PID,
 *     the broker and its daemon(8) left alone, said in the log as done, without a daemon(8) that ended by itself;
 *  4. a daemon(8) that stays after its child: ended the same way, after the JVM;
 *  5. a JVM that is still there after SIGKILL: false, said as a warning with its PID;
 *  6. Connect not running: nothing ended, nothing said;
 *  7. in the sources: KafkaAuth, KafkaSettings and DebeziumPluginRights stop Connect with it; no other rc.d stop or
 *     restart of Connect but the page's own buttons (KafkaServices) and the full reset (KafkaFullCleanup, which ends
 *     every leftover after it).
 *
 * Anywhere (nothing real is stopped): java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaConnectStopTest
 */
public class KafkaConnectStopTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final String JVM = "/usr/local/openjdk25/bin/java -Dkafka_connect.log.dir=/var/log/kafka"
            + " -Dlog4j2.configurationFile=/usr/local/etc/kafka/connect-log4j2.yaml -cp :/usr/local/share/java/kafka/libs/*"
            + " org.apache.kafka.connect.cli.ConnectDistributed /usr/local/etc/kafka/connect-distributed.properties";
    static final String BROKER = "/usr/local/openjdk25/bin/java -Dkafka.logs.dir=/var/log/kafka -cp :/usr/local/share/java/kafka/libs/*"
            + " kafka.Kafka /usr/local/etc/kafka/server.properties";

    /** The fake machine: PID -> "user command", in ps's order. */
    static final Map<Long, String> procs = new LinkedHashMap<>();
    static final List<Long> killed = new ArrayList<>();
    static boolean stopEndsWell, daemonFollowsChild, jvmSurvives;
    static Duration stopGot;

    static void machine() {
        procs.clear();
        killed.clear();
        procs.put(17984L, "kafka daemon: kafka_connect[18006] (daemon)");
        procs.put(18006L, "kafka " + JVM);
        procs.put(19889L, "kafka daemon: kafka[20023] (daemon)");
        procs.put(20023L, "kafka " + BROKER);
    }

    static String psNow() {
        StringBuilder b = new StringBuilder();
        for (var e : procs.entrySet()) {
            String[] uc = e.getValue().split(" ", 2);
            b.append(uc[0]).append(' ').append(e.getKey()).append(' ').append(uc[1]).append('\n');
        }
        return b.toString();
    }

    /** What the class said while it ran. */
    static String said(Runnable r) {
        StringBuilder out = new StringBuilder();
        Logger l = Logger.getLogger(KafkaConnectStop.class.getName());
        Handler h = new Handler() {
            @Override public void publish(LogRecord rec) { out.append(rec.getLevel()).append(": ").append(rec.getMessage()).append('\n'); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        l.addHandler(h);
        try { r.run(); } finally { l.removeHandler(h); }
        return out.toString();
    }

    public static void main(String[] args) throws Exception {
        Function<Duration, Boolean> sStop = KafkaConnectStop.serviceStop;
        Supplier<String> sPs = KafkaConnectStop.ps;
        LongPredicate sKill = KafkaConnectStop.kill;
        Duration sSettle = KafkaConnectStop.settle, sPause = KafkaConnectStop.pause;
        try {
            KafkaConnectStop.settle = Duration.ofMillis(300);
            KafkaConnectStop.pause = Duration.ofMillis(20);
            KafkaConnectStop.ps = KafkaConnectStopTest::psNow;
            KafkaConnectStop.serviceStop = d -> {
                stopGot = d;
                if (stopEndsWell) { procs.remove(18006L); procs.remove(17984L); }
                return stopEndsWell;
            };
            KafkaConnectStop.kill = pid -> {
                killed.add(pid);
                if (!procs.containsKey(pid)) return false;
                if (pid == 18006L && jvmSurvives) return true;
                procs.remove(pid);
                if (pid == 18006L && daemonFollowsChild) procs.remove(17984L);
                return true;
            };

            System.out.println("== 1. ps's lines ==");
            String lines = String.join("\n",
                    "",
                    "USER PID COMMAND",
                    "kafka abc " + JVM,
                    "kafka 17984 daemon: kafka_connect[18006] (daemon)",
                    "kafka 18006 " + JVM,
                    "kafka 19889 daemon: kafka[20023] (daemon)",
                    "kafka 20023 " + BROKER,
                    "root 555 " + JVM,
                    "kafka 600 /bin/sh -c echo org.apache.kafka.connect.cli.ConnectDistributed",
                    "kafka 601 /usr/local/bin/java -cp x org.apache.kafka.connect.cli.ConnectDistributedX",
                    "kafka 1 " + JVM);
            List<KafkaConnectStop.Proc> parsed = KafkaConnectStop.parse(lines);
            List<Long> connect = new ArrayList<>(), supervisors = new ArrayList<>();
            for (var p : parsed) {
                if (p.connect()) connect.add(p.pid());
                if (p.supervisor()) supervisors.add(p.pid());
            }
            check("only the kafka user's JVM with Connect's main class is Connect: " + connect, connect.equals(List.of(18006L)));
            check("only daemon(8) titled kafka_connect is its supervisor: " + supervisors, supervisors.equals(List.of(17984L)));
            check("lines that are not processes left out (header, a PID that is not a number, PID 1): " + parsed.size() + " of 11",
                    parsed.size() == 7);
            check("nothing from no output", KafkaConnectStop.parse(null).isEmpty() && KafkaConnectStop.parse("").isEmpty());

            System.out.println("\n== 2. A stop that ends well ==");
            machine();
            stopEndsWell = true; daemonFollowsChild = true; jvmSurvives = false;
            boolean[] r = new boolean[1];
            String s = said(() -> r[0] = KafkaConnectStop.stop());
            check("stopped", r[0]);
            check("the rc.d stop had its two minutes: " + stopGot, Duration.ofSeconds(120).equals(stopGot));
            check("nothing ended by force: " + killed, killed.isEmpty());
            check("nothing said: [" + s.trim() + "]", s.isEmpty());
            check("the broker still runs", procs.containsKey(20023L) && procs.containsKey(19889L));

            System.out.println("\n== 3. A stop that hangs ==");
            machine();
            stopEndsWell = false; daemonFollowsChild = true; jvmSurvives = false;
            s = said(() -> r[0] = KafkaConnectStop.stop());
            check("stopped", r[0]);
            check("only Connect's JVM ended by force, by its PID: " + killed, killed.equals(List.of(18006L)));
            check("the broker and its daemon(8) left alone", procs.containsKey(20023L) && procs.containsKey(19889L));
            check("said as done, with the PID: [" + s.trim() + "]",
                    s.startsWith("INFO: [KafkaConnectStop] DONE:") && s.contains("did not end within 120 s") && s.contains("JVM [18006]")
                            && !s.contains("daemon(8) [") && !s.contains("WARNING"));

            System.out.println("\n== 4. A daemon(8) that stays after its child ==");
            machine();
            stopEndsWell = false; daemonFollowsChild = false; jvmSurvives = false;
            s = said(() -> r[0] = KafkaConnectStop.stop());
            check("stopped", r[0]);
            check("the JVM first, then daemon(8): " + killed, killed.equals(List.of(18006L, 17984L)));
            check("the broker and its daemon(8) left alone", procs.containsKey(20023L) && procs.containsKey(19889L));
            check("said as done: [" + s.trim() + "]", s.startsWith("INFO: [KafkaConnectStop] DONE:") && s.contains("then daemon(8) [17984], which stayed after it"));

            System.out.println("\n== 5. A JVM still there after SIGKILL ==");
            machine();
            stopEndsWell = false; daemonFollowsChild = true; jvmSurvives = true;
            s = said(() -> r[0] = KafkaConnectStop.stop());
            check("not stopped: false", !r[0]);
            check("said as a warning, with its PID: [" + s.trim() + "]",
                    s.startsWith("WARNING: [KafkaConnectStop]") && s.contains("18006") && !s.contains("DONE"));
            check("the broker never touched: " + killed, !killed.contains(20023L) && !killed.contains(19889L));

            System.out.println("\n== 6. Connect not running ==");
            machine();
            procs.remove(18006L); procs.remove(17984L);
            stopEndsWell = false; daemonFollowsChild = true; jvmSurvives = false;
            s = said(() -> r[0] = KafkaConnectStop.stop());
            check("nothing of Connect runs: true", r[0]);
            check("nothing ended, nothing said: " + killed + " [" + s.trim() + "]", killed.isEmpty() && s.isEmpty());

            System.out.println("\n== 7. In the sources ==");
            Path src = Path.of("src/main/java/org/daemoxcp/web");
            if (!Files.isDirectory(src)) {
                check("the sources are here (run from the folder with src/)", false);
            } else {
                String auth = Files.readString(src.resolve("system/KafkaAuth.java"));
                check("KafkaAuth stops Connect with it, twice (turning on, and its way back), and stops when it cannot",
                        auth.split("KafkaConnectStop\\.stop\\(\\)", -1).length - 1 == 2
                                && auth.contains("if (!KafkaConnectStop.stop()) {"));
                check("KafkaSettings stops Connect with it",
                        Files.readString(src.resolve("handlers/kafka/KafkaSettings.java")).contains("KafkaConnectStop.stop()"));
                check("DebeziumPluginRights restarts Connect with it, then starts it",
                        Files.readString(src.resolve("system/DebeziumPluginRights.java"))
                                .contains("restart = () -> KafkaConnectStop.stop()"));
                List<String> others = new ArrayList<>();
                try (Stream<Path> files = Files.walk(src)) {
                    for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                        String name = f.getFileName().toString();
                        if (name.equals("KafkaConnectStop.java") || name.equals("KafkaServices.java") || name.equals("KafkaFullCleanup.java")) continue;
                        String code = Files.readString(f);
                        if (code.contains("\"kafka_connect\", \"stop\"") || code.contains("\"kafka_connect\", \"restart\"")) others.add(name);
                    }
                }
                check("no other rc.d stop or restart of Connect in the sources: " + others, others.isEmpty());
            }
        } finally {
            KafkaConnectStop.serviceStop = sStop;
            KafkaConnectStop.ps = sPs;
            KafkaConnectStop.kill = sKill;
            KafkaConnectStop.settle = sSettle;
            KafkaConnectStop.pause = sPause;
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
