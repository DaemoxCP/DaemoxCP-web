package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * A connector whose tables nobody writes keeps its place in MySQL's binary log up to date (22/12/2026).
 *
 * <p>Debezium saves where it has got to only with a change it sends. Measured on the VM: while the tables a connector
 * follows get no change and the rest of MySQL does, the connector runs, its saved place stays in an old binary log, MySQL
 * deletes that log after binlog_expire_logs_seconds, and the next restart of MySQL or of Kafka Connect stops the
 * connector for good ("no longer available on the server"): only a new copy of every row brings it back. It happened on
 * a real server on 20/12/2026. With Debezium's heartbeat ({@link #KEY}) the place is saved every {@link #MILLIS}
 * whatever is written, with MySQL quite still too.
 *
 * <p>The connectors made from now on have it (ConnectorCreation). One made before gets it here, from
 * {@link ConnectorRecovery}'s looks: its task starts again once, so only while it runs, its first copy over, and its
 * saved place in a log MySQL still has. One whose log is already gone is left running as it is: the first change to its
 * tables saves a new place, and it gets its heartbeat then. A task that ran and does not run with the heartbeat gets its
 * configuration of before.
 */
public final class ConnectorHeartbeat {

    private static final Logger LOGGER = Logger.getLogger(ConnectorHeartbeat.class.getName());

    private ConnectorHeartbeat() {}

    /** Debezium's setting, and how often: a small message a minute, in a topic of its own. */
    public static final String KEY = "heartbeat.interval.ms";
    public static final String MILLIS = "60000";
    /** The topic of a connector's heartbeats: this, then its topics' prefix (Debezium's own name for it). */
    public static final String TOPIC_PREFIX = "__debezium-heartbeat.";
    /** On another server's MySQL, whose logs the panel does not list: a place saved since is taken as still there. */
    static final Duration FRESH = Duration.ofDays(1);

    /** The connectors that need nothing more, or that refused it, until the next start; those said to be waiting. */
    private static final Set<String> DONE = new HashSet<>(), WAITING = new HashSet<>();

    /** The system as this class sees it; a test answers for it. */
    static Function<String, JSONObject> config = KafkaConnect::config;
    static Function<String, JSONObject> offsets = n -> KafkaConnect.get(KafkaConnect.connectorPath(n, "/offsets")).json();
    static Function<String, JSONObject> status = KafkaConnect::status;
    /** This machine's MySQL's binary logs by name, or null when they were not read. */
    static Supplier<Set<String>> binaryLogs = ConnectorHeartbeat::readBinaryLogs;
    static BiPredicate<String, JSONObject> putConfig = (n, c) -> KafkaConnect.putJson(KafkaConnect.connectorPath(n, "/config"), c.toString()).ok();
    static LongSupplier epochSeconds = () -> java.time.Instant.now().getEpochSecond();
    /** Connect first stops the task of before, which may still say RUNNING; then how long it is given, look by look. */
    static Duration settle = Duration.ofSeconds(8), pause = Duration.ofSeconds(2), patience = Duration.ofMinutes(1);

    /** The connectors Connect no longer has are forgotten: one made again with the same name is looked at again. */
    static void only(Set<String> names) {
        DONE.retainAll(names);
        WAITING.retainAll(names);
    }

    /** One connector looked at, its /status read just now; true when it was given its heartbeat. */
    static boolean look(String name, JSONObject now) {
        if (DONE.contains(name) || !runs(now)) return false;
        JSONObject c = config.apply(name);
        if (c == null || c.isEmpty()) return false;   // not read: the next look
        if (!needed(c)) {
            DONE.add(name);
            return false;
        }
        JSONObject place = place(offsets.apply(name));
        if (place == null) return false;   // its first copy is not over, or nothing saved yet
        Boolean kept = kept(c, place);
        if (kept == null) return false;
        if (!kept) {
            if (WAITING.add(name)) LOGGER.warning("[ConnectorHeartbeat] the connector " + name + " runs, but its saved place is in a binary log"
                    + " MySQL has deleted or may have: left as it is until one of its tables is written. If it is stopped before, it starts again"
                    + " only with a new copy of its tables (the Kafka page)");
            return false;
        }
        String turn = "connector-heartbeat-" + System.nanoTime();
        if (KafkaOperation.take(turn, org.daemoxcp.web.i18n.I18n.tr("server.kafka.turn.connector")) != null) return false;
        try {
            return give(name, c);
        } finally {
            KafkaOperation.release(turn);
        }
    }

