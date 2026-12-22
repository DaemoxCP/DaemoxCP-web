package org.daemoxcp.web.handlers.kafka;

import com.sun.net.httpserver.HttpServer;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.util.Shell;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Kafka's full reset over the stream (KafkaFullCleanup, /kafka_sse "fullCleanup") in the pages' shape (PAGES-SHAPE.md
 * section 7), with the real class and, of this run, the services' commands and ports, a Kafka Connect that answers on a
 * port of its own, a topics tool in a folder of its own, the leftovers, the format, the authentication and the
 * connectors' users recorded: the VM's Kafka is never stopped, emptied or started.
 *
 * <p>The data are emptied only once nothing of Kafka answers; Kafka not starting stops the reset there; "complete" only
 * when Connect's three topics were made (compacted, with their partitions), Connect answers, the authentication is on
 * and the connectors' users were looked at, otherwise what is missing is said; a connector Connect does not delete is
 * named; no exception's text reaches the page; the page going away stops it; through the stream, the reset in the audit
 * log at its start and at its end, the turn given back, a reset refused while another operation holds the turn.
 *
 * <p>As root on the VM, from an empty folder that holds "database/". Prints ALL GREEN, exit 1 otherwise.
 */
public class KafkaFullCleanupTest {

    static final PrintStream OUT = System.out;
    static int failures = 0;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static String tr(String key) { return I18n.tr(key); }

    static String tr(String key, Map<String, Object> values) { return I18n.tr(key, values); }

    // The services of this run: whether each answers on its port; a stop that does not stop one (ended with the
    // leftovers, or never), a start that does not bring one up. "kafka" is broker and controller in one process.
    static final Map<String, Boolean> answering = new ConcurrentHashMap<>();
    static final Set<String> stuck = ConcurrentHashMap.newKeySet();
    static final Set<String> unkillable = ConcurrentHashMap.newKeySet();
    static final Set<String> deaf = ConcurrentHashMap.newKeySet();
    // What happened, in order: the services' commands, the leftovers, the format, the authentication, the users.
    static final List<String> steps = Collections.synchronizedList(new ArrayList<>());
    static volatile int topicsMadeWhenConnectStarted = -1;
    // Kafka Connect of this run: its connectors, those it refuses to delete, whether it answers.
    static volatile boolean connectDown;
    static volatile String connectorList = "[]";
    static final Set<String> undeletable = ConcurrentHashMap.newKeySet();
    static final List<String> connectAsked = Collections.synchronizedList(new ArrayList<>());
    // The seams' answers.
    static volatile Callable<String> formatAs;
    static volatile boolean authOn;
    static volatile int users;
    // The topics tool's folder: the topics it made, those it refuses.
    static Path tools;

    static List<String> made() throws IOException {
        Path p = tools.resolve("created");
        return Files.exists(p) ? Files.readAllLines(p) : List.of();
    }

    static List<String> madeArgs() throws IOException {
        Path p = tools.resolve("args");
        return Files.exists(p) ? Files.readAllLines(p) : List.of();
    }

    static void fresh() throws IOException {
        for (String s : List.of("controller", "kafka", "connect")) answering.put(s, true);
        stuck.clear();
        unkillable.clear();
        deaf.clear();
        steps.clear();
        topicsMadeWhenConnectStarted = -1;
        connectDown = false;
        connectorList = new JSONArray().put("kst-a").put("kst-b").toString();
        undeletable.clear();
        connectAsked.clear();
        formatAs = () -> "kst-cluster-1";
        authOn = true;
        users = 0;
        for (String f : List.of("created", "args", "refuse")) Files.deleteIfExists(tools.resolve(f));
    }

    static void stopService(String service) {
        if (stuck.contains(service) || unkillable.contains(service)) return;
        answering.put(service, false);
        if (service.equals("kafka")) answering.put("controller", false);
    }

    static void startService(String service) {
        if (deaf.contains(service)) return;
        answering.put(service, true);
        if (service.equals("kafka")) answering.put("controller", true);
    }

    static Shell.Result serviceCommand(List<String> c) {
        if (c.size() == 3 && c.get(0).equals(KafkaServices.SERVICE)) {
            String service = c.get(1).equals("kafka_connect") ? "connect" : c.get(1);
            steps.add(c.get(2) + " " + c.get(1));
            if (c.get(2).equals("stop")) stopService(service);
            else if (c.get(2).equals("start")) {
                if (service.equals("connect")) {
                    try { topicsMadeWhenConnectStarted = made().size(); } catch (IOException e) { topicsMadeWhenConnectStarted = -2; }
                }
                startService(service);
            }
        } else if (c.size() > 0 && c.get(0).equals("/usr/bin/install") && c.contains("/var/run/kafka")) {
            steps.add("pid folder");
        } else {
            steps.add("unexpected " + c);
        }
        return new Shell.Result(0, "", false, c);
    }

