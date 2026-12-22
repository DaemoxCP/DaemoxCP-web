package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * ConnectorHeartbeat: a connector whose tables nobody writes keeps its place in MySQL's binary log up to date
 * (22/12/2026). Kafka Connect and MySQL answered by the test: no command, no socket. From the project's folder (it
 * reads src/).
 *
 * 1. which connectors need it, which run, and the place Connect says, pure;
 * 2. one that runs with its log still there: its configuration with the setting and nothing else changed, once, said;
 * 3. its log already deleted: left as it is, said once; given as soon as its place is in a log MySQL has;
 * 4. never during its first copy, without a saved place, with MySQL not read, stopped, paused or failed;
 * 5. another server's MySQL: by the age of the place;
 * 6. Kafka Connect refusing it: said, tried again only at the next start;
 * 7. a task that does not run with it: put back as it was; one that only lost its connection keeps it;
 * 8. the Kafka turn: never behind another operation's back, given back after;
 * 9. in the sources: the connectors made from now on have it.
 */
public class ConnectorHeartbeatTest {

    static int failures;
    static final List<String> said = new ArrayList<>();
    static final List<JSONObject> puts = new ArrayList<>();
    static JSONObject config, offsets, after;
    static Set<String> logs;
    static boolean taken;
    static final long NOW = 1_800_000_000L;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static JSONObject status(String connector, String... tasks) {
        JSONArray a = new JSONArray();
        for (String t : tasks) a.put(new JSONObject().put("id", a.length()).put("state", t.split(":")[0]).put("trace", t.contains(":") ? t.substring(t.indexOf(':') + 1) : ""));
        return new JSONObject().put("connector", new JSONObject().put("state", connector)).put("tasks", a);
    }

    static JSONObject place(String file, long age) {
        return new JSONObject("{\"offsets\":[{\"partition\":{\"server\":\"shop\"},\"offset\":{\"ts_sec\":" + (NOW - age) + ",\"file\":\"" + file
                + "\",\"pos\":438,\"row\":1,\"server_id\":1,\"event\":2}}]}");
    }

    static JSONObject mysql(String host) {
        return new JSONObject().put("connector.class", "io.debezium.connector.mysql.MySqlConnector").put("database.hostname", host)
                .put("database.password", "${file:/x:pw}").put("topic.prefix", "shop").put("snapshot.mode", "initial");
    }

    static void fresh() {
        ConnectorHeartbeat.forget();
        said.clear(); puts.clear();
        config = mysql("127.0.0.1");
        offsets = place("mysql-bin.000033", 60);
        logs = Set.of("mysql-bin.000033", "mysql-bin.000034");
        after = RUNS;
        taken = true;
    }

    static final JSONObject RUNS = status("RUNNING", "RUNNING");

    static long count(String part) { return said.stream().filter(s -> s.contains(part)).count(); }

