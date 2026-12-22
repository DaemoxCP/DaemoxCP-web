package org.daemoxcp.web.system;

import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * A connector stopped by a lost connection runs again by itself (ConnectorRecovery, 22/12/2026).
 *
 *  1. the traces measured on a clone of a real server (MySQL restarted, the server started): a lost connection; a
 *     missing binary log, a refused password, a row's data: not one;
 *  2. a task failed for a lost connection: restarted at the first look, said, and said again when it runs;
 *  3. MySQL still down: no restart and no try spent, restarted when it answers;
 *  4. failing again: each wait respected, then every hour, never given up, said once;
 *  5. ten steady minutes start the count again; less do not;
 *  6. left alone: paused, stopped, failed for another reason, running; one failing connector does not touch another;
 *  7. nothing at all while the packages or another operation on Kafka hold their turn, without Kafka, without Connect;
 *     Kafka's turn free again after a restart, whatever happens;
 *  8. what is sent to Connect: one GET, one POST that names only the failed tasks; names the panel does not accept left out;
 *  9. the log never carries a trace's message, nor FAILED in capitals (the update program reads it as a failure);
 * 10. both ways the panel starts have it;
 * 11. the reason the Kafka page says, and how many the home page says: only after three minutes, none once it runs;
 * 12. one it does not restart is handed to ConnectorHeartbeat, one it restarts is not.
 *
 * Runs anywhere (its own HTTP server on the loopback):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ConnectorRecoveryTest
 */
