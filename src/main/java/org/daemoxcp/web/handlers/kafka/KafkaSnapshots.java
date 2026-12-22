package org.daemoxcp.web.handlers.kafka;

import java.nio.file.FileStore;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.KafkaConnect;
import org.daemoxcp.web.system.RunAs;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The Debezium snapshot's progress and each connector's phase, both kept a while, and the orphan topics: listed and
 * deleted.
 *
 * <p>Split out of {@link KafkaMaintenance} (CLASS-SPLIT.md, stage 4); in the pages' shape (PAGES-SHAPE.md section 7,
 * 06/12/2026): Connect or Kafka not answering said with its status, never as an answer; the size of Kafka's data
 * measured by du as kafka without a shell, the free space by Java, Connect's lines read by Java (until then du, df,
 * grep, tail and awk through sh -c as root); the configurations read as JSON; a connector's phase only for a connector
 * Connect has; and a topic judged an orphan only when the panel can tell for sure that nothing feeds or reads it (until
 * then a topic of a connector with a name the panel does not accept, of a connector whose configuration did not come,
 * of a connector that renames its topics, a sink's topic, a transaction topic, a table matched by a pattern or in
 * another case could be offered for deletion). Each deleted topic in the audit log.
 */
final class KafkaSnapshots {

    private KafkaSnapshots() {}

    /** Kafka's data folder, kafka's: measured as kafka. */
    static final String KAFKA_DATA = "/var/db/kafka";
    /** The file system the free space is said of. */
    static final String DATA_PARENT = "/var/db";
    /** Where Kafka Connect's lines can be, in folders only root writes: the system's logs and Connect's own file. */
    static final List<String> CONNECT_LOGS = List.of("/var/log/messages", "/var/log/daemon.log", "/var/log/all.log",
            "/var/log/kafka-connect.log");
    /** At most this many of Connect's lines are shown, its access log's left out. */
    static final int PHASE_LOG_LINES = 10;

    // Seams for the tests (KafkaSnapshotsTest): a command run as kafka, a connector's last record in connect-offsets.
    static volatile Function<List<String>, Shell.Result> asKafka =
            c -> RunAs.run(Duration.ofSeconds(60), "kafka", "kafka", c.toArray(String[]::new));
    static volatile Function<String, String> lastOffset = KafkaTopics::lastOffsetOf;

    /*
     * Both kafka-*.sh commands start a JVM: without a cache, every open tab and every refresh spawns a new one. The
     * cache is the real protection, because it applies to all clients together, not to the single browser; a refusal
     * is kept as long as an answer.
     */
    private static final Object SNAP_LOCK = new Object();
    private record Snap(JSONObject body, int status, String error, long at) {}
    private static Snap snap = null;
    static final long SNAP_TTL_MS = 30_000L;

    /** The phase read for each connector Connect has, and when: two minutes each (it reads the whole connect-offsets topic). */
    private static final Object PHASE_LOCK = new Object();
    private static final Map<String, String> phaseCache = new HashMap<>();
    private static final Map<String, Long> phaseCacheAt = new HashMap<>();
    static final long PHASE_TTL_MS = 120_000L;

    /** The caches emptied: for the tests. */
    static void forget() {
        synchronized (SNAP_LOCK) { snap = null; }
        synchronized (PHASE_LOCK) { phaseCache.clear(); phaseCacheAt.clear(); }
    }

    /** The action "snapshot_progress": each connector's topics against its tables, Kafka's space, Connect's last lines. */
    static JSONObject actionSnapshotProgress(KafkaCall call) {
        JSONObject response = call.response();
        synchronized (SNAP_LOCK) {
            long now = System.currentTimeMillis();
            boolean cached = snap != null && now - snap.at() < SNAP_TTL_MS;
            if (!cached) {
                JSONObject fresh = new JSONObject();
                String refused = progress(fresh);
                snap = refused == null ? new Snap(fresh, 0, null, now) : new Snap(null, (Integer) fresh.get("status"), refused, now);
            }
            if (snap.body() == null) return KafkaApi.refuse(response, snap.status(), snap.error());
            JSONObject body = new JSONObject(snap.body().toString());
            for (String k : body.keySet()) response.put(k, body.get(k));
            return response.put("success", true).put("cached", cached).put("ageSeconds", cached ? (now - snap.at()) / 1000 : 0);
        }
    }

