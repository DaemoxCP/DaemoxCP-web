package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A connector stopped by a lost connection runs again by itself (22/12/2026).
 *
 * <p>Measured on a real server and on a clone of it, Debezium 3 on MySQL 8.4: every restart of MySQL (its update, a
 * change to its configuration, a new certificate) stops the connector's task for good, "EOFException: Failed to read
 * next byte from position N"; and at every start of the server Kafka Connect starts before MySQL, so the task ends with
 * "Communications link failure" and stays so. Kafka Connect never starts a failed task again: the connector says
 * RUNNING, its task FAILED, and nothing reaches Kafka until somebody presses the button on the Kafka page. After
 * binlog_expire_logs_seconds MySQL deletes the changes the connector had not read, and only a new snapshot brings it
 * back. Restarted before that, it goes on from its offsets and loses nothing.
 *
 * <p>So, every {@link #EVERY}: a task that failed because a connection was lost ({@link #lost}) is restarted once its
 * MySQL answers, each new try after a longer wait ({@link #WAITS}), then every hour, never given up; meanwhile
 * the home page, the Kafka page and the periodic report say it. Left alone: a connector paused or stopped by
 * the administrator; a task that failed for any other reason (its data, a missing binary log, a refused password),
 * which a restart would only repeat; and everything while another operation holds Kafka's turn or the packages'.
 */
public final class ConnectorRecovery {

    private static final Logger LOGGER = Logger.getLogger(ConnectorRecovery.class.getName());

    private ConnectorRecovery() {}

    static final Duration EVERY = Duration.ofSeconds(30);
    /** Minutes before each try, from the one before it: the first at once, then the last wait again and again. */
    static final int[] WAITS = {0, 1, 2, 5, 15, 60};
    /** A task that has run this long since its last restart starts again from the first wait if it fails. */
    static final Duration STEADY = Duration.ofMinutes(10);

    /**
     * What a lost connection leaves in a task's trace: MySQL's (JDBC's and the binary log's reader's), and Kafka's. Each
     * is an exception's own name or MySQL's own words, never a word that could be in the data of a row.
     */
    private static final Pattern LOST = Pattern.compile("(java\\.io\\.EOFException|java\\.net\\.(?:Socket|Connect|SocketTimeout|NoRouteToHost|UnknownHost)Exception"
            + "|com\\.mysql\\.cj(?:\\.jdbc)?\\.exceptions\\.(?:CommunicationsException|CJCommunicationsException|ConnectionIsClosedException)"
            + "|java\\.sql\\.SQLNonTransientConnectionException"
            + "|Communications link failure|Server shutdown in progress"
            + "|org\\.apache\\.kafka\\.common\\.errors\\.(?:Timeout|Disconnect|Network|NotLeaderOrFollower|CoordinatorNotAvailable)Exception)");
    /** MySQL has deleted the binary log the connector had got to: Debezium's words (measured), and MySQL's. */
    private static final Pattern BINLOG_GONE = Pattern.compile("no longer available on the server|Could not find first log file|purged required binary logs");
    /** What a restart cannot mend, even when a lost connection is in the same trace. */
    private static final Pattern NOT_MENDED = Pattern.compile(BINLOG_GONE.pattern() + "|Access denied|[Aa]uthenticat\\w*Exception|[Aa]uthorizationException|DataException|SchemaException|ParsingException");

    /** One connector's tries: how many, when the last was, when the next may be; what has been said of it. */
    private static final class Tries {
        int done;
        long last, next;
        boolean saidRunning;
    }

    private static final Map<String, Tries> TRIES = new HashMap<>();
    /** The connectors failed for another reason, said once each. */
    private static final Map<String, Boolean> OTHER = new HashMap<>();
    /** Since when each connector is seen failed: what the home page says ({@link #stopped}), read by its requests. */
    private static final Map<String, Long> SINCE = new java.util.concurrent.ConcurrentHashMap<>();
    /** A connector failed for less than this is not said on the home page: the panel is restarting it. */
    static final Duration SAID_AFTER = Duration.ofMinutes(3);

    /** The system as this class sees it; a test answers for it. */
    static BooleanSupplier installed = () -> org.daemoxcp.web.Main.dbManager != null
            && org.daemoxcp.web.Main.dbManager.isServiceInstalled("kafka");
    static BooleanSupplier packagesBusy = () -> PackageQueue.holder() != null;
    /** Each connector's /status by its name, or null when Connect does not answer. */
    static Supplier<Map<String, JSONObject>> statuses = ConnectorRecovery::readStatuses;
    static Function<String, JSONObject> config = KafkaConnect::config;
    static Predicate<JSONObject> databaseAnswers = ConnectorRecovery::answers;
    /** Only the tasks that failed, and the connector itself if it did: a task that runs is not touched. */
    static Predicate<String> restart = n -> KafkaConnect.post(KafkaConnect.connectorPath(n, "/restart?includeTasks=true&onlyFailed=true"), "").ok();
    static LongSupplier clock = System::nanoTime;
    /** One that runs without a heartbeat gets it (ConnectorHeartbeat). */
    static java.util.function.BiPredicate<String, JSONObject> heartbeat = ConnectorHeartbeat::look;

    private static final Object LOCK = new Object();
    private static ScheduledExecutorService scheduler;

    /** In the panel the service starts: the first look a minute after the start, when its own work on Kafka is over. */
    public static void start() {
        synchronized (LOCK) {
            if (scheduler != null) return;
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "connector-recovery");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    look();
                } catch (Throwable e) {
                    // Throwable: what leaves a periodic task stops all its later runs (PeriodicTasksTest).
                    LOGGER.log(Level.WARNING, "[ConnectorRecovery] the connectors not looked at: " + e.getClass().getSimpleName(), e);
                }
            }, 60, EVERY.toSeconds(), TimeUnit.SECONDS);
        }
    }

    /** One look at every connector; the names restarted. */
    static List<String> look() {
        List<String> restarted = new ArrayList<>();
        if (!installed.getAsBoolean()) {
            SINCE.clear();
            return restarted;
        }
        if (packagesBusy.getAsBoolean() || KafkaOperation.holder() != null) return restarted;
        Map<String, JSONObject> all = statuses.get();
        if (all == null) return restarted;
        TRIES.keySet().retainAll(all.keySet());
        OTHER.keySet().retainAll(all.keySet());
        SINCE.keySet().retainAll(all.keySet());
        ConnectorHeartbeat.only(all.keySet());
        for (Map.Entry<String, JSONObject> e : all.entrySet()) {
            if (lookAt(e.getKey(), e.getValue())) restarted.add(e.getKey());
            else heartbeat.test(e.getKey(), e.getValue());
        }
        return restarted;
    }

    private static boolean lookAt(String name, JSONObject status) {
        JSONObject connector = status.optJSONObject("connector");
        String own = connector == null ? "" : connector.optString("state", "");
        // Paused or stopped by the administrator: its task stays as it is, and the count starts again.
        if ("PAUSED".equals(own) || "STOPPED".equals(own)) {
            TRIES.remove(name);
            OTHER.remove(name);
            SINCE.remove(name);
            return false;
        }
        Tries t = TRIES.get(name);
        long now = clock.getAsLong();
        String state = KafkaConnect.stateOf(status);
        if (!"FAILED".equals(state)) {
            OTHER.remove(name);
            SINCE.remove(name);
            if (t == null || !"RUNNING".equals(state) || !hasTask(status)) return false;
            if (!t.saidRunning) {
                t.saidRunning = true;
                LOGGER.info("[ConnectorRecovery] the connector " + name + " runs again, from where it had got to");
            }
            if (now - t.last >= STEADY.toNanos()) TRIES.remove(name);
            return false;
        }
        SINCE.putIfAbsent(name, now);
        String trace = trace(status), why = lost(trace);
        if (why == null) {
            // In lowercase, as ConnectorOwnUsers: the update program reads FAILED in a line of a start as a failure.
            if (OTHER.put(name, true) == null)
                LOGGER.warning("[ConnectorRecovery] the connector " + name + " has failed for a reason a restart does not mend (" + cause(trace)
                        + "): left as it is, look at it on the Kafka page");
            return false;
        }
        OTHER.remove(name);
        if (t == null) TRIES.put(name, t = new Tries());
        if (t.done > 0 && now < t.next) return false;
        // Its MySQL still down: no try is spent on it, the next look asks again.
        if (!databaseAnswers.test(config.apply(name))) return false;
        String turn = "connector-recovery-" + System.nanoTime();
        if (KafkaOperation.take(turn, org.daemoxcp.web.i18n.I18n.tr("server.kafka.turn.connectorBack")) != null) return false;
        boolean taken;
        try {
            taken = restart.test(name);
        } finally {
            KafkaOperation.release(turn);
        }
        t.done++;
        t.last = now;
        t.next = now + TimeUnit.MINUTES.toNanos(WAITS[Math.min(t.done, WAITS.length - 1)]);
        t.saidRunning = false;
        LOGGER.info("[ConnectorRecovery] the connector " + name + " was stopped by a lost connection (" + why + "): "
                + (taken ? "its task restarted" : "Kafka Connect did not take the restart") + ", try " + t.done);
        if (t.done == WAITS.length) LOGGER.warning("[ConnectorRecovery] the connector " + name + " keeps stopping (" + why
                + "): from now on tried again every hour; look at it on the Kafka page");
        return taken;
    }

    /** How many connectors have been failed for {@link #SAID_AFTER} or more: the home page says so. No call to Connect. */
    public static int stopped() {
        long now = clock.getAsLong();
        return (int) SINCE.values().stream().filter(since -> now - since >= SAID_AFTER.toNanos()).count();
    }

    /**
     * Why a connector failed, as the Kafka page says it: "connection" (this class restarts it), "binlog" (MySQL has
     * deleted what it had not read: only a new copy brings it back), "refused" (its user or password), "other"; "" when
     * it has not failed. Pure.
     */
    public static String reason(JSONObject status) {
        if (status == null || !"FAILED".equals(KafkaConnect.stateOf(status))) return "";
        String trace = trace(status);
        if (BINLOG_GONE.matcher(trace).find()) return "binlog";
        if (lost(trace) != null) return "connection";
        return trace.contains("Access denied") ? "refused" : "other";
    }

    /** What says a connection was lost in a task's trace (the exception's short name, or MySQL's words), or null. Pure. */
    static String lost(String trace) {
        if (trace == null || trace.isEmpty() || NOT_MENDED.matcher(trace).find()) return null;
        Matcher m = LOST.matcher(trace);
        if (!m.find()) return null;
        String found = m.group(1);
        return found.contains(" ") ? found : found.substring(found.lastIndexOf('.') + 1);
    }

    /** The name of the last exception of a trace, for the log: never its message, which can carry a row's data. Pure. */
    static String cause(String trace) {
        String name = "no reason given";
        Matcher m = Pattern.compile("(?m)^(?:Caused by: )?(?:[a-z][A-Za-z0-9_]*\\.)+([A-Z][A-Za-z0-9_$]*(?:Exception|Error))\\b").matcher(trace == null ? "" : trace);
        while (m.find()) name = m.group(1);
        return name;
    }

    /** The traces of the connector and of its tasks that failed, one after the other. Pure. */
    static String trace(JSONObject status) {
        StringBuilder b = new StringBuilder();
        JSONObject c = status.optJSONObject("connector");
        if (c != null && "FAILED".equals(c.optString("state"))) b.append(c.optString("trace", "")).append('\n');
        JSONArray tasks = status.optJSONArray("tasks");
        for (int i = 0; tasks != null && i < tasks.length(); i++) {
            JSONObject t = tasks.optJSONObject(i);
            if (t != null && "FAILED".equals(t.optString("state"))) b.append(t.optString("trace", "")).append('\n');
        }
        return b.toString();
    }

    private static boolean hasTask(JSONObject status) {
        JSONArray tasks = status.optJSONArray("tasks");
        return tasks != null && !tasks.isEmpty();
    }

    /** Whether the connector's MySQL takes a connection now. One that names no MySQL is not waited for. */
    private static boolean answers(JSONObject c) {
        String host = c.optString("database.hostname", "");
        if (host.isEmpty()) return true;
        int port;
        try {
            port = Integer.parseInt(c.optString("database.port", "3306").trim());
        } catch (NumberFormatException e) {
            return true;
        }
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 3000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static Map<String, JSONObject> readStatuses() {
        KafkaConnect.Reply r = KafkaConnect.get("/connectors?expand=status");
        return r.ok() ? statusesOf(r.json()) : null;
    }

    /** Connect's answer to /connectors?expand=status as each connector's status; a name the panel does not accept left out. Pure. */
    static Map<String, JSONObject> statusesOf(JSONObject answer) {
        Map<String, JSONObject> out = new TreeMap<>();
        for (String n : answer.keySet()) {
            JSONObject one = answer.optJSONObject(n), status = one == null ? null : one.optJSONObject("status");
            if (KafkaConnect.validName(n) && status != null) out.put(n, status);
        }
        return out;
    }

    /** For a test: nothing remembered. */
    static void forget() {
        TRIES.clear();
        OTHER.clear();
        SINCE.clear();
    }
}
