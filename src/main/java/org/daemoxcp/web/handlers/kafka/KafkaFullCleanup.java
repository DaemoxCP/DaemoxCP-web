package org.daemoxcp.web.handlers.kafka;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.IntSupplier;
import java.util.logging.Level;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.KafkaConnect;
import org.json.JSONObject;

/**
 * Kafka's full reset over the stream: connectors, topics and data removed, the services formatted and started again.
 *
 * <p>Split out of {@link KafkaEventStream} (CLASS-SPLIT.md, stage 3). In the pages' shape since PAGES-SHAPE.md section 7
 * (06/12/2026): every command without a shell (until then "service kafka stop", nc and kafka-topics.sh went through
 * sh -c, their results not looked at); the data are emptied only once nothing of Kafka answers any more; Kafka not
 * starting stops the reset there; the end says "complete" only when Connect's topics were made, Connect answers, the
 * authentication is on and the connectors' MySQL users were looked at (until then it said "complete" with Kafka not
 * started); the users of connectors Connect could not delete, or did not say, are dropped once Kafka is empty; no
 * exception's text reaches the page (rule r19).
 */
final class KafkaFullCleanup {

    private KafkaFullCleanup() {}

    /** Kafka Connect's own topics, made again before it starts, with their partitions as its properties say (KafkaScript). */
    static final List<Map.Entry<String, Integer>> CONNECT_TOPICS = List.of(Map.entry("connect-configs", 1),
            Map.entry("connect-offsets", 25), Map.entry("connect-status", 5));

    /** The reset's steps, as the page counts them. */
    private static final int STEPS = 8;

    // Seams for the tests (KafkaFullCleanupTest): what is left of Kafka's processes ended (how many there were), the
    // data emptied and formatted (the new cluster id, IOException when not), the authentication made sure of, the
    // connectors' MySQL users left dropped (how many, -1 when MySQL did not answer). The services through KafkaServices'.
    static volatile IntSupplier leftovers = org.daemoxcp.web.system.KafkaProcesses::endLeftovers;
    static volatile Callable<String> format = org.daemoxcp.web.system.KafkaStorage::wipeAndFormat;
    static volatile Callable<Boolean> auth = org.daemoxcp.web.system.KafkaAuth::ensure;
    static volatile IntSupplier dropUsers = org.daemoxcp.web.system.DebeziumUser::dropAllOwn;

    /** The reset: true when "complete" was sent, false when it stopped or something is missing ("error_event"). */
    static boolean run(OutputStream os) throws IOException {
        long start = System.currentTimeMillis();
        String why;
        try {
            why = steps(os, start);
        } catch (IOException e) {
            throw e; // the page went away: nothing more to send
        } catch (Exception e) {
            KafkaEventStream.LOGGER.log(Level.WARNING, "Error in the full reset", e);
            why = I18n.tr("server.kafka.sse.failed");
        }
        if (why == null) return true;
        KafkaEventStream.sendSSE(os, "error_event", new JSONObject().put("success", false).put("error", why));
        return false;
    }

