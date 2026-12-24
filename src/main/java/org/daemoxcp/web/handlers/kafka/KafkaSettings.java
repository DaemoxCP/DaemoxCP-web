package org.daemoxcp.web.handlers.kafka;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

/**
 * Kafka's settings: the broker's message sizes and the memory (heap) of the broker and of Kafka Connect, in the pages'
 * shape (PAGES-SHAPE.md section 7). Every refusal with its status and the reason in the panel's words; a value as it
 * came, refused never filled in (rule r4); the same values again change nothing and restart nothing; new values that
 * the services do not start with are put back, and the services started again with the ones of before; each change in
 * the audit log (KAFKA_BROKER_CHANGED, KAFKA_MEMORY_CHANGED). No shell: the files are read and written by the panel,
 * the commands started with their arguments.
 *
 * <p>Until 06/12/2026 the files were read with cat and written with sed and echo through a shell; the memory's reading
 * said 1024 MB when it failed; a value missing was taken as 1024 MB; a failed change of the memory left the services
 * stopped with the new values; an error said the exception's words; and no change had a line.
 *
 * <p>Actions of {@link KafkaApi}, answered from its table (CLASS-SPLIT.md, stage 3); the root part's only (writes
 * under /usr/local/etc and in rc.conf, restarts the services).
 */
final class KafkaSettings {

    private KafkaSettings() {}

    /** The broker's configuration. The tests point it to a file of their own. */
    static volatile Path brokerFile = Path.of("/usr/local/etc/kafka/server.properties");

    /** The panel's record of the heaps, the page's source (the installation writes it too). The tests point it elsewhere. */
    static volatile Path heapFile = Path.of("/usr/local/etc/kafka/heap-config.properties");

    /** The rc.conf sysrc writes: null the system's; the tests give a file of their own (sysrc -f). */
    static volatile String rcFile = null;

    /** Kafka restarted, and whether it answers within two minutes. The tests replace it. */
    static volatile BooleanSupplier restartKafka = KafkaSettings::restartKafkaAndWait;

    /** Connect and Kafka stopped, then started: "" when both answer, otherwise the ones that do not. Replaced by tests. */
    static volatile Supplier<String> restartServices = KafkaSettings::restartBoth;

    /** This machine's memory in MB, -1 when it cannot be read. The tests replace it. */
    static volatile LongSupplier physicalMb = KafkaSettings::physicalMemoryMb;

    /** What Kafka takes when server.properties does not name them (Kafka's own defaults). */
    static final long KAFKA_DEFAULT_MESSAGE_MAX = 1048588L, KAFKA_DEFAULT_REPLICA_FETCH_MAX = 1048576L;

    /** The broker's message sizes the panel writes: from 1 MB to 100 MB, the replicas' fetch at least the message. */
    static final long BROKER_MIN_BYTES = 1L << 20, BROKER_MAX_BYTES = 100L << 20;

    /** Each heap, in MB; the two together at most three quarters of the machine's memory (the rest for MySQL and the sites). */
    static final long HEAP_MIN_MB = 512, HEAP_MAX_MB = 32768;

    private static final String MESSAGE_MAX = "message.max.bytes", REPLICA_FETCH_MAX = "replica.fetch.max.bytes";
    private static final String CONNECT_HEAP = "connect.heap.mb", BROKER_HEAP = "broker.heap.mb";
    private static final String BROKER_OPTS = "kafka_java_opts", CONNECT_OPTS = "kafka_connect_java_opts";

    // ===================== The broker =====================