    /** The progress into {@code into}; null, or the refusal's sentence with its status in "status". */
    private static String progress(JSONObject into) {
        List<String> names = KafkaConnect.connectors();
        if (names == null) return status(into, 503, I18n.tr("server.kafka.connect.noAnswer8083"));
        if (!KafkaTopics.running.getAsBoolean()) return status(into, 503, I18n.tr("server.kafka.notRunning"));
        // The topics tool without a shell (stage 4b).
        List<String> topics = KafkaTopics.names();
        if (topics == null) return status(into, 500, I18n.tr("server.kafka.topic.listFailed"));

        JSONArray conns = new JSONArray();
        for (String name : names) {
            JSONObject cfg = KafkaConnect.config(name);
            String prefix = ConnectorTopics.prefixOf(cfg);
            List<String> tables = ConnectorTopics.tablesOf(cfg);
            int created = 0;
            if (!prefix.isEmpty() && tables != null) {
                for (String t : topics) {
                    String table = ConnectorTopics.tableOf(t, prefix);
                    if (table != null && ConnectorTopics.captured(tables, table)) created++;
                }
            }
            int expected = tables == null ? 0 : tables.size();
            JSONObject st = KafkaConnect.status(name);
            JSONObject connector = st.optJSONObject("connector");
            JSONArray tasks = st.optJSONArray("tasks");
            JSONObject task = tasks == null ? null : tasks.optJSONObject(0);
            String trace = connector == null ? "" : connector.optString("trace", "");
            if (trace.isEmpty() && task != null) trace = task.optString("trace", "");
            // The phase is NOT read here: it requires kafka-console-consumer.sh, which starts a JVM that takes several
            // seconds. Putting it in an auto-refreshed payload made processes pile up until the server was saturated.
            // It is in snapshot_phase, on request.
            conns.put(new JSONObject().put("name", name).put("topicPrefix", prefix).put("tablesExpected", expected)
                    .put("topicsCreated", created).put("percent", expected > 0 ? Math.min(100, created * 100 / expected) : -1)
                    .put("connectorState", connector == null ? "" : connector.optString("state", ""))
                    .put("taskState", task == null ? "" : task.optString("state", "")).put("trace", trace));
        }
        into.put("connectors", conns);
        // du on purpose: how much disk Kafka uses, not how many logical bytes it holds. As kafka: the folder is its own.
        Long dataMb = kafkaDataMb();
        if (dataMb != null) into.put("kafkaDataMb", dataMb);
        try {
            FileStore store = Files.getFileStore(KafkaServices.file(DATA_PARENT));
            into.put("freeMb", store.getUsableSpace() / (1024 * 1024));
            into.put("usedPercent", usedPercent(store.getTotalSpace(), store.getUnallocatedSpace(), store.getUsableSpace()));
        } catch (java.io.IOException | RuntimeException e) {
            KafkaApi.LOGGER.info("[Kafka] the free space of " + DATA_PARENT + " was not read: " + e.getClass().getSimpleName());
        }
        // Since 2026 the port's rc.d sends Connect's output to syslog, not to a file. The RestServer lines are the HTTP
        // access log, mostly the panel asking every few seconds: left out, they would drown Debezium's real activity.
        List<String> lines = new ArrayList<>();
        for (String log : CONNECT_LOGS) {
            String kept = KafkaServices.rootLogLines(KafkaServices.file(log), KafkaServices.SYSLOG_TAIL_BYTES,
                    l -> l.toLowerCase(Locale.ROOT).contains("kafka_connect") && !l.contains("RestServer"), PHASE_LOG_LINES);
            if (kept != null && !kept.isEmpty()) lines.addAll(List.of(kept.split("\n")));
        }
        into.put("phaseLog", String.join("\n", lines.subList(Math.max(0, lines.size() - PHASE_LOG_LINES), lines.size())));
        return null;
    }