    /** The steps: null when "complete" was sent, otherwise why the reset stopped or what is not in place. */
    private static String steps(OutputStream os, long start) throws Exception {
        // 1. Every connector with its own MySQL user and its password's file (DebeziumUser).
        progress(os, 1, I18n.tr("server.kafka.sse.r1"), "");
        int deleted = 0;
        List<String> connectors = KafkaConnect.connectors();
        if (connectors == null) {
            progress(os, 1, I18n.tr("server.kafka.sse.rConnectDown"), "");
        } else {
            progress(os, 1, I18n.tr("server.kafka.sse.rFound", Map.of("n", connectors.size())), "");
            for (int i = 0; i < connectors.size(); i++) {
                String name = connectors.get(i);
                progress(os, 1, I18n.tr("server.kafka.sse.rDeleting", Map.of("name", name)),
                        I18n.tr("server.kafka.sse.rCount", Map.of("i", i + 1, "n", connectors.size())));
                if (KafkaConnect.deleteWithItsUser(name)) deleted++;
                else progress(os, 1, I18n.tr("server.kafka.reset.notDeleted").trim(), name);
            }
        }

        // 2-4. Connect, then Kafka; what is left of their processes ended by PID (KafkaProcesses, never "pkill -f").
        progress(os, 2, I18n.tr("server.kafka.sse.r2"), "");
        KafkaServices.run.apply(List.of(KafkaServices.SERVICE, "kafka_connect", "stop"));
        KafkaServices.within("connect", false);
        progress(os, 3, I18n.tr("server.kafka.sse.r3"), "");
        KafkaServices.run.apply(List.of(KafkaServices.SERVICE, "kafka", "stop"));
        KafkaServices.within("kafka", false);
        progress(os, 4, I18n.tr("server.kafka.sse.r4"), "");
        leftovers.getAsInt();
        // Never the data of a Kafka that still answers.
        for (String service : KafkaServices.SERVICES)
            if (!KafkaServices.within(service, false)) return I18n.tr("server.kafka.reset.notStopped");

        // 5-6. The data emptied and KRaft's storage formatted again, as kafka (KafkaStorage): without its meta.properties
        // a KRaft broker refuses to start.
        progress(os, 5, I18n.tr("server.kafka.sse.r5"), I18n.tr("server.kafka.sse.r5detail"));
        progress(os, 6, I18n.tr("server.kafka.sse.r6"), "");
        String clusterId;
        try {
            clusterId = format.call();
        } catch (IOException e) {
            KafkaEventStream.LOGGER.warning("Full reset: Kafka's data not emptied and formatted: " + e.getMessage());
            return I18n.tr("server.kafka.reset.notFormatted");
        }
        progress(os, 6, I18n.tr("server.kafka.sse.formatted"), I18n.tr("server.kafka.sse.newId", Map.of("id", clusterId)));

        // 7. Kafka.
        progress(os, 7, I18n.tr("server.kafka.sse.r7"), I18n.tr("server.kafka.sse.startingKafka"));
        KafkaServices.pidFolder();
        KafkaServices.run.apply(List.of(KafkaServices.SERVICE, "kafka", "start"));
        if (!KafkaServices.within("kafka", true)) return I18n.tr("server.kafka.reset.kafkaNotUp");
        progress(os, 7, I18n.tr("server.kafka.sse.kafkaReady"), I18n.tr("server.kafka.sse.creatingTopics"));

        // 8. Connect's own topics, Connect, the authentication, the connectors' users that are left.
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, Integer> t : CONNECT_TOPICS) {
            progress(os, 8, I18n.tr("server.kafka.sse.r8"), t.getKey());
            if (!KafkaTopics.createCompacted(t.getKey(), t.getValue()))
                missing.add(I18n.tr("server.kafka.reset.topicNotMade", Map.of("topic", t.getKey())));
        }
        progress(os, 8, I18n.tr("server.kafka.sse.startingConnect"), "");
        KafkaServices.run.apply(List.of(KafkaServices.SERVICE, "kafka_connect", "start"));
        boolean connectUp = KafkaServices.within("connect", true);
        if (!connectUp) missing.add(I18n.tr("server.kafka.reset.connectNotUp"));
        // Only the panel and Kafka Connect (KafkaAuth): the users are in the configuration, a new cluster keeps them.
        boolean authOn = Boolean.TRUE.equals(auth.call());
        progress(os, 8, I18n.tr(authOn ? "server.kafka.auth.on" : "server.kafka.auth.notOn"), "");
        if (!authOn) missing.add(I18n.tr("server.kafka.reset.authOff"));
        // Kafka is empty: no connector uses a user of DebeziumUser's any more (those a saved backup names stay). The ones
        // Connect could not delete, or did not list, until 06/12/2026 stayed.
        int users = dropUsers.getAsInt();
        if (users < 0) missing.add(I18n.tr("server.kafka.reset.usersUnchecked"));
        else if (users > 0) progress(os, 8, I18n.tr("server.kafka.reset.usersDropped", Map.of("n", users)), "");
        if (!missing.isEmpty()) return I18n.tr("server.kafka.reset.notAll", Map.of("list", String.join("; ", missing)));

        long elapsed = (System.currentTimeMillis() - start) / 1000;
        KafkaEventStream.sendSSE(os, "complete", new JSONObject().put("success", true).put("connectorsDeleted", deleted)
                .put("elapsedSeconds", elapsed).put("message", I18n.tr("server.kafka.sse.resetDone", Map.of("n", deleted, "s", elapsed))));
        return null;
    }

    private static void progress(OutputStream os, int step, String message, String detail) throws IOException {
        KafkaEventStream.sendSSE(os, "progress", new JSONObject().put("step", step).put("total", STEPS)
                .put("percent", step * 100 / STEPS).put("message", message).put("detail", detail));
    }
}