    /** The action "get_broker_config": the two sizes Kafka uses (its defaults when the file does not name them). */
    static JSONObject actionGetBrokerConfig(KafkaCall call) {
        JSONObject response = call.response();
        Properties p = brokerProperties();
        if (p == null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.broker.noConfig"));
        String bad = badBrokerValue(p);
        if (bad != null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.broker.badValue", Map.of("key", bad)));
        return response.put("success", true).put("messageMaxBytes", brokerValue(p, MESSAGE_MAX, KAFKA_DEFAULT_MESSAGE_MAX))
                .put("replicaFetchMaxBytes", brokerValue(p, REPLICA_FETCH_MAX, KAFKA_DEFAULT_REPLICA_FETCH_MAX));
    }

    /**
     * The action "update_broker_config" {messageMaxBytes, replicaFetchMaxBytes}: whole numbers in their range, or nothing
     * is written (400). Written in server.properties whole (AtomicReplace: its owner and mode stay), then Kafka restarted; when it
     * does not answer, the file of before goes back and Kafka is restarted with it (500).
     */
    static JSONObject actionUpdateBrokerConfig(KafkaCall call) throws Exception {
        JSONObject request = call.request();
        JSONObject response = call.response();
        Long message = wholeNumber(request, "messageMaxBytes"), replica = wholeNumber(request, "replicaFetchMaxBytes");
        if (!brokerValuesValid(message, replica)) return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.broker.range"));
        Path file = brokerFile;
        byte[] before = readOrNull(file);
        if (before == null || before.length == 0) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.broker.noConfig"));
        // The values Kafka already reads (however the lines are written, its defaults when none names them): nothing to do.
        Properties now = brokerProperties();
        if (now != null && badBrokerValue(now) == null && brokerValue(now, MESSAGE_MAX, KAFKA_DEFAULT_MESSAGE_MAX) == message
                && brokerValue(now, REPLICA_FETCH_MAX, KAFKA_DEFAULT_REPLICA_FETCH_MAX) == replica)
            return response.put("success", true).put("unchanged", true).put("message", I18n.tr("server.kafka.broker.unchanged"));
        String text = new String(before, StandardCharsets.UTF_8);
        String after = withProperty(withProperty(text, MESSAGE_MAX, message), REPLICA_FETCH_MAX, replica);
        try {
            org.daemoxcp.web.system.AtomicReplace.textKeepingRights(file, after, "rw-r-----");
        } catch (IOException e) {
            KafkaApi.LOGGER.log(java.util.logging.Level.WARNING, "[Kafka] server.properties not written", e);
            putBack(file, before);
            return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.broker.writeFailed"));
        }
        KafkaApi.LOGGER.info("[Kafka] broker values written (" + MESSAGE_MAX + "=" + message + ", " + REPLICA_FETCH_MAX + "=" + replica + "): restarting Kafka");
        if (restartKafka.getAsBoolean()) {
            KafkaApi.audit(call, "KAFKA_BROKER_CHANGED", MESSAGE_MAX + "=" + message + " " + REPLICA_FETCH_MAX + "=" + replica);
            return response.put("success", true).put("message", I18n.tr("server.kafka.broker.updated"));
        }
        // It did not start: the file of before goes back (in place: its owner and mode stay), Kafka started with it.
        KafkaApi.LOGGER.warning("[Kafka] Kafka did not start with the new broker values: putting the previous file back");
        putBack(file, before);
        boolean back = restartKafka.getAsBoolean();
        return KafkaApi.refuse(response, 500, I18n.tr(back ? "server.kafka.broker.restartFailedRestored" : "server.kafka.broker.restartFailed"));
    }

    static boolean brokerValuesValid(Long messageMaxBytes, Long replicaFetchMaxBytes) {
        return messageMaxBytes != null && replicaFetchMaxBytes != null
                && messageMaxBytes >= BROKER_MIN_BYTES && messageMaxBytes <= BROKER_MAX_BYTES
                && replicaFetchMaxBytes >= messageMaxBytes && replicaFetchMaxBytes <= BROKER_MAX_BYTES;
    }

    /** A field that is a whole number (a JSON number without a fraction, or up to 12 digits), or null. */
    static Long wholeNumber(JSONObject request, String key) {
        Object v = request.opt(key);
        if (v instanceof Integer || v instanceof Long) return ((Number) v).longValue();
        if (v instanceof java.math.BigDecimal d && d.scale() <= 0 && d.abs().compareTo(java.math.BigDecimal.valueOf(Long.MAX_VALUE)) < 0) return d.longValue();
        if (v instanceof String t && t.matches("[0-9]{1,12}")) return Long.parseLong(t);
        return null;
    }

    /** server.properties as Kafka reads it (java.util.Properties), or null when it cannot be read. */
    private static Properties brokerProperties() {
        byte[] bytes = readOrNull(brokerFile);
        if (bytes == null || bytes.length == 0) return null;
        Properties p = new Properties();
        try {
            p.load(new java.io.StringReader(new String(bytes, StandardCharsets.UTF_8)));
            return p;
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    /** The first of the two keys whose value is not a whole number (Kafka would not start with it), or null. */
    private static String badBrokerValue(Properties p) {
        for (String key : List.of(MESSAGE_MAX, REPLICA_FETCH_MAX)) {
            String v = p.getProperty(key);
            if (v != null && !v.strip().matches("[0-9]{1,12}")) return key;
        }
        return null;
    }

    private static long brokerValue(Properties p, String key, long kafkaDefault) {
        String v = p.getProperty(key);
        return v == null ? kafkaDefault : Long.parseLong(v.strip());
    }

    /**
     * The text with {@code key} set to {@code value}: every line that sets it ("key=", "key :", spaces before) written
     * again as "key=value", the others as they are; when none does, a line added at the end.
     */
    static String withProperty(String text, String key, long value) {
        java.util.regex.Pattern line = java.util.regex.Pattern.compile("[ \\t\\f]*" + java.util.regex.Pattern.quote(key) + "[ \\t\\f]*[=:].*");
        String[] lines = text.split("\n", -1);
        boolean found = false;
        for (int i = 0; i < lines.length; i++) {
            if (line.matcher(lines[i]).matches()) {
                lines[i] = key + "=" + value;
                found = true;
            }
        }
        String out = String.join("\n", lines);
        if (found) return out;
        return out + (out.isEmpty() || out.endsWith("\n") ? "" : "\n") + key + "=" + value + "\n";
    }

    private static boolean restartKafkaAndWait() {
        Shell.run(Duration.ofMinutes(3), "/usr/sbin/service", "kafka", "restart");
        return answersWithin("kafka");
    }

    // ===================== The memory =====================

    /**
     * The action "get_memory_config": the heaps of the panel's record, and whether Kafka and Kafka Connect start with
     * them (inUse: the last -Xms and the last -Xmx of each one's rc.d options are the record's). No record: set false,
     * with the heaps the installation would give each on this machine, for the page to offer (Kafka installed by
     * FreeBSD Web Panel, which wrote none, or the record removed; until 20/12/2026 a 404 saying Kafka was not installed
     * by the panel). A value of the record that is not one: 500.
     */
    static JSONObject actionGetMemoryConfig(KafkaCall call) {
        JSONObject response = call.response();
        // The most the two may take together here, for the page to say it while they are typed (not said when unknown).
        long physical = physicalMb.getAsLong();
        byte[] bytes = readOrNull(heapFile);
        if (bytes == null) {
            response.put("success", true).put("set", false);
            if (physical > 0) {
                long suggested = suggestedHeapMb(physical);
                response.put("connectHeapMb", suggested).put("brokerHeapMb", suggested).put("maxTotalMb", mostHeapsMb(physical));
            }
            return response;
        }
        Long connect = heapValue(bytes, CONNECT_HEAP), broker = heapValue(bytes, BROKER_HEAP);
        if (connect == null || broker == null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.mem.badFile"));
        response.put("success", true).put("set", true).put("connectHeapMb", connect).put("brokerHeapMb", broker)
                .put("inUse", runsWith(rc(BROKER_OPTS), broker) && runsWith(rc(CONNECT_OPTS), connect));
        if (physical > 0) response.put("maxTotalMb", mostHeapsMb(physical));
        return response;
    }

    /**
     * The heap the installation gives each of the two the first time (KafkaScript, where heap-config.properties is not
     * there yet): an eighth of the machine's memory, from 512 MB to 2 GB.
     */
    static long suggestedHeapMb(long physicalMb) {
        return Math.max(512, Math.min(2048, physicalMb / 8));
    }

    /**
     * Whether a service's rc.d options start it with this heap: its last -Xms and its last -Xmx (Java takes the last of
     * each) are this size, in any of Java's units, each a word of its own. None of them, or no options: false.
     */
    static boolean runsWith(String options, long heapMb) {
        if (options == null) return false;
        String xms = null, xmx = null;
        for (String word : options.strip().split("\\s+")) {
            if (word.startsWith("-Xms")) xms = word.substring(4);
            else if (word.startsWith("-Xmx")) xmx = word.substring(4);
        }
        Long min = xms == null ? null : sizeMb(xms), max = xmx == null ? null : sizeMb(xmx);
        return min != null && max != null && min == heapMb && max == heapMb;
    }

    private static final java.util.regex.Pattern JAVA_SIZE = java.util.regex.Pattern.compile("([0-9]{1,15})([kKmMgGtT]?)");

    /**
     * A size of -Xms or -Xmx in MB, in Java's units (none for bytes, k, m, g, t, either case); null when it is not one
     * or not a whole number of MB.
     */
    static Long sizeMb(String value) {
        java.util.regex.Matcher m = JAVA_SIZE.matcher(value);
        if (!m.matches()) return null;
        int shift = switch (Character.toLowerCase(m.group(2).isEmpty() ? 'b' : m.group(2).charAt(0))) {
            case 'k' -> 10;
            case 'm' -> 20;
            case 'g' -> 30;
            case 't' -> 40;
            default -> 0;
        };
        long n = Long.parseLong(m.group(1));
        if (n > (Long.MAX_VALUE >> shift)) return null;
        long bytes = n << shift;
        return bytes % (1L << 20) == 0 ? bytes >> 20 : null;
    }

    /** The two heaps together: at most three quarters of the machine's memory (the rest for MySQL, the sites and the system). */
    static long mostHeapsMb(long physicalMb) {
        return physicalMb * 3 / 4;
    }

    /**
     * The action "update_memory_config" {connectHeapMb, brokerHeapMb}: whole numbers from 512 to 32768 MB, the two
     * together at most three quarters of the machine's memory, or nothing is written (400). The panel's record and the
     * rc.d variables the services read (kafka_java_opts, kafka_connect_java_opts) written, then Connect and Kafka
     * restarted; when one does not answer, the record and the variables of before go back and both are started with them.
     */
    static JSONObject actionUpdateMemoryConfig(KafkaCall call) throws Exception {
        JSONObject request = call.request();
        JSONObject response = call.response();
        Long connect = wholeNumber(request, "connectHeapMb"), broker = wholeNumber(request, "brokerHeapMb");
        if (connect == null || broker == null || connect < HEAP_MIN_MB || connect > HEAP_MAX_MB || broker < HEAP_MIN_MB || broker > HEAP_MAX_MB)
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.mem.range"));
        long physical = physicalMb.getAsLong();
        if (physical <= 0) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.mem.noMemory"));
        long most = mostHeapsMb(physical);
        if (connect + broker > most)
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.mem.tooMuch", Map.of("total", connect + broker, "max", most)));

        byte[] heapBefore = readOrNull(heapFile);
        String brokerBefore = rc(BROKER_OPTS), connectBefore = rc(CONNECT_OPTS);
        String heapAfter = "# Kafka Heap Memory Configuration\n# " + org.daemoxcp.web.system.Product.WRITTEN + "\n"
                + CONNECT_HEAP + "=" + connect + "\n" + BROKER_HEAP + "=" + broker + "\n";
        String brokerAfter = "-Xms" + broker + "m -Xmx" + broker + "m";
        // The heap, and the REST API's password when Kafka has its authentication (KafkaAuth): one place writes both.
        String connectAfter = org.daemoxcp.web.system.KafkaAuth.connectJavaOpts("-Xms" + connect + "m -Xmx" + connect + "m",
                org.daemoxcp.web.system.KafkaAuth.on());
        if (heapBefore != null && connect.equals(heapValue(heapBefore, CONNECT_HEAP)) && broker.equals(heapValue(heapBefore, BROKER_HEAP))
                && brokerAfter.equals(brokerBefore) && connectAfter.equals(connectBefore))
            return response.put("success", true).put("unchanged", true).put("message", I18n.tr("server.kafka.mem.unchanged"));

        if (!writeHeapFile(heapAfter) || !setRc(BROKER_OPTS, brokerAfter) || !setRc(CONNECT_OPTS, connectAfter)) {
            memoryBack(heapBefore, brokerBefore, connectBefore);
            return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.mem.writeFailed"));
        }
        // The files of the earlier versions, which nothing read (the rc.d scripts take the variables above).
        Path etc = heapFile.getParent();
        for (String old : List.of("kafka-env.sh", "connect-env.sh")) {
            try {
                Files.deleteIfExists(etc.resolve(old));
            } catch (IOException e) {
                KafkaApi.LOGGER.log(java.util.logging.Level.WARNING, "[Kafka] " + old + " not removed", e);
            }
        }

        KafkaApi.LOGGER.info("[Kafka] heaps written (connect=" + connect + " MB, broker=" + broker + " MB): restarting Connect and Kafka");
        String notUp = restartServices.get();
        if (notUp.isEmpty()) {
            KafkaApi.audit(call, "KAFKA_MEMORY_CHANGED", "connect=" + connect + " broker=" + broker);
            return response.put("success", true).put("message", I18n.tr("server.kafka.mem.updated"));
        }
        KafkaApi.LOGGER.warning("[Kafka] not started with the new heaps (" + notUp + "): putting the previous ones back");
        memoryBack(heapBefore, brokerBefore, connectBefore);
        String notUpAgain = restartServices.get();
        return KafkaApi.refuse(response, 500, I18n.tr(notUpAgain.isEmpty() ? "server.kafka.mem.notRestartedRestored" : "server.kafka.mem.notRestarted",
                Map.of("list", notUpAgain.isEmpty() ? notUp : notUpAgain)));
    }

    /** A heap of the record, in MB: a whole number, or null when the key is missing or its value is not one. */
    private static Long heapValue(byte[] bytes, String key) {
        Properties p = new Properties();
        try {
            p.load(new java.io.StringReader(new String(bytes, StandardCharsets.UTF_8)));
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
        String v = p.getProperty(key);
        return v != null && v.strip().matches("[0-9]{1,6}") ? Long.valueOf(v.strip()) : null;
    }

    /**
     * The record written to a new file beside it, then moved over it in one step (never a fixed name in /tmp); the
     * copies a stopped write left are removed (AtomicReplace). Those of before 17/12/2026, ".heap-config" digits ".tmp",
     * too.
     */
    private static boolean writeHeapFile(String text) {
        Path target = heapFile;
        try {
            org.daemoxcp.web.system.AtomicReplace.removeLeftovers(target.toAbsolutePath().getParent(),
                    java.util.regex.Pattern.compile("\\.heap-config[0-9]{1,20}\\.tmp"), java.time.Instant.now());
            org.daemoxcp.web.system.AtomicReplace.text(target, text, "rw-r--r--");
            return true;
        } catch (IOException | RuntimeException e) {
            KafkaApi.LOGGER.log(java.util.logging.Level.WARNING, "[Kafka] heap-config.properties not written", e);
            return false;
        }
    }

    /** The record and the two variables as they were: the record removed when there was none, a variable unset likewise. */
    private static void memoryBack(byte[] heapBefore, String brokerBefore, String connectBefore) {
        try {
            if (heapBefore == null) Files.deleteIfExists(heapFile);
            else if (!writeHeapFile(new String(heapBefore, StandardCharsets.UTF_8))) KafkaApi.LOGGER.warning("[Kafka] the previous heap record not put back");
        } catch (IOException e) {
            KafkaApi.LOGGER.log(java.util.logging.Level.WARNING, "[Kafka] the new heap record not removed", e);
        }
        if (!setRc(BROKER_OPTS, brokerBefore)) KafkaApi.LOGGER.warning("[Kafka] " + BROKER_OPTS + " not put back");
        if (!setRc(CONNECT_OPTS, connectBefore)) KafkaApi.LOGGER.warning("[Kafka] " + CONNECT_OPTS + " not put back");
    }

    /** An rc.conf variable as it is, null when it is not set. */
    static String rc(String name) {
        Shell.Result r = Shell.run(Duration.ofSeconds(10), sysrc("-n", name));
        return r.success() ? r.outputTrim() : null;
    }

    /** An rc.conf variable written, or removed when {@code value} is null. */
    static boolean setRc(String name, String value) {
        if (value == null) {
            Shell.Result r = Shell.run(Duration.ofSeconds(10), sysrc("-x", name));
            return r.success() || rc(name) == null;
        }
        return Shell.run(Duration.ofSeconds(10), sysrc(name + "=" + value)).success();
    }

    private static String[] sysrc(String... args) {
        List<String> cmd = new ArrayList<>(List.of("/usr/sbin/sysrc"));
        String f = rcFile;
        if (f != null) cmd.addAll(List.of("-f", f));
        cmd.addAll(List.of(args));
        return cmd.toArray(new String[0]);
    }

    /** Connect and Kafka stopped (Connect first), Kafka started and awaited, then Connect: the ones that do not answer. */
    private static String restartBoth() {
        org.daemoxcp.web.system.KafkaConnectStop.stop();
        Shell.run(Duration.ofMinutes(2), "/usr/sbin/service", "kafka", "stop");
        Shell.run(Duration.ofMinutes(3), "/usr/sbin/service", "kafka", "start");
        boolean kafka = answersWithin("kafka");
        Shell.run(Duration.ofMinutes(3), "/usr/sbin/service", "kafka_connect", "start");
        // Up to two minutes each: Kafka Connect takes 20 to 30 seconds to answer (measured 26/11/2026).
        boolean connect = answersWithin("connect");
        return ((kafka ? "" : "Kafka ") + (connect ? "" : "Connect")).trim();
    }

    private static long physicalMemoryMb() {
        Shell.Result r = Shell.run(Duration.ofSeconds(10), "/sbin/sysctl", "-n", "hw.physmem");
        String v = r.outputTrim();
        return r.success() && v.matches("[0-9]{1,20}") ? Long.parseLong(v) / (1024 * 1024) : -1;
    }

    // ===================== Shared =====================

    /** Whether the service answers on its port within two minutes (it takes some seconds to start). */
    private static boolean answersWithin(String service) {
        for (int i = 0; i < 40; i++) {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (KafkaApi.checkServiceStatus(service)) return true;
        }
        return false;
    }

    private static byte[] readOrNull(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** A file's text of before written back whole: its owner and mode stay. */
    private static void putBack(Path file, byte[] before) {
        try {
            org.daemoxcp.web.system.AtomicReplace.bytesKeepingRights(file, before, "rw-r-----");
        } catch (IOException e) {
            KafkaApi.LOGGER.log(java.util.logging.Level.WARNING, "[Kafka] server.properties not put back", e);
        }
    }
}