    /**
     * How full a file system is, as df says it: what is used against what is used and what is available to a user
     * (the blocks kept for root left out), to the nearest as printf rounds it (a half to the even); 100 when there is
     * neither. Pure.
     */
    static long usedPercent(long total, long free, long available) {
        long used = total - free;
        return used + available == 0 ? 100 : (long) Math.rint((double) used / (double) (used + available) * 100.0);
    }

    private static String status(JSONObject into, int status, String text) {
        into.put("status", status);
        return text;
    }

    private static final Pattern DU = Pattern.compile("([0-9]{1,15})\\s.*", Pattern.DOTALL);

    /** The megabytes du counts in Kafka's data folder, run as kafka without a shell; null when it does not say. */
    static Long kafkaDataMb() {
        Shell.Result r = asKafka.apply(List.of("/usr/bin/du", "-sm", "--", KAFKA_DATA));
        Matcher m = DU.matcher(r.outputTrim());
        return m.matches() ? Long.valueOf(m.group(1)) : null;
    }

    /** The action "snapshot_phase" {connector}: snapshot or streaming, from the connector's last offset. */
    static JSONObject actionSnapshotPhase(KafkaCall call) {
        JSONObject response = call.response();
        if (!(call.request().opt("connector") instanceof String name) || !KafkaConnect.validName(name))
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.badConnector"));
        List<String> names = KafkaConnect.connectors();
        if (names == null) return KafkaApi.refuse(response, 503, I18n.tr("server.kafka.connect.noAnswer8083"));
        if (!names.contains(name)) return KafkaApi.refuse(response, 404, I18n.tr("server.kafka.conn.notFound", Map.of("name", name)));
        synchronized (PHASE_LOCK) {
            // Only the connectors Connect has: the cache never grows with names asked for.
            phaseCache.keySet().retainAll(names);
            phaseCacheAt.keySet().retainAll(names);
            Long at = phaseCacheAt.get(name);
            boolean cached = at != null && System.currentTimeMillis() - at < PHASE_TTL_MS;
            String phase = cached ? phaseCache.get(name) : phaseOf(lastOffset.apply(name), name);
            if (!cached) {
                phaseCache.put(name, phase);
                phaseCacheAt.put(name, System.currentTimeMillis());
            }
            return response.put("success", true).put("phaseCode", phase).put("phase", phaseText(phase)).put("cached", cached);
        }
    }

