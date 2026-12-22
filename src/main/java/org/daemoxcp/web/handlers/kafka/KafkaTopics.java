package org.daemoxcp.web.handlers.kafka;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Kafka's topics: listed, created, deleted. Each change in the audit log (KAFKA_TOPIC_CREATED, KAFKA_TOPIC_DELETED);
 * every refusal with its status (PAGES-SHAPE.md section 7: until 06/12/2026 all of them 200, a creation that failed
 * without a word, a deletion of a topic that was not there tried three times).
 *
 * <p>Actions of {@link KafkaApi}, answered from its table (CLASS-SPLIT.md, stage 3).
 */
final class KafkaTopics {

    private KafkaTopics() {}

    /** The action "list_topics": the topics but Kafka's own (__*); Kafka not running 503, the tool failing 500. */
    static JSONObject actionListTopics(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        if (!running.getAsBoolean()) return KafkaApi.refuse(response, 503, I18n.tr("server.kafka.notRunning"));
        java.util.List<String> names = names();
        if (names == null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.topic.listFailed"));
        JSONArray topics = new JSONArray();
        for (String t : names) if (!t.startsWith("__")) topics.put(t);
        return response.put("success", true).put("topics", topics);
    }

    /**
     * The action "create_topic" {topic}: a name as Kafka allows it (TOPIC), never one of Kafka's or Connect's own
     * (__*, connect-*), which the page would neither list nor delete; one that exists 409. One partition, one replica.
     */
    static JSONObject actionCreateTopic(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        String topic = topicOf(call.request());
        if (topic == null) return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.badTopic"));
        if (system(topic)) return KafkaApi.refuse(response, 403, I18n.tr("server.kafka.topic.systemCreate"));
        if (!running.getAsBoolean()) return KafkaApi.refuse(response, 503, I18n.tr("server.kafka.notRunning"));
        java.util.List<String> names = names();
        if (names == null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.topic.listFailed"));
        if (names.contains(topic)) return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.topic.exists", java.util.Map.of("name", topic)));
        if (!topicsRun("--create", "--topic", topic, "--partitions", "1", "--replication-factor", "1"))
            return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.topic.createFailed"));
        KafkaApi.audit(call, "KAFKA_TOPIC_CREATED", "topic=" + topic);
        return response.put("success", true);
    }

    /**
     * The action "delete_topic" {topic}: never Kafka's or Connect's own (403); one that is not there 404; three tries,
     * two seconds apart (a topic is briefly locked after its connector's deletion).
     */
    static JSONObject actionDeleteTopic(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        String topic = topicOf(call.request());
        if (topic == null) return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.badTopic"));
        if (system(topic)) return KafkaApi.refuse(response, 403, I18n.tr("server.kafka.topic.system"));
        if (!running.getAsBoolean()) return KafkaApi.refuse(response, 503, I18n.tr("server.kafka.notRunning"));
        java.util.List<String> names = names();
        if (names == null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.topic.listFailed"));
        if (!names.contains(topic)) return KafkaApi.refuse(response, 404, I18n.tr("server.kafka.topic.notFound", java.util.Map.of("name", topic)));
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (topicsRun("--delete", "--topic", topic)) {
                KafkaApi.audit(call, "KAFKA_TOPIC_DELETED", "topic=" + topic);
                return response.put("success", true);
            }
            if (attempt < 3) {
                KafkaApi.LOGGER.info("[Kafka] topic " + topic + " not deleted, try " + (attempt + 1) + " in two seconds");
                Thread.sleep(2000);
            }
        }
        return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.topic.deleteFailed"));
    }

    /** The request's topic: a string as Kafka allows a name, as it is (never trimmed, rule r4); otherwise null. */
    static String topicOf(JSONObject request) {
        return request.opt("topic") instanceof String t && TOPIC.matcher(t).matches() ? t : null;
    }

    /** Kafka's own topics (__*) and Connect's (connect-*): never created or deleted from the page. */
    static boolean system(String topic) {
        return topic.startsWith("__") || topic.startsWith("connect-");
    }

    /** Whether Kafka answers on its port; the tests replace it. */
    static volatile java.util.function.BooleanSupplier running = () -> KafkaApi.checkServiceStatus("kafka");

    /** The Kafka command line for topics, started without a shell (ROOT-REDUCTION.md stage 4: the work part runs it). */
    static final String KAFKA_TOPICS = "/usr/local/share/java/kafka/bin/kafka-topics.sh";
    /** A topic's name as Kafka allows it, and never an option: checked where it becomes an argument. */
    static final java.util.regex.Pattern TOPIC = java.util.regex.Pattern.compile("[A-Za-z0-9._][A-Za-z0-9._-]{0,248}");

    /** The program run for the topics: Kafka's own (KAFKA_TOPICS); the tests replace it with one that fails. */
    static volatile String tool = KAFKA_TOPICS;

    /**
     * The time each of Kafka's command-line tools gets for a short request (a list, a create, a delete, the quorum).
     * Each one is a JVM of its own, and its start is most of the time: 6 to 10 s on the 4 GB VM with Kafka, Connect,
     * MySQL and three PHP jails, quiet, and over 10 s while the closing round ran (measured 12/12/2026), when the Kafka
     * page's topics answered 500 with Kafka well. Until then 10, 15 or 20 s, each call its own. Kafka not answering
     * still ends: the tool's own client gives up, and this limit stops the rest.
     */
    static final int TOOL_SECONDS = 30;

    private static java.util.List<String> topicsCommand(String... args) {
        java.util.List<String> cmd = new java.util.ArrayList<>(java.util.List.of(tool));
        cmd.addAll(org.daemoxcp.web.system.KafkaAuth.cliArgList());
        cmd.addAll(java.util.List.of(args));
        return cmd;
    }

    /** Its output without the tool's own log lines (they come on the same stream); null when it fails or times out. */
    private static String topics(String... args) {
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(TOOL_SECONDS),
                topicsCommand(args).toArray(new String[0]));
        if (r.timedOut() || r.exitCode() != 0) return null;
        StringBuilder out = new StringBuilder();
        for (String line : r.outputTrim().split("\n"))
            if (!line.contains(" WARN ") && !line.contains(" ERROR ") && !line.startsWith("[")) out.append(line).append('\n');
        return out.toString().trim();
    }

    /** A change by the tool (a create, a delete), in {@link #TOOL_SECONDS}: true when it succeeded. */
    private static boolean topicsRun(String... args) {
        return topicsRun(TOOL_SECONDS, args);
    }

    private static boolean topicsRun(int seconds, String... args) {
        return org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(seconds), topicsCommand(args).toArray(new String[0])).success();
    }