public class ConnectorRecoveryTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final String MYSQL_RESTARTED = """
            org.apache.kafka.connect.errors.ConnectException: An exception occurred in the change event producer. This connector will be stopped.
            \tat io.debezium.pipeline.ErrorHandler.setProducerThrowable(ErrorHandler.java:67)
            Caused by: io.debezium.DebeziumException: Failed to read next byte from position 1019
            Caused by: java.io.EOFException: Failed to read next byte from position 1019
            """;
    static final String BEFORE_MYSQL = """
            io.debezium.DebeziumException: Error reading MySQL variables: Communications link failure

            The last packet sent successfully to the server was 0 milliseconds ago.
            Caused by: com.mysql.cj.jdbc.exceptions.CommunicationsException: Communications link failure
            Caused by: java.net.ConnectException: Connection refused
            """;
    static final String BINLOG_GONE = """
            org.apache.kafka.connect.errors.ConnectException: An exception occurred in the change event producer. This connector will be stopped.
            Caused by: io.debezium.DebeziumException: Could not find first log file name in binary log index file Error code: 1236; SQLSTATE: HY000.
            Caused by: java.io.EOFException: closed
            """;
    static final String REFUSED = """
            io.debezium.DebeziumException: Error reading MySQL variables: Access denied for user 'cdc_a'@'localhost' (using password: YES)
            Caused by: java.sql.SQLException: Access denied for user 'cdc_a'@'localhost' (using password: YES)
            """;
    static final String DATA = """
            org.apache.kafka.connect.errors.ConnectException: Error while processing event at offset {row=secret-value}
            Caused by: org.apache.kafka.connect.errors.DataException: Invalid value: null used for required field: "secret-value"
            """;

    /** Debezium's words when MySQL has deleted the binary log it had got to, measured on the clone. */
    static final String LEFT_BEHIND = "io.debezium.DebeziumException: The connector is trying to read change stream starting at BinlogOffsetContext{"
            + "currentBinlogFilename='mysql-bin.000028', currentBinlogPosition=454}, but this is no longer available on the server. "
            + "Reconfigure the connector to use a snapshot mode when needed.\n\tat io.debezium.connector.common.BaseSourceTask.validateSchemaHistory(BaseSourceTask.java:171)\n";

    static JSONObject status(String connector, String task, String trace) {
        JSONObject s = new JSONObject().put("connector", new JSONObject().put("state", connector));
        JSONArray tasks = new JSONArray();
        if (task != null) tasks.put(new JSONObject().put("id", 0).put("state", task).put("trace", trace == null ? "" : trace));
        return s.put("tasks", tasks);
    }

    static final Map<String, JSONObject> now = new TreeMap<>();
    static final List<String> restarts = new ArrayList<>(), said = new ArrayList<>();
    static boolean answers, installed, packages, taken, connect;
    static long clock;

    static void fresh() {
        ConnectorRecovery.forget();
        now.clear(); restarts.clear(); said.clear();
        answers = installed = taken = connect = true;
        packages = false;
        clock = TimeUnit.HOURS.toNanos(1);
    }

    static void minutes(double m) { clock += (long) (m * 60e9); }

    static long count(String part) { return said.stream().filter(s -> s.contains(part)).count(); }

    public static void main(String[] args) throws Exception {
        Logger log = Logger.getLogger(ConnectorRecovery.class.getName());
        log.setUseParentHandlers(false);
        log.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { said.add(r.getLevel() + " " + r.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        var realStatuses = ConnectorRecovery.statuses; var realRestart = ConnectorRecovery.restart; var realAnswers = ConnectorRecovery.databaseAnswers;
        ConnectorRecovery.installed = () -> installed;
        ConnectorRecovery.packagesBusy = () -> packages;
        List<String> beats = new java.util.ArrayList<>();
        ConnectorRecovery.heartbeat = (n, s) -> beats.add(n);
        ConnectorRecovery.statuses = () -> connect ? new TreeMap<>(now) : null;
        ConnectorRecovery.config = n -> new JSONObject().put("database.hostname", "127.0.0.1");
        ConnectorRecovery.databaseAnswers = c -> answers;
        ConnectorRecovery.restart = n -> { restarts.add(n + (KafkaOperation.holder() == null ? " WITHOUT THE TURN" : "")); return taken; };
        ConnectorRecovery.clock = () -> clock;

        System.out.println("== 1. The traces ==");
        check("MySQL restarted under the connector: a lost connection (" + ConnectorRecovery.lost(MYSQL_RESTARTED) + ")", "EOFException".equals(ConnectorRecovery.lost(MYSQL_RESTARTED)));
        check("Connect started before MySQL: a lost connection (" + ConnectorRecovery.lost(BEFORE_MYSQL) + ")", "Communications link failure".equals(ConnectorRecovery.lost(BEFORE_MYSQL)));
        check("the binary log gone, even with an EOF in the same trace: not one", ConnectorRecovery.lost(BINLOG_GONE) == null);
        check("the password refused: not one", ConnectorRecovery.lost(REFUSED) == null);
        check("a row's data: not one", ConnectorRecovery.lost(DATA) == null);
        check("no trace: not one", ConnectorRecovery.lost("") == null && ConnectorRecovery.lost(null) == null);

        System.out.println("\n== 2. Restarted, and said ==");
        fresh();
        now.put("shop", status("RUNNING", "FAILED", MYSQL_RESTARTED));
        check("restarted at the first look, with Kafka's turn", ConnectorRecovery.look().equals(List.of("shop")) && restarts.equals(List.of("shop")));
        check("  said, with the reason and the try (" + said + ")", count("stopped by a lost connection (EOFException): its task restarted, try 1") == 1);
        now.put("shop", status("RUNNING", "RUNNING", null));
        ConnectorRecovery.look(); ConnectorRecovery.look();
        check("  running again: said once", count("runs again") == 1);

        System.out.println("\n== 3. MySQL still down ==");
        fresh();
        answers = false;
        now.put("shop", status("RUNNING", "FAILED", BEFORE_MYSQL));
        for (int i = 0; i < 50; i++) { ConnectorRecovery.look(); minutes(0.5); }
        check("25 minutes of MySQL down: no restart, nothing said", restarts.isEmpty() && said.isEmpty());
        answers = true;
        ConnectorRecovery.look();
        check("  it answers: restarted at once, and it is the first try", restarts.size() == 1 && count("try 1") == 1);

        System.out.println("\n== 4. Failing again and again ==");
        fresh();
        now.put("shop", status("RUNNING", "FAILED", BEFORE_MYSQL));
        List<Double> at = new ArrayList<>();
        long t0 = clock;
        for (int i = 0; i < 2 * 60 * 12; i++) {
            if (!ConnectorRecovery.look().isEmpty()) at.add((clock - t0) / 60e9);
            minutes(0.5);
        }
        check("the waits respected: " + at, at.equals(List.of(0.0, 1.0, 3.0, 8.0, 23.0, 83.0, 143.0, 203.0, 263.0, 323.0, 383.0, 443.0, 503.0, 563.0, 623.0, 683.0)));
        check("  every hour from then on, said once", count("keeps stopping") == 1);

        System.out.println("\n== 5. When the count starts again ==");
        fresh();
        now.put("shop", status("RUNNING", "FAILED", MYSQL_RESTARTED));
        ConnectorRecovery.look();
        now.put("shop", status("RUNNING", "RUNNING", null));
        minutes(0.5); ConnectorRecovery.look();
        now.put("shop", status("RUNNING", "FAILED", MYSQL_RESTARTED));
        ConnectorRecovery.look();
        check("failed again half a minute later: not at once", restarts.size() == 1);
        minutes(1); ConnectorRecovery.look();
        check("  after its wait: the second try", restarts.size() == 2 && count("try 2") == 1);
        now.put("shop", status("RUNNING", "RUNNING", null));
        minutes(10); ConnectorRecovery.look();
        now.put("shop", status("RUNNING", "FAILED", MYSQL_RESTARTED));
        ConnectorRecovery.look();
        check("after ten steady minutes: at once, the first try again", restarts.size() == 3 && count("try 1") == 2);
        now.remove("shop"); ConnectorRecovery.look();
        now.put("shop", status("RUNNING", "FAILED", MYSQL_RESTARTED));
        ConnectorRecovery.look();
        check("deleted and made again with the same name: a new count", restarts.size() == 4 && count("try 1") == 3);

        System.out.println("\n== 6. Left alone ==");
        fresh();
        now.put("paused", status("PAUSED", "FAILED", MYSQL_RESTARTED));
        now.put("stopped", status("STOPPED", "FAILED", MYSQL_RESTARTED));
        now.put("runs", status("RUNNING", "RUNNING", null));
        now.put("new", status("UNASSIGNED", null, null));
        now.put("data", status("RUNNING", "FAILED", DATA));
        now.put("binlog", status("RUNNING", "FAILED", BINLOG_GONE));
        now.put("shop", status("RUNNING", "FAILED", MYSQL_RESTARTED));
        ConnectorRecovery.look(); ConnectorRecovery.look();
        check("only the one that lost its connection restarted (" + restarts + ")", restarts.equals(List.of("shop")));
        check("  a failure a restart does not mend: said once each, with its exception's name", count("a restart does not mend (DataException)") == 1
                && count("connector binlog has failed for a reason") == 1);

        System.out.println("\n== 7. Not now ==");
        fresh();
        now.put("shop", status("RUNNING", "FAILED", MYSQL_RESTARTED));
        packages = true; ConnectorRecovery.look();
        check("a package job running: nothing", restarts.isEmpty());
        packages = false;
        KafkaOperation.take("test-other", "another operation");
        ConnectorRecovery.look();
        check("another operation on Kafka running: nothing, and its turn still its own", restarts.isEmpty() && KafkaOperation.holder() != null);
        KafkaOperation.release("test-other");
        connect = false; ConnectorRecovery.look(); connect = true;
        installed = false; ConnectorRecovery.look(); installed = true;
        check("Connect not answering, Kafka not installed: nothing", restarts.isEmpty() && said.isEmpty());
        ConnectorRecovery.look();
        check("  then restarted, and the turn free again", restarts.equals(List.of("shop")) && KafkaOperation.holder() == null);
        fresh();
        now.put("shop", status("RUNNING", "FAILED", MYSQL_RESTARTED));
        ConnectorRecovery.restart = n -> { throw new IllegalStateException("planted"); };
        try { ConnectorRecovery.look(); } catch (IllegalStateException e) { /* start() catches it */ }
        check("an error in the restart: the turn free again all the same", KafkaOperation.holder() == null);

        System.out.println("\n== 8. What Connect is asked ==");
        fresh();
        List<String> asked = new ArrayList<>();
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", x -> {
            asked.add(x.getRequestMethod() + " " + x.getRequestURI());
            x.getRequestBody().readAllBytes();
            byte[] b = x.getRequestURI().getPath().equals("/connectors")
                    ? new JSONObject().put("shop", new JSONObject().put("status", status("RUNNING", "FAILED", MYSQL_RESTARTED)))
                            .put("bad name;", new JSONObject().put("status", status("RUNNING", "FAILED", MYSQL_RESTARTED))).toString().getBytes(StandardCharsets.UTF_8)
                    : new byte[0];
            x.sendResponseHeaders(x.getRequestMethod().equals("POST") ? 202 : 200, b.length == 0 ? -1 : b.length);
            if (b.length > 0) x.getResponseBody().write(b);
            x.close();
        });
        s.start();
        String base = KafkaConnect.base;
        KafkaConnect.base = "http://127.0.0.1:" + s.getAddress().getPort();
        ConnectorRecovery.statuses = realStatuses;
        ConnectorRecovery.restart = realRestart;
        try {
            check("restarted through Connect, the odd name left out", ConnectorRecovery.look().equals(List.of("shop")));
            check("  one GET and one POST for the failed tasks only (" + asked + ")", asked.equals(List.of("GET /connectors?expand=status",
                    "POST /connectors/shop/restart?includeTasks=true&onlyFailed=true")));
            JSONObject here = new JSONObject().put("database.hostname", "127.0.0.1").put("database.port", String.valueOf(s.getAddress().getPort()));
            check("its MySQL's port asked: it answers", realAnswers.test(here));
        } finally {
            KafkaConnect.base = base;
            s.stop(0);
        }
        check("  and does not when nobody listens", !realAnswers.test(new JSONObject().put("database.hostname", "127.0.0.1").put("database.port", "1")));

        System.out.println("\n== 9. The log ==");
        fresh();
        ConnectorRecovery.statuses = () -> new TreeMap<>(now);
        ConnectorRecovery.restart = n -> taken;
        now.put("data", status("RUNNING", "FAILED", DATA));
        now.put("denied", status("RUNNING", "FAILED", REFUSED));
        now.put("shop", status("FAILED", "FAILED", MYSQL_RESTARTED));
        taken = false;
        ConnectorRecovery.look();
        check("a restart Connect refused is said as such", count("Kafka Connect did not take the restart") == 1);
        check("three lines, none with a trace's message, a user or FAILED", said.size() == 3
                && said.stream().noneMatch(l -> l.contains("secret-value") || l.contains("cdc_a") || l.contains("position") || l.contains("FAILED")));

        System.out.println("\n== 10. Started with the panel ==");
        String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        check("both ways the panel starts have it", start.split("ConnectorRecovery\\.start\\(\\)", -1).length == 3);
        check("a look at least every minute", ConnectorRecovery.EVERY.compareTo(Duration.ofMinutes(1)) <= 0);

        System.out.println("\n== 11. What the pages say ==");
        check("the reasons: " + List.of("connection", "binlog", "refused", "other"),
                "connection".equals(ConnectorRecovery.reason(status("RUNNING", "FAILED", MYSQL_RESTARTED)))
                        && "connection".equals(ConnectorRecovery.reason(status("RUNNING", "FAILED", BEFORE_MYSQL)))
                        && "binlog".equals(ConnectorRecovery.reason(status("RUNNING", "FAILED", LEFT_BEHIND)))
                        && "binlog".equals(ConnectorRecovery.reason(status("RUNNING", "FAILED", BINLOG_GONE)))
                        && "refused".equals(ConnectorRecovery.reason(status("RUNNING", "FAILED", REFUSED)))
                        && "other".equals(ConnectorRecovery.reason(status("RUNNING", "FAILED", DATA)))
                        && "other".equals(ConnectorRecovery.reason(status("RUNNING", "FAILED", ""))));
        check("  none for one that runs, is paused, or has no status", ConnectorRecovery.reason(status("RUNNING", "RUNNING", null)).isEmpty()
                && ConnectorRecovery.reason(status("PAUSED", "PAUSED", null)).isEmpty() && ConnectorRecovery.reason(null).isEmpty()
                && ConnectorRecovery.reason(new JSONObject()).isEmpty());
        fresh();
        answers = false;
        now.put("shop", status("RUNNING", "FAILED", MYSQL_RESTARTED));
        now.put("runs", status("RUNNING", "RUNNING", null));
        ConnectorRecovery.look(); minutes(2.9);
        check("failed for less than three minutes: not said on the home page", ConnectorRecovery.stopped() == 0);
        minutes(0.2); ConnectorRecovery.look();
        check("  for more: said, one", ConnectorRecovery.stopped() == 1);
        packages = true; ConnectorRecovery.look();
        check("  still said while a package job runs", ConnectorRecovery.stopped() == 1);
        packages = false;
        now.put("shop", status("RUNNING", "RUNNING", null)); ConnectorRecovery.look();
        check("  running again: none", ConnectorRecovery.stopped() == 0);
        now.put("shop", status("RUNNING", "FAILED", LEFT_BEHIND)); ConnectorRecovery.look(); minutes(5);
        check("left behind by MySQL: never restarted, said on the home page", restarts.isEmpty() && ConnectorRecovery.stopped() == 1);
        now.put("shop", status("PAUSED", "FAILED", LEFT_BEHIND)); ConnectorRecovery.look();
        check("  paused by the administrator: not said", ConnectorRecovery.stopped() == 0);
        now.put("shop", status("RUNNING", "FAILED", LEFT_BEHIND)); ConnectorRecovery.look(); minutes(5);
        installed = false; ConnectorRecovery.look();
        check("  Kafka uninstalled: none", ConnectorRecovery.stopped() == 0);

        System.out.println("\n== 12. The heartbeat's turn ==");
        fresh();
        beats.clear();
        now.put("lost", status("RUNNING", "FAILED", MYSQL_RESTARTED));
        now.put("runs", status("RUNNING", "RUNNING", null));
        ConnectorRecovery.look();
        check("one that runs is handed to ConnectorHeartbeat, one just restarted is not: " + beats, beats.equals(List.of("runs")));
        packages = true; beats.clear(); ConnectorRecovery.look();
        check("  nothing while a package job runs", beats.isEmpty());

        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