    record Event(String name, JSONObject data) {}

    record Run(boolean done, List<Event> events, String text) {
        Event last() { return events.isEmpty() ? new Event("", new JSONObject()) : events.get(events.size() - 1); }

        long count(String name) { return events.stream().filter(e -> e.name().equals(name)).count(); }

        /** A progress event saying {@code message} (with {@code detail}, when not null). */
        boolean said(String message, String detail) {
            return events.stream().anyMatch(e -> e.name().equals("progress") && message.equals(e.data().optString("message"))
                    && (detail == null || detail.equals(e.data().optString("detail"))));
        }

        String error() { return last().name().equals("error_event") ? last().data().optString("error") : "(no error: " + last().name() + ")"; }
    }

    static List<Event> events(String text) {
        List<Event> out = new ArrayList<>();
        for (String block : text.split("\n\n")) {
            String name = "", data = "";
            for (String line : block.split("\n")) {
                if (line.startsWith("event: ")) name = line.substring(7);
                else if (line.startsWith("data: ")) data = line.substring(6);
            }
            if (!name.isEmpty()) out.add(new Event(name, data.isEmpty() ? new JSONObject() : new JSONObject(data)));
        }
        return out;
    }

    static Run reset() throws Exception {
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        boolean done = KafkaFullCleanup.run(os);
        String text = os.toString(StandardCharsets.UTF_8);
        return new Run(done, events(text), text);
    }

    static int at(String step) { return steps.indexOf(step); }

    static boolean nothingStarted() throws IOException {
        return at("start kafka") < 0 && at("start kafka_connect") < 0 && made().isEmpty() && at("auth") < 0 && at("users") < 0;
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        FakeExchange.auditTable();
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "Admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        FakeExchange.cookie = prefix + "=" + sid;

        HttpServer connect = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        connect.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            connectAsked.add(method + " " + path);
            int status = 200;
            String body = "{}";
            String named = path.startsWith("/connectors/") ? path.substring("/connectors/".length()).split("/")[0] : "";
            if (connectDown) {
                status = 503;
            } else if (method.equals("DELETE") && !named.isEmpty()) {
                if (undeletable.contains(named)) {
                    status = 500;
                    body = "{\"error_code\":500,\"message\":\"Request timed out\"}";
                } else {
                    JSONArray left = new JSONArray();
                    for (Object n : new JSONArray(connectorList)) if (!named.equals(n)) left.put(n);
                    connectorList = left.toString();
                    status = 204;
                    body = "";
                }
            } else if (path.equals("/connectors")) {
                body = connectorList;
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        });
        connect.start();
        String realBase = org.daemoxcp.web.system.KafkaConnect.base;
        org.daemoxcp.web.system.KafkaConnect.base = "http://127.0.0.1:" + connect.getAddress().getPort();

