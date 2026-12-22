package org.daemoxcp.web.webserver;

import org.daemoxcp.web.system.KafkaConnect;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The Kafka follow-ups of 26/11/2026, without Kafka:
 *
 * <ol>
 *   <li>Connect's validation read in words: each field's error, Connect's own field without a value left out (the
 *       answer as Kafka 4.3.1 with Debezium 3.6.1 gave it on the VM).</li>
 *   <li>The wait without the handlers' lock: another handler runs while one waits, and the lock is held again
 *       afterwards, as many times as before.</li>
 *   <li>In the sources: the stream checks the MySQL before reading its tables, reads a remote MySQL's tables from it
 *       (TLS required), asks Connect to validate before creating, and waits for the snapshot outside the lock.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.KafkaFollowupsTest   (from the project's folder: part 3 reads src/)
 */
public class KafkaFollowupsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** Connect's answer to PUT /connector-plugins/.../config/validate, cut down, as measured on the VM. */
    static final String ANSWER = """
            {"name":"io.debezium.connector.mysql.MySqlConnector","error_count":2,"groups":["Common"],"configs":[
             {"definition":{"name":"name","required":true},"value":{"name":"name","value":null,"errors":["Missing required configuration \\"name\\" which has no default value."],"visible":true}},
             {"definition":{"name":"database.hostname"},"value":{"name":"database.hostname","value":"[2001:db8::10]","errors":["The 'database.hostname' value is invalid: [2001:db8::10] has invalid format (only the underscore, hyphen, dot and alphanumeric characters are allowed)"],"visible":true}},
             {"definition":{"name":"database.port"},"value":{"name":"database.port","value":"3306","errors":[],"visible":true}},
             {"definition":{"name":"internal.legacy.snapshot.max.threads"},"value":null}
            ]}""";

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. Connect's validation, in words ==");
        List<String> errors = KafkaConnect.validationErrors(new JSONObject(ANSWER));
        check("each field's error, with the field's name (" + errors.size() + ")", errors.size() == 2
                && errors.get(0).startsWith("name: Missing required configuration")
                && errors.get(1).startsWith("database.hostname: The 'database.hostname' value is invalid"));
        check("  Connect's own field without a value (the one it trips on) left out",
                errors.stream().noneMatch(e -> e.contains("internal.legacy")));
        check("  no errors: nothing to say", KafkaConnect.validationErrors(new JSONObject(ANSWER.replace("\"error_count\":2", "\"error_count\":0"))).isEmpty()
                && KafkaConnect.validationErrors(new JSONObject("{}")).isEmpty() && KafkaConnect.validationErrors(null).isEmpty());
        check("  a class name with other characters is not sent to Connect",
                KafkaConnect.validate("io.debezium/../x", new JSONObject()).isEmpty() && KafkaConnect.validate(null, new JSONObject()).isEmpty());

        System.out.println("\n== 2. Waiting without the handlers' lock ==");
        AtomicBoolean otherRan = new AtomicBoolean(false), duringWait = new AtomicBoolean(false), afterWait = new AtomicBoolean(false);
        CountDownLatch otherDone = new CountDownLatch(1);
        com.sun.net.httpserver.HttpHandler other = SSLWebServer.oneAtATime(x -> { otherRan.set(true); otherDone.countDown(); });
        CountDownLatch third = new CountDownLatch(1);
        AtomicBoolean thirdRanEarly = new AtomicBoolean(false);
        com.sun.net.httpserver.HttpHandler waiting = SSLWebServer.oneAtATime(x -> {
            try {
                SSLWebServer.outsideTheLock(() -> {
                    Thread.ofVirtual().start(() -> { try { other.handle(null); } catch (Exception ignored) { } });
                    duringWait.set(otherDone.await(3, TimeUnit.SECONDS));
                    return null;
                });
                // The lock is held again: a third handler waits until this one ends.
                Thread.ofVirtual().start(() -> { try { SSLWebServer.oneAtATime(y -> third.countDown()).handle(null); } catch (Exception ignored) { } });
                thirdRanEarly.set(third.await(400, TimeUnit.MILLISECONDS));
            } catch (Exception e) {
                throw new java.io.IOException(e);
            }
        });
        waiting.handle(null);
        afterWait.set(third.await(3, TimeUnit.SECONDS));
        check("another handler ran while this one waited", duringWait.get() && otherRan.get());
        check("  after the wait the lock is held again: a third one waits for this handler to end", !thirdRanEarly.get());
        check("  and runs as soon as it ends", afterWait.get());
        check("outside a handler (no lock held) it just runs", "x".equals(SSLWebServer.outsideTheLock(() -> "x")));

        System.out.println("\n== 3. In the sources ==");
        // Kafka's two handlers, in files of their own since CLASS-SPLIT.md stage 1: the stream (KafkaEventStream) after
        // the API, so that every check below reads both.
        Path dir = Path.of("src/main/java/org/daemoxcp/web/handlers/kafka");
        if (!Files.isRegularFile(dir.resolve("KafkaApi.java")) || !Files.isRegularFile(dir.resolve("KafkaEventStream.java"))) {
            check("the sources are here (run from the folder with src/)", false);
        } else {
            // The API's actions are in classes by group since CLASS-SPLIT.md stage 3, and the stream's members since
            // stage 3c: all the package's files, the stream last. A declaration is looked for without its modifiers.
            StringBuilder all = new StringBuilder();
            try (var files = Files.list(dir)) {
                for (Path f : files.filter(x -> x.toString().endsWith(".java") && !x.endsWith("KafkaEventStream.java")).sorted().toList())
                    all.append(Files.readString(f));
            }
            String code = all + Files.readString(dir.resolve("KafkaEventStream.java"));
            int stream = code.indexOf(" String steps(JSONObject fields, OutputStream os, String turnId, long start)");
            int pre = code.indexOf("String preflight = requirements.apply(target);", stream);
            int tables = code.indexOf("List<String> withKey = tablesWithKey.apply(target);", stream);
            check("the stream checks the MySQL before reading its tables", stream > 0 && pre > stream && tables > pre);
            int list = code.indexOf(" java.util.List<String> getTablesWithPrimaryKey(");
            check("the table list comes from the connector's MySQL (connectorMysql), not always this machine's as root",
                    list > 0 && code.indexOf("connectorMysql(host, port, user, password, database, sslMode)", list) > list
                            && code.indexOf("connectorMysql(host, port, user, password, database, sslMode)", list) < code.indexOf("return tables;", list));
            int cm = code.indexOf(" java.sql.Connection connectorMysql(");
            // With the TLS of the mode chosen, never in clear (security review F11: KafkaRemoteTlsTest).
            check("  another machine's MySQL over the TLS of the mode chosen (remoteUrl), never in clear", cm > 0
                    && code.indexOf("remoteUrl(host, port, database, sslMode)", cm) > cm && code.indexOf("if (url == null) throw", cm) > cm
                    && code.indexOf("if (url == null) throw", cm) < code.indexOf("return java.sql.DriverManager.getConnection(url, user, password);", cm));
            int steps = code.indexOf(" String inConnectSteps(");
            int validate = code.indexOf("KafkaConnect.validate(", steps);
            int postC = code.indexOf("KafkaConnect.call(\"POST\", \"/connectors\"", steps);
            check("Connect's validation before the creation", steps > 0 && validate > steps && postC > validate);
            check("the snapshot is waited for outside the lock", code.contains("outsideTheLock(() -> followSnapshot("));
            check("the removed create_connector has no way back in", !code.contains("case \"create_connector\"")
                    && !code.contains("createDebeziumConnectorWithAnalysis") && !code.contains("waitForSnapshotCompletion("));
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
