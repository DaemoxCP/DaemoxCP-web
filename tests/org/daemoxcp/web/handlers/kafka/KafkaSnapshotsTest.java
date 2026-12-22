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

import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The snapshot's progress, a connector's phase and the orphan topics (/kafka_api: snapshot_progress, snapshot_phase,
 * orphan_topics, orphan_topics_delete) in the pages' shape (PAGES-SHAPE.md section 7), with the real handler and, of
 * this run, a Kafka Connect that answers on a port of its own, a topics tool that lists and deletes in a folder of its
 * own, the system's logs under a folder of its own, du and the offsets' reader recorded: the VM's Kafka, its topics and
 * its logs are never touched.
 *
 * <p>Connect or Kafka not answering said with its status (until 06/12/2026 200 and "success": false, and a topics tool
 * that failed counted no topic); the free space as df says it, Kafka's data as du says it as kafka, Connect's lines
 * without its access log, links never followed; a phase only for a connector Connect has; a topic judged an orphan
 * only when the panel can tell, never a sink's, a transaction topic, a table matched by a pattern, a connector's that
 * renames its topics or whose configuration did not come; each deleted topic in the audit log, a refused one said.
 *
 * <p>As root on the VM. Prints ALL GREEN, exit 1 otherwise.
 */
public class KafkaSnapshotsTest {