        tools = Files.createTempDirectory("kst-tools");
        Path tool = tools.resolve("kafka-topics.sh");
        // Makes a topic by writing down its name and partitions (and every argument), refusing those of its "refuse" file.
        Files.writeString(tool, "#!/bin/sh\nD='" + tools + "'\nt=''; p=''; prev=''\n"
                + "for a in \"$@\"; do\n  [ \"$prev\" = '--topic' ] && t=\"$a\"\n  [ \"$prev\" = '--partitions' ] && p=\"$a\"\n  prev=\"$a\"\ndone\n"
                + "echo \"$*\" >> \"$D/args\"\ngrep -qxF \"$t\" \"$D/refuse\" 2>/dev/null && exit 1\necho \"$t $p\" >> \"$D/created\"\nexit 0\n");
        tool.toFile().setExecutable(true);
        KafkaTopics.tool = tool.toString();
        KafkaTopics.running = () -> true;
        KafkaServices.run = KafkaFullCleanupTest::serviceCommand;
        KafkaServices.answers = s -> Boolean.TRUE.equals(answering.get(s));
        KafkaServices.looks = 3;
        KafkaServices.lookEveryMs = 1;
        KafkaFullCleanup.leftovers = () -> {
            steps.add("leftovers");
            int n = 0;
            for (String s : List.of("kafka", "connect")) {
                if (stuck.contains(s) && !unkillable.contains(s)) {
                    answering.put(s, false);
                    if (s.equals("kafka")) answering.put("controller", false);
                    n++;
                }
            }
            return n;
        };
        KafkaFullCleanup.format = () -> { steps.add("format"); return formatAs.call(); };
        KafkaFullCleanup.auth = () -> { steps.add("auth"); return authOn; };
        KafkaFullCleanup.dropUsers = () -> { steps.add("users"); return users; };
        try {
            complete();
            stops();
            starts();
            pageGone();
            stream(sid);
        } finally {
            KafkaServices.run = c -> Shell.run(java.time.Duration.ofMinutes(2), c.toArray(String[]::new));
            KafkaServices.answers = KafkaApi::checkServiceStatus;
            KafkaServices.looks = 40;
            KafkaServices.lookEveryMs = 3000;
            KafkaFullCleanup.leftovers = org.daemoxcp.web.system.KafkaProcesses::endLeftovers;
            KafkaFullCleanup.format = org.daemoxcp.web.system.KafkaStorage::wipeAndFormat;
            KafkaFullCleanup.auth = org.daemoxcp.web.system.KafkaAuth::ensure;
            KafkaFullCleanup.dropUsers = org.daemoxcp.web.system.DebeziumUser::dropAllOwn;
            KafkaTopics.tool = KafkaTopics.KAFKA_TOPICS;
            KafkaTopics.running = () -> KafkaApi.checkServiceStatus("kafka");
            org.daemoxcp.web.system.KafkaConnect.base = realBase;
            connect.stop(0);
            try (var walk = Files.walk(tools)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void complete() throws Exception {
        OUT.println("== 1. Everything in place ==");
        fresh();
        Run r = reset();
        JSONObject end = r.last().data();
        check("\"complete\", once and last, with the connectors deleted: " + r.last(), r.done() && r.last().name().equals("complete")
                && r.count("complete") == 1 && r.count("error_event") == 0 && end.optBoolean("success") && end.optInt("connectorsDeleted") == 2
                && tr("server.kafka.sse.resetDone", Map.of("n", 2, "s", end.optLong("elapsedSeconds"))).equals(end.optString("message")));
        check("  each connector deleted in Connect", connectAsked.contains("DELETE /connectors/kst-a") && connectAsked.contains("DELETE /connectors/kst-b"));
        check("  in order: Connect stopped, Kafka stopped, the leftovers ended, the data formatted, Kafka started, Connect"
                + " started, the authentication, the users: " + steps,
                steps.equals(List.of("stop kafka_connect", "stop kafka", "leftovers", "format", "pid folder", "start kafka",
                        "start kafka_connect", "auth", "users")));
        check("  Connect's three topics, with their partitions, made before Connect starts: " + made(),
                made().equals(List.of("connect-configs 1", "connect-offsets 25", "connect-status 5")) && topicsMadeWhenConnectStarted == 3);
        check("  each compacted, one replica, made only if missing", madeArgs().size() == 3 && madeArgs().stream().allMatch(a ->
                a.contains("--create --if-not-exists") && a.contains("--replication-factor 1") && a.contains("--config cleanup.policy=compact")));
        check("  the new cluster's id said", r.said(tr("server.kafka.sse.formatted"), tr("server.kafka.sse.newId", Map.of("id", "kst-cluster-1"))));
        check("  the steps counted out of eight, the last at 100%", r.events().stream().filter(e -> e.name().equals("progress"))
                .allMatch(e -> e.data().optInt("total") == 8 && e.data().optInt("percent") == e.data().optInt("step") * 100 / 8)
                && r.events().stream().anyMatch(e -> e.name().equals("progress") && e.data().optInt("percent") == 100));
        check("  the authentication said on", r.said(tr("server.kafka.auth.on"), ""));

        fresh();
        users = 3;
        r = reset();
        check("connectors' users left over dropped: said, and still complete", r.done() && r.said(tr("server.kafka.reset.usersDropped", Map.of("n", 3)), ""));

        fresh();
        connectDown = true;
        r = reset();
        check("Connect not answering at the start: said, the reset goes on (Kafka's data hold the connectors) and completes",
                r.done() && r.said(tr("server.kafka.sse.rConnectDown"), "") && r.last().data().optInt("connectorsDeleted", -1) == 0
                        && at("format") > 0 && at("users") > 0);

        fresh();
        undeletable.add("kst-b");
        r = reset();
        check("a connector Connect does not delete: named, not counted", r.done() && r.said(tr("server.kafka.reset.notDeleted").trim(), "kst-b")
                && r.last().data().optInt("connectorsDeleted") == 1);
    }

    static void stops() throws Exception {
        OUT.println("\n== 2. Nothing emptied while Kafka answers ==");
        fresh();
        stuck.add("kafka");
        Run r = reset();
        check("Kafka still up after its stop, ended with the leftovers: the reset goes on", r.done() && at("leftovers") < at("format"));
        for (String s : List.of("kafka", "connect")) {
            fresh();
            unkillable.add(s);
            r = reset();
            check(s + " still answering after the stop and the leftovers: stopped, said, nothing emptied or started (" + steps + ")",
                    !r.done() && tr("server.kafka.reset.notStopped").equals(r.error()) && at("format") < 0 && nothingStarted());
        }
        fresh();
        // The controller's port answering alone (the broker's gone): still Kafka.
        KafkaServices.answers = s -> s.equals("controller") || Boolean.TRUE.equals(answering.get(s));
        r = reset();
        KafkaServices.answers = s -> Boolean.TRUE.equals(answering.get(s));
        check("the controller still answering: the same", !r.done() && tr("server.kafka.reset.notStopped").equals(r.error()) && at("format") < 0);

        fresh();
        formatAs = () -> { throw new IOException("kafka-storage.sh: /var/db/kafka/meta.properties: Permission denied"); };
        r = reset();
        check("the data not emptied and formatted: said without the error's text, nothing started: " + r.error(),
                !r.done() && tr("server.kafka.reset.notFormatted").equals(r.error()) && !r.text().contains("/var/db/kafka") && nothingStarted());
        fresh();
        formatAs = () -> { throw new IllegalStateException("boom at /usr/local/share/java/kafka"); };
        r = reset();
        check("anything else going wrong: the generic sentence, no exception's text: " + r.error(),
                !r.done() && tr("server.kafka.sse.failed").equals(r.error()) && !r.text().contains("boom") && !r.text().contains("/usr/local"));
    }

    static void starts() throws Exception {
        OUT.println("\n== 3. Started again, and what is missing said ==");
        fresh();
        deaf.add("kafka");
        Run r = reset();
        check("Kafka not up after its start: stopped there, no topic made, Connect not started: " + r.error(),
                !r.done() && tr("server.kafka.reset.kafkaNotUp").equals(r.error()) && made().isEmpty() && at("start kafka_connect") < 0);

        fresh();
        Files.writeString(tools.resolve("refuse"), "connect-offsets\n");
        r = reset();
        String topic = tr("server.kafka.reset.topicNotMade", Map.of("topic", "connect-offsets"));
        check("a topic of Connect's not made: named, the rest still done (Connect started, authentication, users): " + r.error(),
                !r.done() && tr("server.kafka.reset.notAll", Map.of("list", topic)).equals(r.error())
                        && made().equals(List.of("connect-configs 1", "connect-status 5")) && at("start kafka_connect") > 0 && at("users") > 0);

        fresh();
        deaf.add("connect");
        r = reset();
        check("Connect not up: said", !r.done() && tr("server.kafka.reset.notAll", Map.of("list", tr("server.kafka.reset.connectNotUp"))).equals(r.error()));

        fresh();
        authOn = false;
        r = reset();
        check("the authentication not on: said, in the steps and at the end", !r.done() && r.said(tr("server.kafka.auth.notOn"), "")
                && tr("server.kafka.reset.notAll", Map.of("list", tr("server.kafka.reset.authOff"))).equals(r.error()));

        fresh();
        users = -1;
        r = reset();
        check("the connectors' users not looked at (MySQL did not answer): said", !r.done()
                && tr("server.kafka.reset.notAll", Map.of("list", tr("server.kafka.reset.usersUnchecked"))).equals(r.error()));

        fresh();
        Files.writeString(tools.resolve("refuse"), "connect-status\n");
        deaf.add("connect");
        users = -1;
        r = reset();
        check("several missing: all named, in order", !r.done() && tr("server.kafka.reset.notAll", Map.of("list", String.join("; ",
                tr("server.kafka.reset.topicNotMade", Map.of("topic", "connect-status")), tr("server.kafka.reset.connectNotUp"),
                tr("server.kafka.reset.usersUnchecked")))).equals(r.error()));
    }

    static void pageGone() throws Exception {
        OUT.println("\n== 4. The page goes away ==");
        fresh();
        OutputStream gone = new OutputStream() {
            @Override public void write(int b) throws IOException { throw new IOException("Broken pipe"); }
            @Override public void write(byte[] b, int off, int len) throws IOException { throw new IOException("Broken pipe"); }
        };
        boolean thrown = false;
        try {
            KafkaFullCleanup.run(gone);
        } catch (IOException e) {
            thrown = true;
        }
        check("the first event not delivered: the reset stops, nothing stopped or emptied (" + steps + ")", thrown && steps.isEmpty());
    }

    static void stream(String sid) throws Exception {
        OUT.println("\n== 5. Through the stream ==");
        fresh();
        int startedBefore = FakeExchange.audit("KAFKA_RESET_STARTED").size(), doneBefore = FakeExchange.audit("KAFKA_RESET_DONE").size();
        String job = KafkaEventStream.offer(sid, new JSONObject().put("action", "fullCleanup"));
        FakeExchange ex = FakeExchange.run(new KafkaEventStream(), new FakeExchange("GET", "/kafka_sse?job=" + job, null).withCookie());
        List<Event> events = events(ex.text());
        check("the reset runs: \"complete\" (" + (events.isEmpty() ? "nothing" : events.get(events.size() - 1)) + ")",
                ex.status == 200 && !events.isEmpty() && events.get(events.size() - 1).name().equals("complete"));
        check("  an event stream with its charset, never cached", "text/event-stream; charset=utf-8".equals(ex.responseHeaders.getFirst("Content-Type"))
                && "no-store".equals(ex.responseHeaders.getFirst("Cache-Control")));
        List<String> started = FakeExchange.audit("KAFKA_RESET_STARTED"), done = FakeExchange.audit("KAFKA_RESET_DONE");
        check("  in the audit log at its start and at its end, with who and from where: " + done,
                started.size() == startedBefore + 1 && done.size() == doneBefore + 1
                        && started.get(started.size() - 1).startsWith("Admin|") && done.get(done.size() - 1).startsWith("Admin|")
                        && done.get(done.size() - 1).endsWith("|" + FakeExchange.IP));
        String turn = org.daemoxcp.web.system.KafkaOperation.take("kst-turn", "kst");
        check("  the Kafka turn given back", turn == null);
        org.daemoxcp.web.system.KafkaOperation.release("kst-turn");

        fresh();
        deaf.add("kafka");
        int notDoneBefore = FakeExchange.audit("KAFKA_RESET_NOT_DONE").size();
        job = KafkaEventStream.offer(sid, new JSONObject().put("action", "fullCleanup"));
        ex = FakeExchange.run(new KafkaEventStream(), new FakeExchange("GET", "/kafka_sse?job=" + job, null).withCookie());
        events = events(ex.text());
        check("a reset that stops: its reason, and \"not done\" in the audit log",
                !events.isEmpty() && events.get(events.size() - 1).name().equals("error_event")
                        && FakeExchange.audit("KAFKA_RESET_NOT_DONE").size() == notDoneBefore + 1);

        fresh();
        check("another operation holding the turn", org.daemoxcp.web.system.KafkaOperation.take("kst-other", "kst other") == null);
        startedBefore = FakeExchange.audit("KAFKA_RESET_STARTED").size();
        job = KafkaEventStream.offer(sid, new JSONObject().put("action", "fullCleanup"));
        ex = FakeExchange.run(new KafkaEventStream(), new FakeExchange("GET", "/kafka_sse?job=" + job, null).withCookie());
        events = events(ex.text());
        org.daemoxcp.web.system.KafkaOperation.release("kst-other");
        check("  the reset refused, nothing stopped, not in the audit log as started (" + steps + ")",
                events.size() == 1 && events.get(0).name().equals("error_event") && steps.isEmpty()
                        && FakeExchange.audit("KAFKA_RESET_STARTED").size() == startedBefore);

        OUT.println("\n== 6. The stream's identifiers ==");
        String id = "0123456789abcdef".repeat(4);
        check("job=ID: the ID", id.equals(KafkaEventStream.jobIdOf("job=" + id)) && id.equals(KafkaEventStream.jobIdOf("a=1&job=" + id)));
        check("  the first job= only", id.equals(KafkaEventStream.jobIdOf("job=" + id + "&job=" + "f".repeat(64))));
        for (String q : new String[]{null, "", "job=", "job=" + id.toUpperCase(), "job=" + id.substring(1), "job=" + id + "0",
                "xjob=" + id, "job=" + id + "%00", "job=" + id.replace('a', 'g'), "JOB=" + id})
            check("  not one: " + q, KafkaEventStream.jobIdOf(q) == null);
    }
}