    public static void main(String[] args) throws Exception {
        Logger log = Logger.getLogger(ConnectorHeartbeat.class.getName());
        log.setUseParentHandlers(false);
        log.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { said.add(r.getLevel() + " " + r.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        ConnectorHeartbeat.config = n -> new JSONObject(config.toString());
        ConnectorHeartbeat.offsets = n -> offsets;
        ConnectorHeartbeat.status = n -> after;
        ConnectorHeartbeat.binaryLogs = () -> logs;
        ConnectorHeartbeat.putConfig = (n, c) -> { puts.add(new JSONObject(c.toString())); return taken; };
        ConnectorHeartbeat.epochSeconds = () -> NOW;
        ConnectorHeartbeat.settle = ConnectorHeartbeat.pause = Duration.ofMillis(1);
        ConnectorHeartbeat.patience = Duration.ofMillis(20);

        System.out.println("== 1. Pure ==");
        check("needed by Debezium's MySQL connector without the setting", ConnectorHeartbeat.needed(mysql("127.0.0.1")));
        check("  not by one that has it, whatever its value, nor by another kind of connector",
                !ConnectorHeartbeat.needed(mysql("127.0.0.1").put(ConnectorHeartbeat.KEY, "5000")) && !ConnectorHeartbeat.needed(mysql("127.0.0.1").put(ConnectorHeartbeat.KEY, "0"))
                        && !ConnectorHeartbeat.needed(new JSONObject().put("connector.class", "io.example.JdbcSink")) && !ConnectorHeartbeat.needed(new JSONObject()));
        check("it runs only when it and every task say so", ConnectorHeartbeat.runs(RUNS) && !ConnectorHeartbeat.runs(status("RUNNING"))
                && !ConnectorHeartbeat.runs(status("RUNNING", "RUNNING", "FAILED")) && !ConnectorHeartbeat.runs(status("RUNNING", "UNASSIGNED"))
                && !ConnectorHeartbeat.runs(status("PAUSED", "PAUSED")) && !ConnectorHeartbeat.runs(null) && !ConnectorHeartbeat.runs(new JSONObject()));
        check("the place Connect says", "mysql-bin.000033".equals(ConnectorHeartbeat.place(place("mysql-bin.000033", 1)).optString("file")));
        JSONObject copying = place("mysql-bin.000033", 1), copied = place("mysql-bin.000033", 1);
        copying.getJSONArray("offsets").getJSONObject(0).getJSONObject("offset").put("snapshot", "INITIAL").put("snapshot_completed", false);
        copied.getJSONArray("offsets").getJSONObject(0).getJSONObject("offset").put("snapshot", "INITIAL").put("snapshot_completed", true);
        check("  none during the first copy, none when nothing is saved; one once the copy is over", ConnectorHeartbeat.place(copying) == null
                && ConnectorHeartbeat.place(new JSONObject("{\"offsets\":[]}")) == null && ConnectorHeartbeat.place(new JSONObject()) == null
                && ConnectorHeartbeat.place(null) == null && ConnectorHeartbeat.place(copied) != null);

        System.out.println("\n== 2. Given ==");
        fresh();
        check("one that runs, its log still there: given", ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 1);
        check("  the setting, every minute, and nothing else changed", "60000".equals(puts.getFirst().optString(ConnectorHeartbeat.KEY))
                && puts.getFirst().similar(mysql("127.0.0.1").put(ConnectorHeartbeat.KEY, "60000")));
        check("  said once, no password in the log", count("DONE: the connector shop saves its place every 60 seconds") == 1 && count("file:/x") == 0);
        check("  looked at again: nothing", !ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 1);
        ConnectorHeartbeat.only(Set.of());
        check("  deleted and made again with the same name: looked at again", ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 2);
        fresh();
        config.put(ConnectorHeartbeat.KEY, "5000");
        check("one that has it: nothing, nothing said", !ConnectorHeartbeat.look("shop", RUNS) && puts.isEmpty() && said.isEmpty());

        System.out.println("\n== 3. Its log already deleted ==");
        fresh();
        logs = Set.of("mysql-bin.000040");
        check("left running as it is", !ConnectorHeartbeat.look("shop", RUNS) && !ConnectorHeartbeat.look("shop", RUNS) && puts.isEmpty());
        check("  said once, with what to do", count("WARNING") == 1 && count("new copy") == 1);
        offsets = place("mysql-bin.000040", 5);
        check("  one of its tables written, its place in a log MySQL has: given", ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 1);

        System.out.println("\n== 4. Never when a restart of its task would cost ==");
        fresh();
        offsets = copying;
        check("during its first copy", !ConnectorHeartbeat.look("shop", RUNS) && puts.isEmpty());
        offsets = new JSONObject("{\"offsets\":[]}");
        check("with no place saved", !ConnectorHeartbeat.look("shop", RUNS) && puts.isEmpty());
        fresh();
        logs = null;
        check("with MySQL's logs not read", !ConnectorHeartbeat.look("shop", RUNS) && puts.isEmpty());
        fresh();
        for (JSONObject s : List.of(status("PAUSED", "PAUSED"), status("STOPPED"), status("RUNNING", "FAILED:x"), status("RUNNING", "UNASSIGNED")))
            check("  " + KafkaConnect.stateOf(s) + " " + s.getJSONArray("tasks").length() + " task: left", !ConnectorHeartbeat.look("shop", s) && puts.isEmpty());
        ConnectorHeartbeat.config = n -> new JSONObject();
        check("its configuration not read: left", !ConnectorHeartbeat.look("shop", RUNS) && puts.isEmpty());
        ConnectorHeartbeat.config = n -> new JSONObject(config.toString());
        check("  and given at the next look: none of these is remembered as done", ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 1);

        System.out.println("\n== 5. Another server's MySQL ==");
        fresh();
        config = mysql("db.example.net");
        logs = null;
        offsets = place("binlog.000002", 86_000);
        check("its place saved in the last day: given, this machine's logs not asked", ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 1);
        fresh();
        config = mysql("db.example.net");
        offsets = place("mysql-bin.000033", 90_000);
        check("  older: left, although a log here has the same name", !ConnectorHeartbeat.look("shop", RUNS) && puts.isEmpty() && count("WARNING") == 1);

        System.out.println("\n== 6. Refused ==");
        fresh();
        taken = false;
        check("Kafka Connect refusing it: said, not tried again", !ConnectorHeartbeat.look("shop", RUNS) && !ConnectorHeartbeat.look("shop", RUNS)
                && puts.size() == 1 && count("did not take the heartbeat") == 1 && count("DONE") == 0);

        System.out.println("\n== 7. The task after ==");
        fresh();
        after = status("RUNNING", "FAILED:org.example.OddException: secret-row");
        check("it does not run with it: its configuration of before put back", !ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 2
                && puts.getLast().similar(mysql("127.0.0.1")) && !puts.getLast().has(ConnectorHeartbeat.KEY));
        check("  said, with the error's name and never its message", count("put back as it was") == 1 && count("OddException") == 1 && count("secret-row") == 0);
        check("  not tried again", !ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 2);
        fresh();
        after = status("RUNNING", "FAILED:java.io.EOFException: Failed to read next byte from position 1019");
        check("it lost its connection meanwhile: it keeps it (ConnectorRecovery starts it again)", ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 1);
        fresh();
        after = status("RUNNING", "UNASSIGNED");
        check("still starting after a minute: it keeps it, said", ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 1 && count("still starting") == 1);

        System.out.println("\n== 8. The Kafka turn ==");
        fresh();
        KafkaOperation.take("someone", "a test");
        check("another operation on Kafka: nothing", !ConnectorHeartbeat.look("shop", RUNS) && puts.isEmpty());
        KafkaOperation.release("someone");
        check("  over: given at the next look, and the turn given back", ConnectorHeartbeat.look("shop", RUNS) && puts.size() == 1 && KafkaOperation.holder() == null);

        System.out.println("\n== 9. In the sources ==");
        String creation = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/ConnectorCreation.java"));
        check("a connector made from the page has it", creation.contains("config.put(org.daemoxcp.web.system.ConnectorHeartbeat.KEY, org.daemoxcp.web.system.ConnectorHeartbeat.MILLIS);"));
        check("  the example the installer leaves too", Files.readString(Path.of("src/main/java/org/daemoxcp/web/scripts/KafkaScript.java"))
                .contains("\"" + ConnectorHeartbeat.KEY + "\": \"" + ConnectorHeartbeat.MILLIS + "\""));

        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