    /**
     * The phase a record of connect-offsets says (key TAB value), the key naming this connector: "snapshot" while the
     * value says so, "streaming" once it has a binlog position and no snapshot, "unknown" otherwise. Pure.
     */
    static String phaseOf(String record, String name) {
        int tab = record == null ? -1 : record.indexOf('\t');
        if (tab < 0) return "unknown";
        try {
            JSONArray key = new JSONArray(record.substring(0, tab));
            if (!name.equals(key.opt(0))) return "unknown";
            JSONObject value = new JSONObject(record.substring(tab + 1));
            Object s = value.opt("snapshot");
            if (Boolean.TRUE.equals(s) || s instanceof String t && !t.isBlank() && !t.equalsIgnoreCase("false")) return "snapshot";
            return value.has("file") ? "streaming" : "unknown";
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    /** The text of a snapshot phase, in the language of the request. */
    private static String phaseText(String phaseCode) {
        return switch (phaseCode) {
            case "snapshot" -> I18n.tr("server.kafka.status.snapshot");
            case "streaming" -> I18n.tr("server.kafka.status.streaming");
            default -> I18n.tr("server.kafka.status.unknown");
        };
    }

    /** The action "orphan_topics": the topics no connector feeds any more, and how many are alive. */
    static JSONObject actionOrphanTopics(KafkaCall call) {
        JSONObject response = call.response();
        Judged j = judge(response);
        if (j == null) return response;
        if (j.noConnector()) return response.put("success", true).put("orphans", new JSONArray()).put("live", 0).put("noConnector", true);
        return response.put("success", true).put("orphans", new JSONArray(j.orphans())).put("live", j.live());
    }

    /**
     * The action "orphan_topics_delete" {confirm: "DELETE"}: deletes ONLY the topics judged orphans at this instant,
     * never a list from the browser (a hand-crafted request could get live topics deleted). Each one in the audit log.
     */
    static JSONObject actionOrphanTopicsDelete(KafkaCall call) {
        JSONObject response = call.response();
        if (!"DELETE".equals(call.request().opt("confirm"))) return KafkaApi.refuse(response, 400, I18n.tr("server.common.confirmMissing"));
        Judged j = judge(response);
        if (j == null) return response;
        StringBuilder log = new StringBuilder();
        int ok = 0, ko = 0;
        for (String t : j.orphans()) {
            if (KafkaTopics.deleteOne(t)) {
                ok++;
                log.append(I18n.tr("server.kafka.orphans.deleted", Map.of("topic", t))).append('\n');
                KafkaApi.audit(call, "KAFKA_TOPIC_DELETED", "topic=" + t + " orphan");
            } else {
                ko++;
                log.append(I18n.tr("server.kafka.orphans.failed", Map.of("topic", t))).append('\n');
            }
        }
        String output = log.length() == 0 ? I18n.tr("server.kafka.orphans.none") : log.toString();
        if (ko > 0) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.orphans.someFailed", Map.of("n", ko))).put("output", output);
        return response.put("success", true).put("deleted", ok).put("output", output);
    }

    /** The orphans judged, the topics alive, or no connector with a prefix to judge by. */
    private record Judged(List<String> orphans, int live, boolean noConnector) {}

    /**
     * The topics no connector feeds any more: they appear when a connector is recreated with a shorter list of tables,
     * the topics of the tables dropped left with their old data. A topic is one only when the panel can tell: it
     * carries the prefix of a connector, has the shape of a table's topic (database.table) under every prefix it
     * carries, and is among none of their tables; nothing reads it. When it cannot tell ({@link ConnectorTopics#read}),
     * the refusal is set in {@code response} and null is returned: no topic is offered, or deleted, by a guess.
     */
    private static Judged judge(JSONObject response) {
        ConnectorTopics.Read said = ConnectorTopics.read();
        if (said.feeds() == null) { KafkaApi.refuse(response, said.status(), said.refusal()); return null; }
        List<ConnectorTopics.Feeds> feeds = said.feeds();
        // No connector with a prefix (after the full reset, say): no topic can be judged an orphan, so none is offered or
        // deleted. An answer, not an error (05/12/2026: the page showed it in red, as a failure).
        if (feeds.stream().allMatch(f -> f.prefix().isEmpty())) return new Judged(List.of(), 0, true);

        if (!KafkaTopics.running.getAsBoolean()) { KafkaApi.refuse(response, 503, I18n.tr("server.kafka.notRunning")); return null; }
        // The topics tool without a shell (stage 4b: the work part runs it).
        List<String> topics = KafkaTopics.names();
        if (topics == null) { KafkaApi.refuse(response, 500, I18n.tr("server.kafka.topic.listFailed")); return null; }

        Set<String> histories = new HashSet<>();
        for (ConnectorTopics.Feeds f : feeds) if (!f.history().isEmpty()) histories.add(f.history());
        List<String> orphans = new ArrayList<>();
        int alive = 0;
        for (String topic : topics) {
            // Untouchable: Kafka's and Connect's internals, the schema histories.
            if (topic.startsWith("__") || topic.startsWith("connect-") || topic.startsWith("schema-changes.") || histories.contains(topic)) continue;
            boolean read = false, owned = false, judged = true, belongs = false;
            for (ConnectorTopics.Feeds f : feeds) {
                if (f.reads(topic)) read = true;
                if (!f.carries(topic)) continue;
                if (topic.equals(f.prefix())) { belongs = true; continue; }   // the connector's DDL topic
                owned = true;
                String table = ConnectorTopics.tableOf(topic, f.prefix());
                if (table == null) judged = false;                           // not a table's topic: a transaction topic, say
                else if (f.tables() == null || ConnectorTopics.captured(f.tables(), table)) belongs = true;
            }
            if (read || belongs) { alive++; continue; }
            // Only what carries a connector's prefix and is a table's topic under each: a topic foreign to all the
            // prefixes is left alone, it is not ours.
            if (owned && judged) orphans.add(topic);
        }
        return new Judged(orphans, alive, false);
    }
}