    static final PrintStream OUT = System.out;
    static int failures = 0;
    static String csrf;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static FakeExchange act(String action, Object... kv) throws Exception {
        JSONObject b = new JSONObject().put("action", action);
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] != null) b.put((String) kv[i], kv[i + 1]);
        }
        return FakeExchange.run(new KafkaApi(), new FakeExchange("POST", "/kafka_api", b.toString()).withCookie().withToken(csrf));
    }

    static JSONObject json(FakeExchange ex) {
        try { return ex.json(); } catch (Exception e) { return new JSONObject(); }
    }

    static boolean clean(FakeExchange ex) {
        String type = ex.responseHeaders.getFirst("Content-Type");
        return type != null && type.equalsIgnoreCase("application/json; charset=utf-8")
                && "no-store".equals(ex.responseHeaders.getFirst("Cache-Control"));
    }

    static boolean refused(FakeExchange ex, int status, String text) {
        JSONObject j = json(ex);
        return ex.status == status && clean(ex) && j.length() == 2 && !j.optBoolean("success", true) && text.equals(j.optString("error"));
    }

    static String said(FakeExchange ex) {
        String t = ex.text();
        return ex.status + " " + (t.length() > 300 ? t.substring(0, 300) + "..." : t);
    }

    static String tr(String key) { return I18n.tr(key); }

    static String tr(String key, Map<String, Object> values) { return I18n.tr(key, values); }

    // Kafka Connect of this run: its list, each connector's configuration and status.
    static volatile boolean down;
    static volatile String list = "[]";
    static final Map<String, String> configs = new ConcurrentHashMap<>();
    static final Map<String, String> statuses = new ConcurrentHashMap<>();
    static final java.util.Set<String> stopped = ConcurrentHashMap.newKeySet();
    static final List<String> connectAsked = java.util.Collections.synchronizedList(new ArrayList<>());
    // What du and the offsets' reader were asked, and say.
    static final List<List<String>> duCalls = java.util.Collections.synchronizedList(new ArrayList<>());
    static volatile Shell.Result du = new Shell.Result(0, "1234\t/var/db/kafka\n", false, List.of());
    static final AtomicInteger offsetReads = new AtomicInteger();
    static volatile String offset = "";
    /** Connect not deleting the offsets; how many times it refuses to start a connector again. */
    static volatile boolean keepsOffsets;
    static final AtomicInteger refusesResume = new AtomicInteger();
    // The topics tool's folder: the topics it lists, those it refuses to delete, what it was asked.
    static Path tools;

    static void topics(String... names) throws Exception {
        Files.writeString(tools.resolve("topics"), names.length == 0 ? "" : String.join("\n", names) + "\n");
    }

    static List<String> asked(String file) throws Exception {
        Path p = tools.resolve(file);
        return Files.exists(p) ? Files.readAllLines(p) : List.of();
    }

    static String connectors(String... names) {
        JSONArray a = new JSONArray();
        for (String n : names) a.put(n);
        return a.toString();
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
        csrf = Main.sessionsManager.getCsrfToken(sid);

        HttpServer connect = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        connect.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            connectAsked.add(method + " " + path);
            int status = 200;
            String body = "{}";
            String named = path.startsWith("/connectors/") ? path.substring("/connectors/".length()).split("/")[0] : "";
            if (down) {
                status = 503;
            } else if (method.equals("PUT") && path.endsWith("/stop")) {
                stopped.add(named);
                status = 202;
                body = "";
            } else if (method.equals("PUT") && path.endsWith("/resume")) {
                if (refusesResume.getAndUpdate(n -> Math.max(0, n - 1)) > 0) status = 409;
                else stopped.remove(named);
                body = "";
            } else if (method.equals("DELETE") && path.endsWith("/offsets") && keepsOffsets) {
                status = 500;
            } else if (method.equals("DELETE") && path.endsWith("/offsets")) {
                body = "{\"message\":\"The offsets for this connector have been reset successfully\"}";
            } else if (method.equals("DELETE")) {
                JSONArray left = new JSONArray();
                for (Object n : new JSONArray(list)) if (!named.equals(n)) left.put(n);
                list = left.toString();
                status = 204;
                body = "";
            } else if (path.endsWith("/status") && stopped.contains(named)) {
                body = "{\"connector\":{\"state\":\"STOPPED\"},\"tasks\":[]}";
            } else if (path.equals("/connectors")) {
                body = list;
            } else if (path.startsWith("/connectors/") && (path.endsWith("/config") || path.endsWith("/status"))) {
                String rest = path.substring("/connectors/".length());
                String name = rest.substring(0, rest.lastIndexOf('/'));
                body = (path.endsWith("/config") ? configs : statuses).get(name);
                if (body == null) { status = 404; body = "{\"error_code\":404}"; }
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        });
        connect.start();
        String realBase = org.daemoxcp.web.system.KafkaConnect.base;
        org.daemoxcp.web.system.KafkaConnect.base = "http://127.0.0.1:" + connect.getAddress().getPort();

        Path root = Files.createTempDirectory("kst");
        tools = Files.createTempDirectory("kst-tools");
        Path tool = tools.resolve("kafka-topics.sh");
        // Lists the topics of its folder; deletes by writing the name down, refusing those of its "refuse" file.
        Files.writeString(tool, "#!/bin/sh\nD='" + tools + "'\necho x >> \"$D/calls\"\n"
                + "case \"$*\" in\n  *--list*) cat \"$D/topics\"; exit 0;;\n"
                + "  *--delete*) for a in \"$@\"; do last=\"$a\"; done; echo \"$last\" >> \"$D/deleted\"; "
                + "grep -qxF \"$last\" \"$D/refuse\" 2>/dev/null && exit 1; exit 0;;\nesac\nexit 1\n");
        tool.toFile().setExecutable(true);
        KafkaServices.root = root;
        KafkaTopics.tool = tool.toString();
        KafkaTopics.running = () -> true;
        KafkaSnapshots.asKafka = c -> { duCalls.add(c); return du; };
        KafkaSnapshots.lastOffset = n -> { offsetReads.incrementAndGet(); return offset; };
        KafkaConnectors.connectRunning = () -> true;
        try {
            progress(root);
            phase();
            orphans();
            deletion();
            cleanup();
            newCopy();
            sources();
            slowConsumer();
        } finally {
            KafkaConnectors.connectRunning = () -> KafkaApi.checkServiceStatus("connect");
            org.daemoxcp.web.system.KafkaConnect.base = realBase;
            KafkaTopics.tool = KafkaTopics.KAFKA_TOPICS;
            KafkaTopics.running = () -> KafkaApi.checkServiceStatus("kafka");
            connect.stop(0);
            for (Path top : List.of(root, tools)) {
                try (var walk = Files.walk(top)) {
                    for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
                }
            }
        }
        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    /**
     * A connector's offsets read by Kafka's console consumer, a JVM of its own: given its start and its ten seconds
     * without new records (12/12/2026; until then 25 s in all, while the start alone took over 10 s on the loaded VM).
     * One that answers in 33 s (more than the start alone) is read, and it was told to stop after ten seconds without a
     * record.
     */
    static void slowConsumer() throws Exception {
        OUT.println("\n== The offsets read by a slow consumer ==");
        Path fake = Files.createTempFile(tools, "kafka-console-consumer", ".sh");
        Path args = tools.resolve("consumer-args");
        Files.writeString(fake, "#!/bin/sh\necho \"$*\" > '" + args + "'\nsleep 33\nprintf '[\"kst-slow\",{\"server\":\"kst\"}]\\t{\"pos\":4}\\n'\n");
        fake.toFile().setExecutable(true);
        KafkaTopics.consumer = fake.toString();
        try {
            long start = System.currentTimeMillis();
            String record = KafkaTopics.lastOffsetOf("kst-slow");
            check("a consumer that answers in 33 s: its record read (" + (System.currentTimeMillis() - start) + " ms): " + record,
                    record.contains("\"kst-slow\"") && record.contains("\"pos\":4"));
            String told = Files.exists(args) ? Files.readString(args).trim() : "";
            check("  told to stop after ten seconds without a record: " + told, (" " + told + " ").contains(" --timeout-ms 10000 ")
                    && told.contains("--topic connect-offsets --from-beginning"));
        } finally {
            KafkaTopics.consumer = KafkaTopics.KAFKA_CONSOLE_CONSUMER;
        }
    }

    static Map<String, JSONObject> byName(JSONArray a) {
        Map<String, JSONObject> out = new LinkedHashMap<>();
        for (int i = 0; a != null && i < a.length(); i++) out.put(a.getJSONObject(i).optString("name"), a.getJSONObject(i));
        return out;
    }

    static void progress(Path root) throws Exception {
        OUT.println("== The snapshot's progress ==");
        Path log = root.resolve("var/log");
        Files.createDirectories(log);
        Files.createDirectories(root.resolve("var/db"));
        StringBuilder messages = new StringBuilder("Dec  6 10:00:00 vm sshd[1]: not Connect's\n");
        for (int i = 1; i <= 8; i++) messages.append("Dec  6 10:00:0").append(i).append(" vm kafka_connect[9]: line ").append(i).append('\n');
        messages.append("Dec  6 10:01:00 vm kafka_connect[9]: INFO RestServer GET /connectors 200\n");
        Files.writeString(log.resolve("messages"), messages.toString());
        Files.writeString(log.resolve("kafka-connect.log"), "Kafka_Connect a\nkafka_connect b\nkafka_connect c\nsomething else\n");
        // A link where a log could be: never followed, its file never read.
        Path elsewhere = root.resolve("elsewhere.txt");
        Files.writeString(elsewhere, "kafka_connect SECRET-OF-ANOTHER-FILE\n");
        Files.createSymbolicLink(log.resolve("daemon.log"), elsewhere);

        list = connectors("mysql-shop-connector", "legacy", "all-tables");
        configs.put("mysql-shop-connector", "{\"topic.prefix\":\"shop\",\"database.server.name\":\"other\",\"table.include.list\":\"shop.orders,shop.items, shop.users\"}");
        statuses.put("mysql-shop-connector", "{\"connector\":{\"state\":\"RUNNING\"},\"tasks\":[{\"id\":0,\"state\":\"RUNNING\"}]}");
        configs.put("legacy", "{\"database.server.name\":\"old\",\"table.whitelist\":\"old.t1\"}");
        statuses.put("legacy", "{\"connector\":{\"state\":\"FAILED\",\"trace\":\"boom\"},\"tasks\":[{\"id\":0,\"state\":\"UNASSIGNED\",\"trace\":\"task boom\"}]}");
        configs.put("all-tables", "{\"topic.prefix\":\"every\"}");
        statuses.put("all-tables", "{\"connector\":{\"state\":\"PAUSED\"},\"tasks\":[]}");
        topics("shop", "shop.shop.orders", "shop.shop.Users", "shop.transaction", "shop.shop.a.b", "old.old.t1", "every.db.x", "foreign.db.t");

        KafkaSnapshots.forget();
        FakeExchange first = act("snapshot_progress");
        JSONObject j = json(first);
        Map<String, JSONObject> c = byName(j.optJSONArray("connectors"));
        JSONObject shop = c.getOrDefault("mysql-shop-connector", new JSONObject()), legacy = c.getOrDefault("legacy", new JSONObject()),
                every = c.getOrDefault("all-tables", new JSONObject());
        check("200, clean, every connector of Connect, not cached (" + said(first) + ")",
                first.status == 200 && clean(first) && j.optBoolean("success") && c.keySet().equals(java.util.Set.of("mysql-shop-connector", "legacy", "all-tables"))
                        && !j.optBoolean("cached", true) && j.optLong("ageSeconds", -1) == 0);
        check("a connector's tables against its topics: 2 of 3 (a table matched with its case ignored; the transaction topic, a topic"
                        + " of another shape and the DDL topic not counted; topic.prefix before database.server.name)",
                "shop".equals(shop.optString("topicPrefix")) && shop.optInt("tablesExpected") == 3 && shop.optInt("topicsCreated") == 2
                        && shop.optInt("percent") == 66 && "RUNNING".equals(shop.optString("connectorState")) && "RUNNING".equals(shop.optString("taskState"))
                        && shop.optString("trace").isEmpty());
        check("before Debezium 2: database.server.name and table.whitelist; the connector's trace before its task's",
                "old".equals(legacy.optString("topicPrefix")) && legacy.optInt("tablesExpected") == 1 && legacy.optInt("topicsCreated") == 1
                        && legacy.optInt("percent") == 100 && "FAILED".equals(legacy.optString("connectorState"))
                        && "UNASSIGNED".equals(legacy.optString("taskState")) && "boom".equals(legacy.optString("trace")));
        check("every table captured: no ratio (-1), no task",
                every.optInt("tablesExpected", -2) == 0 && every.optInt("percent") == -1 && "PAUSED".equals(every.optString("connectorState"))
                        && every.optString("taskState", "x").isEmpty());
        check("Kafka's data as du says it, run as kafka, without a shell: " + duCalls,
                j.optLong("kafkaDataMb") == 1234 && duCalls.size() == 1 && duCalls.get(0).equals(List.of("/usr/bin/du", "-sm", "--", "/var/db/kafka")));
        // df of the same folder, as the system says it: the free space and how full it is.
        Shell.Result df = Shell.run(java.time.Duration.ofSeconds(20), "/bin/df", "-m", root.resolve("var/db").toString());
        String[] cols = df.outputTrim().lines().reduce((a, b) -> b).orElse("").trim().split("\\s+");
        long dfFree = cols.length > 4 ? Long.parseLong(cols[3]) : -99;
        int dfPct = cols.length > 4 ? Integer.parseInt(cols[4].replace("%", "")) : -99;
        check("the free space and the use as df says them (" + j.opt("freeMb") + " MB, " + j.opt("usedPercent") + "%; df: " + dfFree + " MB, " + dfPct + "%)",
                Math.abs(j.optLong("freeMb", -1000) - dfFree) <= 64 && Math.abs(j.optInt("usedPercent", -1000) - dfPct) <= 1);
        // df's own sums (FreeBSD's df.c): used = blocks - free, against used + available, printed with "%.0f" (a half to the even).
        check("how full, as df says it: 600 used of 1000, 100 kept for root, 300 available -> 67; 1 of 3 -> 33; 0.5 -> 0, 1.5 -> 2,"
                        + " 2.5 -> 2; neither used nor available -> 100",
                KafkaSnapshots.usedPercent(1000, 400, 300) == 67 && KafkaSnapshots.usedPercent(3, 2, 2) == 33
                        && KafkaSnapshots.usedPercent(200, 199, 199) == 0 && KafkaSnapshots.usedPercent(200, 197, 197) == 2
                        && KafkaSnapshots.usedPercent(200, 195, 195) == 2 && KafkaSnapshots.usedPercent(50, 50, 0) == 100);
        String phaseLog = j.optString("phaseLog");
        List<String> shown = phaseLog.lines().toList();
        check("Connect's last 10 lines from the logs (the access log's left out, other lines left out, a link not followed): " + shown,
                shown.size() == 10 && shown.get(0).endsWith("line 2") && shown.get(6).endsWith("line 8")
                        && shown.subList(7, 10).equals(List.of("Kafka_Connect a", "kafka_connect b", "kafka_connect c"))
                        && !phaseLog.contains("RestServer") && !phaseLog.contains("SECRET") && !phaseLog.contains("sshd"));

        int calls = asked("calls").size();
        FakeExchange again = act("snapshot_progress");
        JSONObject k = json(again);
        check("asked again within 30 s: the same, cached, with no tool started (" + said(again) + ")",
                again.status == 200 && k.optBoolean("cached") && k.optLong("ageSeconds", -1) >= 0 && duCalls.size() == 1
                        && asked("calls").size() == calls && k.optJSONArray("connectors").similar(j.optJSONArray("connectors")));

        KafkaSnapshots.forget();
        du = new Shell.Result(1, "du: /var/db/kafka: No such file or directory", false, List.of());
        JSONObject noDu = json(act("snapshot_progress"));
        check("du saying no size: none said (never 0)", noDu.optBoolean("success") && !noDu.has("kafkaDataMb"));
        du = new Shell.Result(0, "1234\t/var/db/kafka\n", false, List.of());

        KafkaSnapshots.forget();
        down = true;
        check("Connect not answering: 503 (until 06/12/2026 200)", refused(act("snapshot_progress"), 503, tr("server.kafka.connect.noAnswer8083")));
        down = false;
        check("  the refusal kept as long as an answer: 503 again with Connect back", refused(act("snapshot_progress"), 503, tr("server.kafka.connect.noAnswer8083")));
        KafkaSnapshots.forget();
        KafkaTopics.running = () -> false;
        check("Kafka not running: 503", refused(act("snapshot_progress"), 503, tr("server.kafka.notRunning")));
        KafkaTopics.running = () -> true;
        KafkaSnapshots.forget();
        String tool = KafkaTopics.tool;
        KafkaTopics.tool = "/usr/bin/false";
        try {
            check("Kafka's tool failing: 500 (until 06/12/2026 every connector at 0 topics)",
                    refused(act("snapshot_progress"), 500, tr("server.kafka.topic.listFailed")));
        } finally {
            KafkaTopics.tool = tool;
            KafkaSnapshots.forget();
        }
    }

    static void phase() throws Exception {
        OUT.println("== A connector's phase ==");
        String n = "mysql-shop-connector";
        String key = "[\"" + n + "\",{\"server\":\"shop\"}]\t";
        check("read from the offset: snapshot (true, or a kind of snapshot), streaming (a binlog position), unknown otherwise",
                "snapshot".equals(KafkaSnapshots.phaseOf(key + "{\"file\":\"binlog.000003\",\"pos\":157,\"snapshot\":true}", n))
                        && "snapshot".equals(KafkaSnapshots.phaseOf(key + "{\"file\":\"binlog.000003\",\"snapshot\":\"INITIAL\"}", n))
                        && "streaming".equals(KafkaSnapshots.phaseOf(key + "{\"file\":\"binlog.000003\",\"pos\":157}", n))
                        && "streaming".equals(KafkaSnapshots.phaseOf(key + "{\"file\":\"binlog.000003\",\"snapshot\":false}", n))
                        && "unknown".equals(KafkaSnapshots.phaseOf(key + "{\"ts_sec\":1}", n))
                        && "unknown".equals(KafkaSnapshots.phaseOf(key + "null", n))
                        && "unknown".equals(KafkaSnapshots.phaseOf(key + "not json", n))
                        && "unknown".equals(KafkaSnapshots.phaseOf("", n)) && "unknown".equals(KafkaSnapshots.phaseOf(null, n))
                        && "unknown".equals(KafkaSnapshots.phaseOf("{\"file\":\"binlog.000003\"}", n)));
        check("  a record of another connector, whose name starts the same or whose value names this one: unknown",
                "unknown".equals(KafkaSnapshots.phaseOf("[\"" + n + "-2\",{\"server\":\"shop\"}]\t{\"file\":\"b\"}", n))
                        && "unknown".equals(KafkaSnapshots.phaseOf("[\"other\",{\"server\":\"x\"}]\t{\"file\":\"b\",\"note\":\"" + n + "\"}", n)));

        list = connectors(n, "legacy");
        for (Object v : new Object[] { null, "", "a b", "x;y", 5, JSONObject.NULL, new JSONArray().put(n) })
            check("connector " + v + ": 400, nothing read", refused(act("snapshot_phase", "connector", v), 400, tr("server.kafka.badConnector")));
        check("  nothing read for them", offsetReads.get() == 0);
        check("a connector Connect does not have: 404, nothing read",
                refused(act("snapshot_phase", "connector", "kat-none"), 404, tr("server.kafka.conn.notFound", Map.of("name", "kat-none")))
                        && offsetReads.get() == 0);
        down = true;
        check("Connect not answering: 503", refused(act("snapshot_phase", "connector", n), 503, tr("server.kafka.connect.noAnswer8083")));
        down = false;

        offset = key + "{\"file\":\"binlog.000003\",\"pos\":157,\"snapshot\":true}";
        FakeExchange first = act("snapshot_phase", "connector", n);
        JSONObject j = json(first);
        check("its phase: 200, in the request's language, read once, without the offset itself (" + said(first) + ")",
                first.status == 200 && clean(first) && j.optBoolean("success") && "snapshot".equals(j.optString("phaseCode"))
                        && tr("server.kafka.status.snapshot").equals(j.optString("phase")) && !j.optBoolean("cached", true)
                        && offsetReads.get() == 1 && !j.has("offsetRaw") && j.length() == 4);
        offset = key + "{\"file\":\"binlog.000003\",\"pos\":200}";
        JSONObject again = json(act("snapshot_phase", "connector", n));
        check("  asked again: the same, cached, not read again", again.optBoolean("cached") && "snapshot".equals(again.optString("phaseCode"))
                && offsetReads.get() == 1);
        JSONObject other = json(act("snapshot_phase", "connector", "legacy"));
        check("  another connector: its own phase, read (one cache per connector)", !other.optBoolean("cached", true)
                && "unknown".equals(other.optString("phaseCode")) && offsetReads.get() == 2);
        // The connector gone from Connect and back: its cached phase went with it.
        list = connectors("legacy");
        act("snapshot_phase", "connector", "legacy");
        list = connectors(n, "legacy");
        JSONObject back = json(act("snapshot_phase", "connector", n));
        check("a connector gone from Connect leaves the cache (the cache never grows with names): back, it is read again",
                !back.optBoolean("cached", true) && "streaming".equals(back.optString("phaseCode")) && offsetReads.get() == 3);
        I18n.setCurrent("it");
        try {
            JSONObject it = json(act("snapshot_phase", "connector", n));
            check("  a cached phase in the language of the request that asks", tr("server.kafka.status.streaming").equals(it.optString("phase"))
                    && it.optBoolean("cached"));
        } finally {
            I18n.setCurrent("en");
        }
        KafkaSnapshots.forget();
    }

    static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i));
        return out;
    }

    static void orphans() throws Exception {
        OUT.println("== The orphan topics ==");
        list = connectors("mysql-shop-connector", "mysql-shop2-connector", "every", "sink", "sinkre", "pat", "eu", "hist");
        configs.clear();
        configs.put("mysql-shop-connector", "{\"topic.prefix\":\"shop\",\"table.include.list\":\"shop.orders,shop.items,shop.my table\","
                + "\"schema.history.internal.kafka.topic\":\"schema-changes.shop\"}");
        configs.put("mysql-shop2-connector", "{\"topic.prefix\":\"shop\",\"table.include.list\":\"shop.users\"}");
        configs.put("every", "{\"topic.prefix\":\"every\"}");
        configs.put("sink", "{\"connector.class\":\"io.example.JdbcSink\",\"topics\":\"shop.shop.archive, other.x\"}");
        configs.put("sinkre", "{\"connector.class\":\"io.example.JdbcSink\",\"topics.regex\":\"shop\\\\.shop\\\\.log_.*\"}");
        configs.put("pat", "{\"topic.prefix\":\"pp\",\"table.include.list\":\"pp\\\\.t[0-9]+\"}");
        configs.put("eu", "{\"topic.prefix\":\"shop.eu\",\"table.include.list\":\"eu.t1\"}");
        configs.put("hist", "{\"topic.prefix\":\"hp\",\"table.include.list\":\"hp.a\",\"schema.history.internal.kafka.topic\":\"history.of.hp\"}");
        topics("__consumer_offsets", "connect-offsets", "schema-changes.shop", "history.of.hp", "shop", "shop.shop.orders", "shop.shop.Items",
                "shop.shop.users", "shop.shop.old", "shop.transaction", "shop.shop.a.b", "shop.shop.archive", "shop.shop.log_2026",
                "shop.shop.my_table", "every.db.anything", "pp.pp.t12", "pp.pp.x", "foreign.db.t", "shop.eu.eu.t1", "shop.eu.eu.t2", "hp.hp.b");
        List<String> expected = List.of("shop.shop.old", "pp.pp.x", "hp.hp.b");
        FakeExchange scan = act("orphan_topics");
        JSONObject j = json(scan);
        check("only what the panel can tell is an orphan: " + strings(j.optJSONArray("orphans")) + " (" + said(scan) + ")",
                scan.status == 200 && clean(scan) && j.optBoolean("success") && strings(j.optJSONArray("orphans")).equals(expected));
        check("  alive: the DDL topic, the tables (case ignored, a pattern, \"_\" for a space, two connectors of one prefix), a sink's"
                + " topics and pattern, a connector without a list, a table of a longer prefix: " + j.opt("live"), j.optInt("live") == 10);
        check("  left alone: internals, schema histories (a custom one too), a transaction topic, a table's topic of another shape, a"
                + " foreign topic, a topic of two prefixes that one cannot judge", !strings(j.optJSONArray("orphans")).contains("shop.eu.eu.t2"));

        int linesBefore = FakeExchange.audit("KAFKA_TOPIC_DELETED").size();
        for (Object v : new Object[] { null, "delete", "DELETE ", true, 1 })
            check("confirm " + v + ": 400, nothing deleted", refused(act("orphan_topics_delete", "confirm", v), 400, tr("server.common.confirmMissing"))
                    && asked("deleted").isEmpty());

        Files.writeString(tools.resolve("refuse"), "pp.pp.x\n");
        FakeExchange part = act("orphan_topics_delete", "confirm", "DELETE");
        JSONObject p = json(part);
        List<String> lines = FakeExchange.audit("KAFKA_TOPIC_DELETED");
        check("a deletion Kafka refuses: 500, the others deleted, said with the steps (" + said(part) + ")",
                part.status == 500 && clean(part) && p.length() == 3 && !p.optBoolean("success", true)
                        && tr("server.kafka.orphans.someFailed", Map.of("n", 1)).equals(p.optString("error"))
                        && p.optString("output").contains(tr("server.kafka.orphans.failed", Map.of("topic", "pp.pp.x")).strip())
                        && p.optString("output").contains(tr("server.kafka.orphans.deleted", Map.of("topic", "shop.shop.old")).strip()));
        check("  only the orphans asked of Kafka: " + asked("deleted"), new java.util.HashSet<>(asked("deleted")).equals(new java.util.HashSet<>(expected)));
        check("  a line for each deleted, none for the refused: " + lines.subList(linesBefore, lines.size()),
                lines.subList(linesBefore, lines.size()).equals(List.of("Admin|topic=shop.shop.old orphan|" + FakeExchange.IP,
                        "Admin|topic=hp.hp.b orphan|" + FakeExchange.IP)));
        Files.deleteIfExists(tools.resolve("refuse"));
        Files.deleteIfExists(tools.resolve("deleted"));
        FakeExchange all = act("orphan_topics_delete", "confirm", "DELETE");
        JSONObject a = json(all);
        check("all deleted: 200 with how many and the steps (" + said(all) + ")", all.status == 200 && clean(all) && a.optBoolean("success")
                && a.optInt("deleted") == 3 && a.optString("output").contains("pp.pp.x") && a.length() == 3);

        topics("shop", "shop.shop.orders", "foreign.db.t");
        Files.deleteIfExists(tools.resolve("deleted"));
        FakeExchange none = act("orphan_topics_delete", "confirm", "DELETE");
        check("none to delete: 200, 0, said, nothing asked of Kafka",
                none.status == 200 && json(none).optInt("deleted", -1) == 0 && tr("server.kafka.orphans.none").equals(json(none).optString("output"))
                        && asked("deleted").isEmpty());

        // Each case in which the panel cannot tell: refused, for the list and the deletion alike, nothing deleted, no line.
        topics("shop", "shop.shop.orders", "shop.shop.old");
        int before = FakeExchange.audit("KAFKA_TOPIC_DELETED").size();
        Map<String, Runnable> setups = new LinkedHashMap<>();
        Map<String, Object[]> outcomes = new LinkedHashMap<>();
        setups.put("Connect not answering", () -> down = true);
        outcomes.put("Connect not answering", new Object[] { 503, tr("server.kafka.connect.noAnswer8083") });
        setups.put("a connector with a name the panel does not accept", () -> list = connectors("mysql-shop-connector", "bad name!"));
        outcomes.put("a connector with a name the panel does not accept", new Object[] { 409, tr("server.kafka.topicsOf.oddName") });
        setups.put("a configuration Connect does not give", () -> configs.remove("mysql-shop2-connector"));
        outcomes.put("a configuration Connect does not give", new Object[] { 503, tr("server.kafka.topicsOf.configUnread", Map.of("name", "mysql-shop2-connector")) });
        setups.put("a configuration that is not JSON", () -> configs.put("mysql-shop2-connector", "oops"));
        outcomes.put("a configuration that is not JSON", new Object[] { 503, tr("server.kafka.topicsOf.configUnread", Map.of("name", "mysql-shop2-connector")) });
        setups.put("a connector with transforms", () -> configs.put("every", "{\"topic.prefix\":\"every\",\"transforms\":\"route\"}"));
        outcomes.put("a connector with transforms", new Object[] { 409, tr("server.kafka.topicsOf.renamed", Map.of("name", "every")) });
        setups.put("a naming of its own", () -> configs.put("every", "{\"topic.prefix\":\"every\",\"topic.naming.strategy\":\"x.Mine\"}"));
        outcomes.put("a naming of its own", new Object[] { 409, tr("server.kafka.topicsOf.renamed", Map.of("name", "every")) });
        setups.put("a sink's pattern that is not one", () -> configs.put("sinkre", "{\"topics.regex\":\"(\"}"));
        outcomes.put("a sink's pattern that is not one", new Object[] { 409, tr("server.kafka.topicsOf.pattern", Map.of("name", "sinkre")) });
        setups.put("Kafka not running", () -> KafkaTopics.running = () -> false);
        outcomes.put("Kafka not running", new Object[] { 503, tr("server.kafka.notRunning") });
        setups.put("Kafka's tool failing", () -> KafkaTopics.tool = "/usr/bin/false");
        outcomes.put("Kafka's tool failing", new Object[] { 500, tr("server.kafka.topic.listFailed") });
        Map<String, String> good = new LinkedHashMap<>(configs);
        String goodList = list, tool = KafkaTopics.tool;
        for (String what : setups.keySet()) {
            setups.get(what).run();
            try {
                int status = (Integer) outcomes.get(what)[0];
                String text = (String) outcomes.get(what)[1];
                Files.deleteIfExists(tools.resolve("deleted"));
                check(what + ": " + status + " for the list and the deletion, nothing deleted (until 06/12/2026 a guess)",
                        refused(act("orphan_topics"), status, text) && refused(act("orphan_topics_delete", "confirm", "DELETE"), status, text)
                                && asked("deleted").isEmpty());
            } finally {
                down = false;
                list = goodList;
                configs.clear();
                configs.putAll(good);
                KafkaTopics.running = () -> true;
                KafkaTopics.tool = tool;
            }
        }
        check("  no line for any of them", FakeExchange.audit("KAFKA_TOPIC_DELETED").size() == before);

        list = connectors("sink");
        JSONObject sinks = json(act("orphan_topics"));
        check("only connectors without a prefix: no topic judged, said as such (200)", sinks.optBoolean("success") && sinks.optBoolean("noConnector")
                && sinks.optJSONArray("orphans") != null && sinks.optJSONArray("orphans").isEmpty());
        list = "[]";
        JSONObject empty = json(act("orphan_topics"));
        check("no connector: the same", empty.optBoolean("success") && empty.optBoolean("noConnector"));
    }

    /** A job's state once it has ended (at most 30 seconds), and its turn released. */
    static JSONObject until(String id) throws Exception {
        JSONObject job = new JSONObject();
        for (int i = 0; i < 300; i++) {
            job = json(act("kafka_job_status", "jobId", id)).optJSONObject("job");
            if (job == null) return new JSONObject();
            if (!"running".equals(job.optString("status")) && !"pending".equals(job.optString("status"))) break;
            Thread.sleep(100);
        }
        for (int i = 0; i < 50 && org.daemoxcp.web.system.KafkaOperation.holder() != null; i++) Thread.sleep(100);
        return job;
    }

    static final String RUNNING = "{\"connector\":{\"state\":\"RUNNING\"},\"tasks\":[{\"id\":0,\"state\":\"RUNNING\"}]}";
    static final String FAILED = "{\"connector\":{\"state\":\"RUNNING\"},\"tasks\":[{\"id\":0,\"state\":\"FAILED\",\"trace\":\"x\"}]}";
    // Names no connector of the VM has: a deletion removes the connector's password file by its name.
    static final String SHOP = "kst-shop", EU = "kst-eu", SINK = "kst-sink", OTHER = "kst-shop2";

    /** Four connectors: a shop's, a longer prefix under it, a sink reading one of the shop's topics, a prefix that starts the same. */
    static void fourConnectors() throws Exception {
        list = connectors(SHOP, EU, SINK, OTHER);
        configs.clear();
        statuses.clear();
        stopped.clear();
        configs.put(SHOP, "{\"topic.prefix\":\"kshop\",\"table.include.list\":\"db.orders\",\"schema.history.internal.kafka.topic\":\"schema-changes.kshop\"}");
        configs.put(EU, "{\"topic.prefix\":\"kshop.eu\",\"table.include.list\":\"eu.t1\",\"schema.history.internal.kafka.topic\":\"hist.eu\"}");
        configs.put(SINK, "{\"connector.class\":\"io.example.JdbcSink\",\"topics\":\"kshop.db.archive\"}");
        configs.put(OTHER, "{\"topic.prefix\":\"kshop2\",\"table.include.list\":\"db.x\"}");
        for (String n : List.of(SHOP, EU, SINK, OTHER)) statuses.put(n, RUNNING);
        topics("kshop", "kshop.db.orders", "kshop.db.old", "kshop.transaction", "schema-changes.kshop", "kshop.eu", "kshop.eu.eu.t1",
                "hist.eu", "kshop.db.archive", "kshop2", "kshop2.db.x", "foreign.t", "__consumer_offsets", "connect-offsets",
                "__debezium-heartbeat.kshop", "__debezium-heartbeat.kshop.eu", "__debezium-heartbeat.kshop2");
        Files.deleteIfExists(tools.resolve("deleted"));
        Files.deleteIfExists(tools.resolve("refuse"));
        connectAsked.clear();
    }

    static JSONObject deleteWithTopics(String name) throws Exception {
        FakeExchange started = act("delete_connector", "name", name, "deleteTopics", true);
        return started.status == 200 ? until(json(started).optString("jobId")) : new JSONObject().put("refused", said(started));
    }

    static boolean lastLineIsTheTime(JSONObject job) {
        List<String> lines = job.optString("consoleLog").strip().lines().toList();
        return !lines.isEmpty() && lines.getLast().contains(tr("server.kafka.job.time", Map.of("s", "§")).split("§")[0]);
    }

    static void deletion() throws Exception {
        OUT.println("== A connector deleted with its topics ==");
        fourConnectors();
        JSONObject job = deleteWithTopics(SHOP);
        check("deleted with its topics: done, only those that are its alone (" + asked("deleted") + "; " + job.optString("errorMessage") + ")",
                "completed".equals(job.optString("status")) && new java.util.HashSet<>(asked("deleted")).equals(java.util.Set.of("kshop",
                        "kshop.db.orders", "kshop.db.old", "kshop.transaction", "schema-changes.kshop", "__debezium-heartbeat.kshop")) && lastLineIsTheTime(job));
        check("  kept: a longer prefix's topics, what a sink reads, a prefix that starts the same, the internals (until 06/12/2026"
                + " kshop.eu and kshop.eu.eu.t1 went with it)", !asked("deleted").contains("kshop.eu") && !asked("deleted").contains("kshop.eu.eu.t1")
                && !asked("deleted").contains("kshop.db.archive") && !asked("deleted").contains("kshop2"));
        int stop = connectAsked.indexOf("PUT /connectors/" + SHOP + "/stop"), offsets = connectAsked.indexOf("DELETE /connectors/" + SHOP + "/offsets"),
                gone = connectAsked.indexOf("DELETE /connectors/" + SHOP);
        check("  stopped, its offsets removed, then deleted, and said: " + connectAsked.stream().filter(x -> !x.startsWith("GET")).toList(),
                stop >= 0 && offsets > stop && gone > offsets && job.optString("consoleLog").contains(tr("server.kafka.job.offsetsDeleted")));

        fourConnectors();
        job = deleteWithTopics(EU);
        check("a longer prefix's connector: its topics under another connector's prefix stay, its history and its heartbeats' go (" + asked("deleted") + ")",
                "completed".equals(job.optString("status")) && asked("deleted").equals(List.of("hist.eu", "__debezium-heartbeat.kshop.eu")));

        fourConnectors();
        check("Kafka's and Connect's own topics are never deleted, a heartbeats' topic is (" + asked("deleted") + ")",
                !KafkaTopics.deleteOne("__consumer_offsets") && !KafkaTopics.deleteOne("connect-offsets") && asked("deleted").isEmpty()
                        && KafkaTopics.deleteOne("__debezium-heartbeat.kshop") && asked("deleted").equals(List.of("__debezium-heartbeat.kshop")));

        Map<String, Runnable> cannot = new LinkedHashMap<>();
        cannot.put(tr("server.kafka.topicsOf.oddName"), () -> list = connectors(SHOP, EU, "bad name!"));
        cannot.put(tr("server.kafka.topicsOf.configUnread", Map.of("name", OTHER)), () -> configs.remove(OTHER));
        cannot.put(tr("server.kafka.topicsOf.renamed", Map.of("name", EU)), () -> configs.put(EU, "{\"topic.prefix\":\"kshop.eu\",\"transforms\":\"route\"}"));
        cannot.put(tr("server.kafka.topicsOf.pattern", Map.of("name", SINK)), () -> configs.put(SINK, "{\"topics.regex\":\"(\"}"));
        for (Map.Entry<String, Runnable> c : cannot.entrySet()) {
            fourConnectors();
            c.getValue().run();
            job = deleteWithTopics(SHOP);
            String said = tr("server.kafka.job.topicsNotJudged", Map.of("why", c.getKey()));
            check("the topics cannot be judged (" + c.getKey() + "): nothing deleted, the connector neither, said (" + job.optString("errorMessage") + ")",
                    "error".equals(job.optString("status")) && said.equals(job.optString("errorMessage")) && asked("deleted").isEmpty()
                            && connectAsked.stream().noneMatch(x -> x.startsWith("DELETE") || x.startsWith("PUT")) && lastLineIsTheTime(job));
        }

        fourConnectors();
        Files.writeString(tools.resolve("refuse"), "kshop.db.old\n");
        job = deleteWithTopics(SHOP);
        check("a topic Kafka does not delete: the connector and the others gone, the job in error, the topic said (" + job.optString("errorMessage") + ")",
                "error".equals(job.optString("status")) && tr("server.kafka.job.topicsNotDeleted", Map.of("n", 1)).equals(job.optString("errorMessage"))
                        && job.optString("consoleLog").contains(tr("server.kafka.job.topicNotDeleted", Map.of("topic", "kshop.db.old")))
                        && connectAsked.contains("DELETE /connectors/" + SHOP) && asked("deleted").contains("kshop.db.orders"));

        fourConnectors();
        String tool = KafkaTopics.tool;
        KafkaTopics.tool = "/usr/bin/false";
        try {
            job = deleteWithTopics(SHOP);
        } finally {
            KafkaTopics.tool = tool;
        }
        check("Kafka not listing its topics after the deletion: the job in error, said (until 06/12/2026 done, no topic, not a word)",
                "error".equals(job.optString("status")) && tr("server.kafka.job.topicsNotListed").equals(job.optString("errorMessage"))
                        && connectAsked.contains("DELETE /connectors/" + SHOP));

        fourConnectors();
        list = connectors(SHOP, "bad name!");
        FakeExchange quick = act("delete_connector", "name", SHOP, "deleteTopics", false);
        check("deleted without its topics: at once (200), whatever the other connectors, no topic, no offsets touched (" + said(quick) + ")",
                quick.status == 200 && json(quick).optBoolean("success") && connectAsked.contains("DELETE /connectors/" + SHOP)
                        && !connectAsked.contains("PUT /connectors/" + SHOP + "/stop") && asked("deleted").isEmpty());
        check("which topics are a connector's alone, pure: under its prefix or its history, never another's prefix, reading or history",
                KafkaApi.itsAlone(feeds("a", "p", "h"), List.of(feeds("b", "p.x", "")), "p.db.t")
                        && KafkaApi.itsAlone(feeds("a", "p", "h"), List.of(), "h")
                        && !KafkaApi.itsAlone(feeds("a", "p", "h"), List.of(feeds("b", "p.x", "")), "p.x.db.t")
                        && !KafkaApi.itsAlone(feeds("a", "p", "h"), List.of(feeds("b", "q", "h")), "h")
                        && !KafkaApi.itsAlone(feeds("a", "p", "h"), List.of(feeds("b", "", "")), "pz.db.t")
                        && !KafkaApi.itsAlone(feeds("a", "", ""), List.of(), "p"));
        String beats = org.daemoxcp.web.system.ConnectorHeartbeat.TOPIC_PREFIX;
        check("  its heartbeats' topic too, never another's, nor one two connectors of the same prefix share",
                KafkaApi.itsAlone(feeds("a", "p", "h"), List.of(feeds("b", "p.x", "")), beats + "p")
                        && !KafkaApi.itsAlone(feeds("a", "p", "h"), List.of(feeds("b", "p.x", "")), beats + "p.x")
                        && !KafkaApi.itsAlone(feeds("a", "p", "h"), List.of(feeds("b", "p", "")), beats + "p")
                        && !KafkaApi.itsAlone(feeds("a", "", ""), List.of(), beats));
    }

    static ConnectorTopics.Feeds feeds(String name, String prefix, String history) {
        return new ConnectorTopics.Feeds(name, prefix, null, history, java.util.Set.of(), null);
    }

    static void cleanup() throws Exception {
        OUT.println("== The failed connectors cleaned up ==");
        String fa = "kst-fa", fb = "kst-fb", ok = "kst-ok";
        Runnable three = () -> {
            list = connectors(SHOP, fa, fb, ok);
            configs.clear();
            statuses.clear();
            stopped.clear();
            configs.put(SHOP, "{\"topic.prefix\":\"kshop\"}");
            configs.put(fa, "{\"topic.prefix\":\"kfa\",\"schema.history.internal.kafka.topic\":\"schema-changes.kfa\"}");
            configs.put(fb, "{\"topic.prefix\":\"kshop\"}");
            configs.put(ok, "{\"topic.prefix\":\"kok\"}");
            statuses.put(SHOP, RUNNING);
            statuses.put(ok, RUNNING);
            statuses.put(fa, FAILED);
            statuses.put(fb, FAILED);
            connectAsked.clear();
        };
        three.run();
        topics("kfa", "kfa.db.t", "schema-changes.kfa", "kshop", "kshop.db.orders", "kok.db.t");
        Files.deleteIfExists(tools.resolve("deleted"));
        int lines = FakeExchange.audit("KAFKA_FAILED_CLEANUP_STARTED").size();
        FakeExchange started = act("cleanup_failed_connectors");
        JSONObject job = until(json(started).optString("jobId"));
        List<String> deletions = connectAsked.stream().filter(x -> x.matches("DELETE /connectors/[^/]+")).toList();
        check("the failed ones deleted, each with the topics that are its alone (" + asked("deleted") + ", " + deletions + ")",
                "completed".equals(job.optString("status")) && deletions.equals(List.of("DELETE /connectors/" + fa, "DELETE /connectors/" + fb))
                        && new java.util.HashSet<>(asked("deleted")).equals(java.util.Set.of("kfa", "kfa.db.t", "schema-changes.kfa"))
                        && FakeExchange.audit("KAFKA_FAILED_CLEANUP_STARTED").size() == lines + 1 && lastLineIsTheTime(job));
        check("  a failed one's prefix another connector shares: its topics stay (until 06/12/2026 guessed from the name and deleted)",
                !asked("deleted").contains("kshop") && !asked("deleted").contains("kshop.db.orders"));
        check("  their offsets removed too (until 06/12/2026 kept)", connectAsked.contains("DELETE /connectors/" + fa + "/offsets")
                && connectAsked.contains("DELETE /connectors/" + fb + "/offsets"));

        three.run();
        list = connectors(SHOP, fa, fb, ok, "bad name!");
        Files.deleteIfExists(tools.resolve("deleted"));
        job = until(json(act("cleanup_failed_connectors")).optString("jobId"));
        check("the topics cannot be judged: no failed one deleted, each said, the job in error (" + job.optString("errorMessage") + ")",
                "error".equals(job.optString("status")) && tr("server.kafka.job.cleanNotAll", Map.of("n", 2)).equals(job.optString("errorMessage"))
                        && job.optString("consoleLog").contains(tr("server.kafka.topicsOf.oddName"))
                        && connectAsked.stream().noneMatch(x -> x.startsWith("DELETE")) && asked("deleted").isEmpty());

        three.run();
        down = true;
        try {
            job = until(json(act("cleanup_failed_connectors")).optString("jobId"));
        } finally {
            down = false;
        }
        check("Connect not answering: the job in error, said (until 06/12/2026 \"0 found\", done)",
                "error".equals(job.optString("status")) && tr("server.kafka.connect.noAnswer8083").equals(job.optString("errorMessage")));
    }

    static String failedWith(String trace) {
        return new JSONObject().put("connector", new JSONObject().put("state", "RUNNING"))
                .put("tasks", new JSONArray().put(new JSONObject().put("id", 0).put("state", "FAILED").put("trace", trace))).toString();
    }

    static List<String> changesAsked() {
        return connectAsked.stream().filter(x -> !x.startsWith("GET")).toList();
    }

    /** A connector MySQL has left behind started again with a new copy of its tables (22/12/2026). */
    static void newCopy() throws Exception {
        OUT.println("== A new copy, and why a connector failed ==");
        String behind = "kst-behind", lost = "kst-lost";
        Runnable three = () -> {
            list = connectors(SHOP, behind, lost);
            configs.clear();
            statuses.clear();
            stopped.clear();
            for (String n : List.of(SHOP, behind, lost)) configs.put(n, "{\"topic.prefix\":\"" + n + "\"}");
            statuses.put(SHOP, RUNNING);
            statuses.put(behind, failedWith("io.debezium.DebeziumException: The connector is trying to read change stream starting at"
                    + " BinlogOffsetContext{row=secret-value}, but this is no longer available on the server. Reconfigure the connector"));
            statuses.put(lost, failedWith("Caused by: java.io.EOFException: Failed to read next byte from position 1019"));
            connectAsked.clear();
        };
        three.run();
        KafkaConnectors.copyPauseMillis = 1;
        FakeExchange listed = act("list_connectors_with_status");
        Map<String, String> why = new LinkedHashMap<>();
        for (Object o : json(listed).getJSONArray("connectors")) why.put(((JSONObject) o).getString("name"), ((JSONObject) o).optString("failure", "-"));
        check("the list says why each failed: " + why, why.equals(Map.of(SHOP, "-", behind, "binlog", lost, "connection")));
        check("  never its trace, which can carry a row's data", !json(listed).toString().contains("secret-value"));

        connectAsked.clear();
        int lines = FakeExchange.audit("KAFKA_CONNECTOR_COPIED_AGAIN").size();
        FakeExchange done = act("copy_connector_again", "name", behind);
        check("left behind by MySQL: stopped, its offsets removed, started again (" + changesAsked() + ")", done.status == 200
                && json(done).optBoolean("success") && changesAsked().equals(List.of("PUT /connectors/" + behind + "/stop",
                        "DELETE /connectors/" + behind + "/offsets", "PUT /connectors/" + behind + "/resume")));
        check("  one line in the audit log", FakeExchange.audit("KAFKA_CONNECTOR_COPIED_AGAIN").size() == lines + 1);

        for (String n : List.of(SHOP, lost)) {
            three.run();
            check(n + ", which can go on from where it is: 409, nothing asked to Connect",
                    refused(act("copy_connector_again", "name", n), 409, tr("server.kafka.conn.copyNotNeeded")) && changesAsked().isEmpty());
        }

        three.run();
        keepsOffsets = true;
        try {
            check("Connect not removing the offsets: said (500), and the connector started again as it was",
                    refused(act("copy_connector_again", "name", behind), 500, tr("server.kafka.conn.copyNotReady"))
                            && changesAsked().getLast().equals("PUT /connectors/" + behind + "/resume") && !stopped.contains(behind));
        } finally {
            keepsOffsets = false;
        }

        three.run();
        refusesResume.set(2);
        check("Connect busy at the first tries: started at the third", act("copy_connector_again", "name", behind).status == 200 && !stopped.contains(behind));
        three.run();
        refusesResume.set(100);
        check("Connect not starting it: said (500)", refused(act("copy_connector_again", "name", behind), 500, tr("server.kafka.conn.copyNotStarted"))
                && stopped.contains(behind));
        refusesResume.set(0);
        check("  stopped halfway: the page's \"Start\" starts its new copy", act("resume_connector", "name", behind).status == 200 && !stopped.contains(behind));
        stopped.add(behind);
        connectAsked.clear();
        check("one stopped or paused by hand can go on from where it is: 409, nothing asked to Connect",
                refused(act("copy_connector_again", "name", behind), 409, tr("server.kafka.conn.copyNotNeeded")) && changesAsked().isEmpty());
        check("  the refusals leave no line", FakeExchange.audit("KAFKA_CONNECTOR_COPIED_AGAIN").size() == lines + 2);

        three.run();
        topics("kst-lost.db.t", "kst-behind.db.t");
        Files.deleteIfExists(tools.resolve("deleted"));
        JSONObject job = until(json(act("cleanup_failed_connectors")).optString("jobId"));
        check("the clean-up of the failed ones: one that only lost its connection kept with its topics, and said (" + asked("deleted") + ")",
                "completed".equals(job.optString("status")) && asked("deleted").equals(List.of("kst-behind.db.t"))
                        && !connectAsked.contains("DELETE /connectors/" + lost) && connectAsked.contains("DELETE /connectors/" + behind)
                        && job.optString("consoleLog").contains(tr("server.kafka.job.failedKept")));
    }

    static void sources() throws Exception {
        OUT.println("== In the sources ==");
        String s = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/KafkaSnapshots.java"));
        for (String gone : List.of("KafkaApi.sh(", "\"sh\"", "\"-c\"", "| awk", "optString(\"confirm\"", "optString(\"connector\"", "jsonField", "offsetRaw"))
            check("KafkaSnapshots without " + gone, !s.contains(gone));
        String api = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/KafkaApi.java"));
        for (String gone : List.of("executeCommand", "runServiceStep", "static String sh("))
            check("KafkaApi without " + gone + " (no action of its runs a shell)", !api.contains(gone));
        String js = Files.readString(Path.of("src/main/resources/assets/pages/kafka.js"));
        check("the page says a refused scan, deletion, phase and progress with role=alert",
                js.contains("apiCall('orphan_topics', { _silent: true });\n    if (!r.success) { el.innerHTML = '<div class=\"text-danger\" role=\"alert\">'")
                        && js.contains("apiCall('snapshot_phase', { connector: name, _silent: true });\n    if (!r.success) { el.innerHTML = '<span class=\"text-danger small\" role=\"alert\">'")
                        && js.contains("apiCall('snapshot_progress', { _silent: true }); }\n    finally { snapBusy = false; }\n    if (!r.success) { el.innerHTML = '<div class=\"text-danger\" role=\"alert\">'")
                        && js.contains("'<div class=\"alert alert-danger py-2 small\" role=\"alert\">' + escHtml(t('common.error', { message: r.error"));
        // The switch says the interval the page keeps: every language's label, the page's timer (panelRepeat since
        // MAIL-PARITY.md stage 6: the page's own reading, marked so that it is not the administrator's activity).
        java.util.regex.Matcher timer = java.util.regex.Pattern.compile("snapTimer = panelRepeat\\(\\(\\) => snapProgress\\(true\\), ([0-9]+)\\)").matcher(js);
        int seconds = timer.find() ? Integer.parseInt(timer.group(1)) / 1000 : -1;
        for (String lang : List.of("en", "it")) {
            String label = new JSONObject(Files.readString(Path.of("src/main/resources/lang/" + lang + ".json"))).optString("kafka.snap.auto");
            check("the switch's label in " + lang + " (" + label + ") says the page's interval (" + seconds + " s; until 06/12/2026 \"10s\" for 30)",
                    seconds > 0 && label.equals("Auto " + seconds + " s"));
        }
    }
}
