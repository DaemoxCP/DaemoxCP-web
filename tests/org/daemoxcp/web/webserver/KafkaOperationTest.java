package org.daemoxcp.web.webserver;

import org.daemoxcp.web.system.KafkaOperation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.daemoxcp.web.handlers.kafka.KafkaApi;

/**
 * One operation that changes Kafka at a time (KafkaOperation, 26/11/2026), without Kafka:
 *
 * <ol>
 *   <li>The turn: taken once, refused to a second one with who holds it, released only by its owner.</li>
 *   <li>A job in its own thread releases it when it ends, also when it fails; a job another mechanism starts too.</li>
 *   <li>Which actions take it: every one that changes Kafka, none that only reads.</li>
 *   <li>In the sources: the jobs receive the turn instead of starting a bare thread, the creation gives it back
 *       before the snapshot wait, the reset runs outside the handlers' lock, a deletion with its topics takes the
 *       offsets away too.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.KafkaOperationTest   (from the project's folder: part 4 reads src/)
 */
public class KafkaOperationTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The turn ==");
        check("free at first", KafkaOperation.holder() == null);
        check("taken by a first operation", KafkaOperation.take("a", "a full reset of Kafka") == null);
        String refused = KafkaOperation.take("b", "the creation of a connector");
        check("a second one refused, told who holds it, in its reader's language (" + refused + ")", refused != null
                && refused.contains(org.daemoxcp.web.i18n.I18n.forReader("a full reset of Kafka")));
        KafkaOperation.release("b");
        check("  released only by its owner: the second one cannot free it", KafkaOperation.holder() != null);
        KafkaOperation.release("a");
        check("released by its owner: free", KafkaOperation.holder() == null && KafkaOperation.take("c", "x") == null);
        KafkaOperation.release("c");

        System.out.println("\n== 2. Jobs in their own thread ==");
        check("taken for a job", KafkaOperation.take("job", "the deletion of a connector") == null);
        CountDownLatch inside = new CountDownLatch(1), go = new CountDownLatch(1);
        KafkaOperation.start("job", "test-job", () -> {
            inside.countDown();
            try { go.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            throw new IllegalStateException("the job fails");
        });
        inside.await(5, TimeUnit.SECONDS);
        check("  held while the job runs", KafkaOperation.holder() != null && KafkaOperation.take("other", "y") != null);
        go.countDown();
        boolean freed = false;
        for (int i = 0; i < 50 && !freed; i++) { Thread.sleep(100); freed = KafkaOperation.holder() == null; }
        check("  released when it ends, even with an error", freed);
        check("a job another mechanism starts (releasing): released at its end", KafkaOperation.take("pq", "z") == null);
        KafkaOperation.releasing("pq", () -> { }).run();
        check("  free", KafkaOperation.holder() == null);

        System.out.println("\n== 3. Which actions take it ==");
        // Starting, stopping and repairing the services since 06/12/2026 (until then a start could run in the middle of a
        // migration or of a change of the settings, which restart them), and the backup before the move (until then two
        // could be made in the same second, in the same folder).
        List<String> changing = List.of("create_topic", "delete_topic", "orphan_topics_delete", "resume_connector",
                "restart_connector", "copy_connector_again", "delete_connector", "cleanup_failed_connectors", "update_broker_config",
                "update_memory_config", "migration_set_compression", "migration_restore_connectors", "kafka_upgrade_4x", "migration_start",
                "start_all", "stop_all", "repair", "migration_backup");
        check("every action that changes Kafka", changing.stream().allMatch(a -> KafkaApi.kafkaTurnLabel(a) != null));
        List<String> reading = List.of("status", "list_topics", "list_connectors_with_status",
                "connector_status", "snapshot_phase", "snapshot_progress", "get_mysql_users", "list_presets", "get_broker_config",
                "get_memory_config", "kafka_job_status", "stream_start", "", "nonsense");
        check("none that only reads (or starts a stream, which takes it itself)", reading.stream().allMatch(a -> KafkaApi.kafkaTurnLabel(a) == null));
        // The actions are a table since CLASS-SPLIT.md stage 3: the turn and the permissions name only actions that exist.
        java.lang.reflect.Field actionsField = KafkaApi.class.getDeclaredField("ACTIONS");
        actionsField.setAccessible(true);
        java.util.Set<String> actions = new java.util.TreeSet<>(((java.util.Map<String, ?>) actionsField.get(null)).keySet());
        java.util.Set<String> taking = new java.util.TreeSet<>();
        for (String a : actions) if (KafkaApi.kafkaTurnLabel(a) != null) taking.add(a);
        java.util.Set<String> expectedTaking = new java.util.TreeSet<>(changing);
        expectedTaking.add("kafka_uninstall");
        // 56 since 19/12/2026 (MYSQL-ACCOUNT-CERTS.md): the SSL page's Let's Encrypt (four), import, download and fix of the
        // shared client certificate's rights gone, the binding of accounts made by hand (three) come.
        // 57 since 22/12/2026: a connector MySQL has left behind started again with a new copy. 56 since 29/12/2026: the pause,
        // which no page asked for, is gone.
        check("the table's " + actions.size() + " actions: those that take the turn are exactly the ones that change Kafka " + taking,
                actions.size() == 56 && taking.equals(expectedTaking));
        java.util.Set<String> permitted = new java.util.TreeSet<>(Routes.KAFKA_ACTIONS.keySet());
        permitted.removeAll(actions);
        check("  the route's read permissions name only actions of the table" + (permitted.isEmpty() ? "" : ", not " + permitted), permitted.isEmpty());

        System.out.println("\n== 4. In the sources ==");
        // Kafka's two handlers, in files of their own since CLASS-SPLIT.md stage 1 (one level less indented): every
        // check below reads both.
        Path dir = Path.of("src/main/java/org/daemoxcp/web/handlers/kafka");
        if (!Files.isRegularFile(dir.resolve("KafkaApi.java")) || !Files.isRegularFile(dir.resolve("KafkaEventStream.java"))) {
            check("the sources are here (run from the folder with src/)", false);
        } else {
            // The API's actions are in classes by group since CLASS-SPLIT.md stage 3, and the stream's members since
            // stage 3c: all the package's files, the stream last.
            StringBuilder all = new StringBuilder();
            try (var files = Files.list(dir)) {
                for (Path f : files.filter(x -> x.toString().endsWith(".java") && !x.endsWith("KafkaEventStream.java")).sorted().toList())
                    all.append(Files.readString(f));
            }
            String code = all + Files.readString(dir.resolve("KafkaEventStream.java"));
            // The API's own full reset ("full_cleanup") went on 06/12/2026: no page asked for it, the stream's is the one.
            check("the jobs receive the turn: no bare thread for a deletion or a cleanup",
                    code.contains("KafkaOperation.start(turn[0], \"kafka-delete\"") && code.contains("KafkaOperation.start(turn[0], \"kafka-cleanup\"")
                            && !code.contains("new Thread(I18n.withCurrent(() -> runDeleteConnectorJob("));
            check("  the upgrade and the migration release it at their end", code.contains("KafkaOperation.releasing(turn[0], I18n.withCurrent(() -> runKafkaUpgradeJob(")
                    && code.contains("KafkaOperation.releasing(turn[0], I18n.withCurrent(() -> runMigrationJob("));
            int release = code.indexOf("org.daemoxcp.web.system.KafkaOperation.release(turnId);");
            int snapshotEvent = code.indexOf("I18n.tr(\"server.kafka.sse.snapshot\")");
            int wait = code.indexOf("outsideTheLock(() -> followSnapshot(");
            // Before the snapshot's event too (stage 4b): root lets the other pages go on at the first event after the
            // release, and the snapshot's first look takes seconds.
            check("the creation gives the turn back before the snapshot's event and its wait", release > 0 && snapshotEvent > release && wait > snapshotEvent);
            check("the reset runs outside the handlers' lock", code.contains("done = SSLWebServer.outsideTheLock(() -> KafkaFullCleanup.run(os));"));
            check("the stream takes the turn before it starts", code.contains("String busy = org.daemoxcp.web.system.KafkaOperation.take(turnId,"));
            check("a deletion with its topics takes the offsets away first",
                    code.indexOf("KafkaConnect.dropOffsets(name)") > 0 && code.indexOf("KafkaConnect.dropOffsets(name)") < code.indexOf("if (!deleteConnector(name))"));
            int job = code.indexOf("static void runDeleteConnectorJob(");
            check("  the deletion in the background is the same one (no copy of its own without the offsets)",
                    job > 0 && code.indexOf("JSONObject r = KafkaApi.deleteConnectorWithTopics(connectorName, deleteTopics);", job) > job
                            && code.indexOf("JSONObject r = KafkaApi.deleteConnectorWithTopics(connectorName, deleteTopics);", job) < code.indexOf("static void runCleanupFailedJob(", job));
            int cleanup = code.indexOf("static void runCleanupFailedJob(");
            check("  the failed ones' cleanup too (until 06/12/2026 its own copy: topics guessed from the name, no offsets)",
                    cleanup > 0 && code.indexOf("JSONObject r = KafkaApi.deleteConnectorWithTopics(name, true);", cleanup) > cleanup
                            && !code.contains("deriveDbNameFromConnector(name)"));
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