    private static boolean give(String name, JSONObject before) {
        DONE.add(name);
        WAITING.remove(name);
        if (!putConfig.test(name, new JSONObject(before.toString()).put(KEY, MILLIS))) {
            LOGGER.warning("[ConnectorHeartbeat] Kafka Connect did not take the heartbeat of the connector " + name + ": it goes on as before; tried again at the next start");
            return false;
        }
        JSONObject after = waited(name);
        String why = ConnectorRecovery.reason(after);
        // A connection lost meanwhile is ConnectorRecovery's to mend; a log deleted meanwhile, the administrator's.
        if (why.equals("other") || why.equals("refused")) {
            boolean back = putConfig.test(name, before);
            LOGGER.warning("[ConnectorHeartbeat] the connector " + name + " ran and does not run with a heartbeat (" + ConnectorRecovery.cause(ConnectorRecovery.trace(after))
                    + "): " + (back ? "put back as it was" : "NOT put back as it was, look at it on the Kafka page"));
            return false;
        }
        LOGGER.info("[ConnectorHeartbeat] DONE: the connector " + name + " saves its place every " + Integer.parseInt(MILLIS) / 1000
                + " seconds, even when nobody writes its tables" + (runs(after) ? "; it runs" : "; its task is still starting"));
        return true;
    }

    /** The connector's status once its task has started again, or stopped, or {@link #patience} is over. */
    private static JSONObject waited(String name) {
        sleep(settle);
        JSONObject s = status.apply(name);
        for (long waited = 0; waited < patience.toMillis() && !runs(s) && ConnectorRecovery.reason(s).isEmpty(); waited += Math.max(1, pause.toMillis())) {
            sleep(pause);
            s = status.apply(name);
        }
        return s;
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Debezium's MySQL connector without the setting; one written by hand, whatever its value, stays as it is. Pure. */
    static boolean needed(JSONObject config) {
        return config.optString("connector.class").contains("MySqlConnector") && !config.has(KEY);
    }

    /** The connector and every task of it say RUNNING. Pure. */
    static boolean runs(JSONObject status) {
        JSONArray tasks = status == null ? null : status.optJSONArray("tasks");
        if (tasks == null || tasks.isEmpty() || !"RUNNING".equals(KafkaConnect.stateOf(status))) return false;
        for (int i = 0; i < tasks.length(); i++)
            if (tasks.optJSONObject(i) == null || !"RUNNING".equals(tasks.getJSONObject(i).optString("state"))) return false;
        return true;
    }

    /**
     * The place in Connect's answer to /connectors/N/offsets, or null when there is none, or it is one of a first copy
     * that is not over: a task started again there would copy every row from the beginning. Pure.
     */
    static JSONObject place(JSONObject answer) {
        JSONArray all = answer == null ? null : answer.optJSONArray("offsets");
        if (all == null || all.length() != 1 || all.optJSONObject(0) == null) return null;
        JSONObject o = all.getJSONObject(0).optJSONObject("offset");
        if (o == null || o.optString("file", "").isEmpty()) return null;
        boolean copying = o.has("snapshot") && !"false".equals(o.optString("snapshot")) && !o.optBoolean("snapshot_completed", false);
        return copying ? null : o;
    }

    /** Whether MySQL still has the log a place is in: this machine's says so, another's by the place's age; null when not read. */
    private static Boolean kept(JSONObject config, JSONObject place) {
        if (!DebeziumUser.isLocal(config.optString("database.hostname")))
            return epochSeconds.getAsLong() - place.optLong("ts_sec", 0) < FRESH.toSeconds();
        Set<String> logs = binaryLogs.get();
        return logs == null ? null : logs.contains(place.optString("file"));
    }

    private static Set<String> readBinaryLogs() {
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "");
             Statement st = c.createStatement(); ResultSet r = st.executeQuery("SHOW BINARY LOGS")) {
            Set<String> names = new HashSet<>();
            while (r.next()) names.add(r.getString(1));
            return names;
        } catch (java.sql.SQLException | RuntimeException e) {
            LOGGER.info("[ConnectorHeartbeat] MySQL's binary logs not read: " + org.daemoxcp.web.db.MysqlLocal.said(e));
            return null;
        }
    }

    /** For a test: nothing remembered. */
    static void forget() {
        DONE.clear();
        WAITING.clear();
    }
}
