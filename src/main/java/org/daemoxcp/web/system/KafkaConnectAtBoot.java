package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Kafka Connect back after a restart of the server (29/11/2026).
 *
 * <p>Measured on the VM after the guided restart of group C part 5: Kafka Connect, enabled, started together with
 * Kafka, found 127.0.0.1:9092 not yet listening (Connect's admin client gave up at 11:06:40.07, Kafka said "Awaiting
 * socket connections on 127.0.0.1:9092" at 11:06:40.41) and exited; Kafka came back, Connect did not, and the
 * connectors stood still until someone started it by hand. At the next restart Connect won the same race by itself:
 * it is a race, and Connect may still be alive, trying, when the panel looks, and give up just after. The port's
 * rc.d/kafka_connect requires only NETWORKING SERVERS DAEMON; "REQUIRE: kafka" would not be enough either, since
 * "service kafka start" returns before Kafka listens.
 *
 * <p>So, at the panel's start (its rc.d requires LOGIN, after both), in the background: if Kafka is installed and
 * kafka_connect enabled, it waits for Kafka to listen (up to {@link #WAIT_FOR_KAFKA}). If Kafka had to be waited for
 * (a restart of the server), it then watches Connect for {@link #WATCHES} looks {@link #pause} apart, and starts it if
 * it is not running at any of them; otherwise (the panel restarted on a running server) one look. The Kafka turn
 * (KafkaOperation) is taken only to start it, never while waiting. A Connect that stays up, or is not enabled, is left
 * alone and nothing is said.
 *
 * <p>Found on 24/12/2026, the power of the VM cut in the middle of an update of Java: the other work of the start
 * (KafkaAuth's, with the connectors of before) held that turn while it waited for Connect to answer, ten minutes at
 * most; Connect, alive when it looked, gave up three seconds before Kafka listened; and here nobody could start it until
 * the turn came free. So whoever waits for Connect with the turn does it with {@link #connectorsWithTurn}, which starts
 * it itself. The same day Kafka, reading its data again after the cut, took two minutes to listen: a Kafka whose service
 * runs is now waited for longer ({@link #waitWhileKafkaRuns}).
 */
public final class KafkaConnectAtBoot {

    private static final Logger LOGGER = Logger.getLogger(KafkaConnectAtBoot.class.getName());

    private KafkaConnectAtBoot() {}

    static final Duration WAIT_FOR_KAFKA = Duration.ofMinutes(3);
    /**
     * A Kafka whose service runs and does not listen yet reads its data again after a power cut: waited for this long.
     * Under the fifteen minutes the update program gives to a start's work (BOOT_TIMEOUT in daemoxcp-web-update).
     */
    static Duration waitWhileKafkaRuns = Duration.ofMinutes(10);
    /** After Kafka had to be waited for: this many looks at Connect, {@link #pause} apart (a minute). */
    static final int WATCHES = 12;

    /** The system as this class sees it; a test answers for it. */
    static BooleanSupplier installed = () -> org.daemoxcp.web.Main.dbManager != null
            && org.daemoxcp.web.Main.dbManager.isServiceInstalled("kafka");
    static BooleanSupplier enabled = () -> org.daemoxcp.web.util.RcValue.on(
            Shell.run(Duration.ofSeconds(10), "/usr/sbin/sysrc", "-n", "kafka_connect_enable").output());
    static BooleanSupplier running = () -> Shell.run(Duration.ofSeconds(15), "/usr/sbin/service", "kafka_connect", "status").success();
    static BooleanSupplier kafkaListens = () -> {
        String[] hp = KafkaAuth.BOOTSTRAP.split(":");
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(hp[0], Integer.parseInt(hp[1])), 2000);
            return true;
        } catch (Exception e) {
            return false;
        }
    };
    static BooleanSupplier kafkaRuns = () -> Shell.run(Duration.ofSeconds(15), "/usr/sbin/service", "kafka", "status").success();
    /** The connectors' names, or null while Connect does not answer. */
    static Supplier<List<String>> connectors = KafkaConnect::connectors;
    static BooleanSupplier start = () -> Shell.run(Duration.ofSeconds(120), "/usr/sbin/service", "kafka_connect", "start").success();
    static Duration pause = Duration.ofSeconds(5);

    /** At every start of the panel (RootPartStart.bootRepairs), as root, in a thread of its own. */
    public static void startAtBoot() {
        StartWork.start("kafka-connect-at-boot", () -> {
            try {
                say(run());
            } catch (Throwable e) {
                LOGGER.warning("[KafkaConnectAtBoot] not checked at this start: " + e.getClass().getSimpleName());
            }
        });
    }

    private static void say(String r) {
        if (r == null) return;
        if (r.startsWith("DONE")) LOGGER.info("[KafkaConnectAtBoot] " + r);
        else LOGGER.warning("[KafkaConnectAtBoot] " + r);
    }

    /**
     * The connectors' names once Connect answers, for a work of the start that HOLDS the Kafka turn and found Connect
     * running (DebeziumTls.migrateTls): waited for at most {@code most}. Nobody else can start Connect meanwhile, so one
     * that gives up during the wait (enabled, and not running any more) is started here as soon as Kafka listens, once.
     * Null when it does not answer in time, is stopped for good, or cannot be started: the turn then comes free, and
     * {@link #run} looks at it too.
     */
    public static List<String> connectorsWithTurn(Duration most) throws InterruptedException {
        long until = System.nanoTime() + most.toNanos();
        boolean started = false;
        while (true) {
            List<String> names = connectors.get();
            if (names != null) return names;
            if (!running.getAsBoolean()) {
                if (started || !enabled.getAsBoolean()) return null;
                if (kafkaListens.getAsBoolean()) {
                    String r = startNow();
                    say(r);
                    if (r != null && !r.startsWith("DONE")) return null;
                    started = true;
                }
            }
            if (System.nanoTime() >= until) return null;
            Thread.sleep(pause.toMillis());
        }
    }

    /** What was done, or null when there was nothing to do. */
    static String run() throws InterruptedException {
        return runFor(WAIT_FOR_KAFKA);
    }

    static String runFor(Duration wait) throws InterruptedException {
        if (!installed.getAsBoolean() || !enabled.getAsBoolean()) return null;
        long from = System.nanoTime(), until = from + wait.toNanos(), last = from + waitWhileKafkaRuns.toNanos();
        boolean listens, waited = false;
        while (!(listens = kafkaListens.getAsBoolean())
                && (System.nanoTime() < until || System.nanoTime() < last && kafkaRuns.getAsBoolean())) {
            waited = true;
            Thread.sleep(pause.toMillis());
        }
        if (!listens)
            return running.getAsBoolean() ? null : "NOT started: Kafka Connect is enabled but not running, and Kafka does not listen on "
                    + KafkaAuth.BOOTSTRAP + " after " + Duration.ofNanos(System.nanoTime() - from).toSeconds() + " seconds (look at service kafka status)";
        // Kafka had to be waited for: the server has just started, and Connect may still give up after this moment.
        int looks = waited ? WATCHES : 1;
        for (int i = 0; i < looks; i++) {
            if (!running.getAsBoolean()) return startIt();
            if (i + 1 < looks) Thread.sleep(pause.toMillis());
        }
        return null;
    }

    /** Connect started, with the Kafka turn; what was done. */
    private static String startIt() throws InterruptedException {
        String turn = "kafka-connect-at-boot-" + System.nanoTime();
        boolean taken = false;
        for (int i = 0; i < 40 && !(taken = KafkaOperation.take(turn, org.daemoxcp.web.i18n.I18n.tr("server.kafka.turn.connectBack")) == null); i++)
            Thread.sleep(Math.max(1, pause.toMillis() * 3));
        if (!taken)
            return running.getAsBoolean() ? null
                    : "NOT started: Kafka Connect is enabled but not running, and another Kafka operation kept the turn";
        try {
            return startNow();
        } finally {
            KafkaOperation.release(turn);
        }
    }

    /** Connect started by whoever holds the Kafka turn; what was done, null when it runs already. */
    private static String startNow() throws InterruptedException {
        if (running.getAsBoolean()) return null;   // someone started it meanwhile
        boolean started = start.getAsBoolean();
        // Its pid file comes a moment after the start: up to six looks for "service kafka_connect status" to see it.
        boolean up = false;
        for (int i = 0; started && i < 6 && !(up = running.getAsBoolean()); i++) Thread.sleep(pause.toMillis());
        if (!up)
            return "NOT started: Kafka Connect is enabled but not running, and service kafka_connect start failed (look at /var/log/messages)";
        return "DONE: Kafka Connect was enabled but not running (at a restart it starts before Kafka listens and gives up): started"
                + " once Kafka listened";
    }
}
