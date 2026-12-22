package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * Kafka's processes that are still there after {@code service kafka stop} and {@code service kafka_connect stop}
 * (26/11/2026).
 *
 * <p>The full reset of Kafka ended them with {@code pkill -f 'kafka'}: every process with "kafka" anywhere in its
 * command line, whoever owned it (an administrator's {@code tail -f /var/log/kafka/server.log}, a site's script with
 * kafka in its name, a shell in a folder called kafka). Here only the processes of the {@code kafka} user, the one
 * Kafka and Kafka Connect run as and nothing else does, by their exact PID: first asked to end, then, ten seconds
 * later, ended.
 */
public final class KafkaProcesses {

    private static final Logger LOGGER = Logger.getLogger(KafkaProcesses.class.getName());

    private KafkaProcesses() {}

    /** The PIDs in the output of {@code ps -U kafka -o pid=}: one number per line, anything else left out. Pure. */
    static List<Long> parsePids(String psOutput) {
        List<Long> out = new ArrayList<>();
        if (psOutput == null) return out;
        for (String line : psOutput.split("\n")) {
            String t = line.trim();
            if (t.matches("[0-9]{1,10}")) {
                long pid = Long.parseLong(t);
                if (pid > 1) out.add(pid);
            }
        }
        return out;
    }

    /** The PIDs of the kafka user's processes now. */
    static List<Long> pids() {
        // One -o per column: on FreeBSD "-o pid=,command=" would make ",command=" the header (ps(1)).
        return parsePids(Shell.run(Duration.ofSeconds(10), "ps", "-x", "-U", "kafka", "-o", "pid=").output());
    }

    /** Ends what is left of Kafka after its services stopped: how many processes there were. */
    public static int endLeftovers() {
        List<Long> left = pids();
        if (left.isEmpty()) return 0;
        LOGGER.warning("[KafkaProcesses] " + left.size() + " processes of the kafka user still there after the services stopped: "
                + left + ", asked to end");
        for (long pid : left) ProcessHandle.of(pid).filter(KafkaProcesses::kafkas).ifPresent(ProcessHandle::destroy);
        for (int i = 0; i < 10 && !stillThere(left).isEmpty(); i++) {
            try { Thread.sleep(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        List<Long> stubborn = stillThere(left);
        for (long pid : stubborn) ProcessHandle.of(pid).filter(KafkaProcesses::kafkas).ifPresent(ProcessHandle::destroyForcibly);
        if (!stubborn.isEmpty()) LOGGER.warning("[KafkaProcesses] ended by force after ten seconds: " + stubborn);
        return left.size();
    }

    /** A last look before a signal: the process is the kafka user's (when the JDK cannot say whose it is, ps said it). */
    private static boolean kafkas(ProcessHandle h) {
        return h.info().user().map("kafka"::equals).orElse(true);
    }

    /** The PIDs of the list that are still the kafka user's (a PID taken again by another process is left alone). */
    private static List<Long> stillThere(List<Long> pids) {
        List<Long> now = pids();
        List<Long> out = new ArrayList<>();
        for (long p : pids) if (now.contains(p)) out.add(p);
        return out;
    }
}