    /** The topics' names, the tool's own lines left out; null when the tool fails (no shell, stage 4b). */
    static java.util.List<String> names() {
        String out = topics("--list");
        if (out == null) return null;
        java.util.List<String> names = new java.util.ArrayList<>();
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (TOPIC.matcher(t).matches()) names.add(t);
        }
        return names;
    }

    /** How many topics start with {@code prefix} (a connector's captured tables); 0 when the tool fails. */
    static int countStartingWith(String prefix) {
        java.util.List<String> all = names();
        if (all == null) return 0;
        int n = 0;
        for (String t : all) if (t.startsWith(prefix)) n++;
        return n;
    }

    /**
     * One of Kafka Connect's own topics made when it is not there (the full reset, KafkaFullCleanup): compacted, one
     * replica, its partitions as Connect's properties say (KafkaScript). Without a shell, its name checked.
     */
    static boolean createCompacted(String topic, int partitions) {
        return TOPIC.matcher(topic).matches() && topicsRun(60, "--create", "--if-not-exists", "--topic", topic, "--replication-factor", "1",
                "--partitions", String.valueOf(partitions), "--config", "cleanup.policy=compact");
    }

    /** One topic deleted, its name checked where it becomes an argument; never Kafka's or Connect's own. */
    static boolean deleteOne(String topic) {
        // The heartbeats' topic starts as Kafka's own do, but it is a connector's, and goes with it (22/12/2026).
        boolean refused = system(topic) && !topic.startsWith(org.daemoxcp.web.system.ConnectorHeartbeat.TOPIC_PREFIX);
        return TOPIC.matcher(topic).matches() && !refused && topicsRun("--delete", "--topic", topic);
    }

    /** Kafka's console consumer, started without a shell (stage 4b: the work part follows a new connector's snapshot). */
    static final String KAFKA_CONSOLE_CONSUMER = "/usr/local/share/java/kafka/bin/kafka-console-consumer.sh";

    /** The program run for the offsets: Kafka's own (KAFKA_CONSOLE_CONSUMER); the tests replace it with a slow one. */
    static volatile String consumer = KAFKA_CONSOLE_CONSUMER;

    /** The console consumer's own wait, in milliseconds: it stops after this long without a new record. */
    static final int CONSUMER_IDLE_MS = 10000;

    /**
     * The last record of connect-offsets whose key names {@code connector} ("key TAB value"), or "": where Connect says
     * the connector got to. Read from the beginning, {@link #CONSUMER_IDLE_MS} at most without new records; the console
     * consumer given its start ({@link #TOOL_SECONDS}) and that wait, at most.
     */
    static String lastOffsetOf(String connector) {
        if (!org.daemoxcp.web.system.KafkaConnect.validName(connector)) return "";
        int seconds = TOOL_SECONDS + CONSUMER_IDLE_MS / 1000;
        java.util.List<String> cmd = new java.util.ArrayList<>(java.util.List.of(consumer));
        cmd.addAll(org.daemoxcp.web.system.KafkaAuth.consumerArgList());
        cmd.addAll(java.util.List.of("--topic", "connect-offsets", "--from-beginning", "--timeout-ms", String.valueOf(CONSUMER_IDLE_MS),
                "--property", "print.key=true"));
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(seconds), cmd.toArray(new String[0]));
        return org.daemoxcp.web.system.KafkaConnect.lastRecordNaming(r.outputTrim(), connector);
    }
}
