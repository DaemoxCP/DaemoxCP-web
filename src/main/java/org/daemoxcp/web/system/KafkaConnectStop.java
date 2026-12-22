package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Kafka Connect stopped for sure (measured 19/12/2026, on the rehearsal of a real web server's move from FreeBSD Web
 * Panel).
 *
 * <p>{@code service kafka_connect stop} sends SIGTERM to daemon(8), which passes it to Connect's JVM and waits for it
 * to end, and rc.subr waits for daemon(8). That JVM hung in its own stop: its REST server's Jetty waited for ever for
 * its threads, minutes after pf had been turned on under the loopback connections Connect had open. The stop ran into
 * its two minutes twice, the JVM stayed, port 8083 closed; {@code service kafka_connect start} found it running, so
 * Kafka Connect no longer answered, and KafkaAuth's way back could not bring it back either.
 *
 * <p>Here the stop, then a look: a JVM of the {@code kafka} user that runs Connect's main class
 * ({@value #MAIN_CLASS}) and is still there is ended by force (SIGKILL), by its exact PID, never Kafka's broker (the
 * same user, another main class), never by a pattern, never another user's process. Connect keeps its offsets in
 * Kafka: a forced end means at most the last events sent again, which Debezium's consumers must take anyway (at least
 * once). daemon(8) ends by itself when its child is gone; if it does not, it is ended the same way.
 */
public final class KafkaConnectStop {

    private static final Logger LOGGER = Logger.getLogger(KafkaConnectStop.class.getName());

    /** The main class of Kafka Connect in distributed mode: only Connect's JVM has it in its command. */
    static final String MAIN_CLASS = "org.apache.kafka.connect.cli.ConnectDistributed";
    /** daemon(8)'s title for Connect (rc.d/kafka_connect: {@code daemon -t kafka_connect}). */
    static final String SUPERVISOR = "daemon: kafka_connect[";

    private KafkaConnectStop() {}

    /**
     * How long the rc.d stop has before what is left is ended by force: the two minutes the panel always gave it. A
     * Connect that ends as it should took 1 to 46 seconds (measured on the VM, 19/12/2026).
     */
    static Duration patience = Duration.ofSeconds(120);
    /** How long a process ended by force has to be gone. */
    static Duration settle = Duration.ofSeconds(10);
    static Duration pause = Duration.ofMillis(500);

    /** The rc.d stop, given its time: true when it ended well. A test answers for it. */
    static Function<Duration, Boolean> serviceStop = d -> Shell.run(d, "/usr/sbin/service", "kafka_connect", "stop").success();
    /** The kafka user's processes: one -o per column (on FreeBSD "-o pid=,command=" makes ",command=" the header). */
    static Supplier<String> ps = () -> Shell.run(Duration.ofSeconds(10),
            "ps", "-ww", "-x", "-U", "kafka", "-o", "user=", "-o", "pid=", "-o", "command=").output();
    /** SIGKILL to one exact PID, after a last look that it is still the kafka user's: true when the signal went. */
    static LongPredicate kill = pid -> ProcessHandle.of(pid)
            .filter(h -> h.info().user().map("kafka"::equals).orElse(true))
            .map(ProcessHandle::destroyForcibly).orElse(false);

    /** One process of the ps output. */
    record Proc(long pid, String user, String command) {
        boolean connect() {
            if (!"kafka".equals(user)) return false;
            String[] words = command.trim().split("\\s+");
            if (words.length < 2 || !(words[0].equals("java") || words[0].endsWith("/java"))) return false;
            for (int i = 1; i < words.length; i++) if (words[i].equals(MAIN_CLASS)) return true;
            return false;
        }
        boolean supervisor() { return "kafka".equals(user) && command.startsWith(SUPERVISOR); }
    }

    /** "user pid command" lines; anything else left out. Pure. */
    static List<Proc> parse(String psOutput) {
        List<Proc> out = new ArrayList<>();
        if (psOutput == null) return out;
        for (String line : psOutput.split("\n")) {
            String[] f = line.trim().split("\\s+", 3);
            if (f.length < 3 || !f[0].matches("[a-z_][a-z0-9_-]{0,31}") || !f[1].matches("[0-9]{1,10}")) continue;
            long pid = Long.parseLong(f[1]);
            if (pid > 1) out.add(new Proc(pid, f[0], f[2]));
        }
        return out;
    }

    /** Connect's JVMs and daemon(8) supervisors now. */
    static List<Proc> connectNow() {
        List<Proc> out = new ArrayList<>();
        for (Proc p : parse(ps.get())) if (p.connect() || p.supervisor()) out.add(p);
        return out;
    }

    /**
     * Stops Kafka Connect: the rc.d stop, then whatever of Connect is left ended by force. True when nothing of
     * Connect runs any more.
     */
    public static synchronized boolean stop() {
        boolean clean = serviceStop.apply(patience);
        List<Proc> left = connectNow();
        if (left.isEmpty()) return true;
        List<Long> jvms = new ArrayList<>(), daemons = new ArrayList<>();
        for (Proc p : left) if (p.connect()) jvms.add(p.pid());
        // The JVM first: daemon(8) ends when its child is gone, and only one that stays after it is ended too.
        for (long pid : jvms) kill.test(pid);
        List<Proc> still = waitGone();
        for (Proc p : still) if (p.supervisor() && kill.test(p.pid())) daemons.add(p.pid());
        if (!still.isEmpty()) still = waitGone();
        if (still.isEmpty()) {
            LOGGER.info("[KafkaConnectStop] DONE: Kafka Connect " + (clean ? "was still running" : "did not end within "
                    + patience.toSeconds() + " s") + " after service kafka_connect stop (its JVM hung in its own stop):"
                    + " ended by force, JVM " + jvms + (daemons.isEmpty() ? "" : ", then daemon(8) " + daemons + ", which stayed after it"));
            return true;
        }
        List<Long> pids = new ArrayList<>();
        for (Proc p : still) pids.add(p.pid());
        LOGGER.warning("[KafkaConnectStop] Kafka Connect is still running after service kafka_connect stop and SIGKILL: " + pids);
        return false;
    }

    /** What is left of Connect once the processes ended by force had their time. */
    private static List<Proc> waitGone() {
        long end = System.nanoTime() + settle.toNanos();
        List<Proc> now = connectNow();
        while (!now.isEmpty() && System.nanoTime() < end) {
            try {
                Thread.sleep(pause.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            now = connectNow();
        }
        return now;
    }
}
