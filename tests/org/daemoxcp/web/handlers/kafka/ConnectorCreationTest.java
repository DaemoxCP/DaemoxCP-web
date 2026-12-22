package org.daemoxcp.web.handlers.kafka;

import com.sun.net.httpserver.HttpServer;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.system.KafkaConnect;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A connector's creation over the stream (ConnectorCreation, /kafka_sse "createConnector" and "createFromPreset") in the
 * pages' shape (PAGES-SHAPE.md section 7), with the real class and, of this run, a Kafka Connect that answers on a port
 * of its own, a topics tool in a folder of its own, the MySQL's answers and the offsets' reader in place of theirs: no
 * MySQL is reached, nothing is created in the VM's Kafka, no MySQL user or password file is made.
 *
 * <p>The form's fields refused, never cleaned, by the presets' rule; a remote MySQL without a password, a list naming
 * another database, a prefix another connector writes under, tables that could not be read: refused before anything
 * is made; a requested table that cannot be captured named; the creation in the audit log with its row and the turn
 * given back; the snapshot followed to the binlog, a deleted connector, a failed one (its cause, never the Java trace),
 * Connect not answering for a while, the longest wait, a stop; in Connect: its validation, a rebalance, its error with
 * the passwords hidden, Connect gone; the include list's names escaped; MySQL's refusals in the page's words. The work
 * part's side of the route: only a POST with a session, read up to the Kafka page's bound and never further, only the
 * two creations.
 *
 * <p>As root on the VM, from an empty folder that holds "database/". Prints ALL GREEN, exit 1 otherwise.
 */
public class ConnectorCreationTest {

    static final PrintStream OUT = System.out;
    static int failures = 0;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static String tr(String key) { return I18n.tr(key); }

    static String tr(String key, Map<String, Object> values) { return I18n.tr(key, values); }

    // Kafka Connect of this run: whether it answers, its connectors and their configurations, a status for every
    // connector (some gone), what its validation and its creation answer, what it was asked.
    static volatile boolean connectDown;
    static volatile String list = "[]";
    static final Map<String, String> configs = new ConcurrentHashMap<>();
    static volatile int statusCode = 200;
    static volatile String status = running();
    // The status not written yet: so many reads of it answer 404 first. Whether Connect has the connector itself.
    static final AtomicInteger statusMissing = new AtomicInteger();
    static volatile int connectorCode = 404;
    static volatile String validation = "{\"error_count\":0,\"configs\":[]}";
    static volatile int postStatus = 201;
    static volatile String postBody = "{}";
    static final List<String> asked = Collections.synchronizedList(new ArrayList<>());
    static final List<String> posted = Collections.synchronizedList(new ArrayList<>());
    // The MySQL's answers, the connector made in Connect, the offsets.
    static volatile String requirementsSay;
    static volatile List<String> tablesSay;
    static final List<Object[]> made = Collections.synchronizedList(new ArrayList<>());
    static volatile String makerSays;
    static final AtomicInteger offsetReads = new AtomicInteger();
    static volatile int snapshotReads;
    static Path tools;

    static String running() {
        return "{\"connector\":{\"state\":\"RUNNING\"},\"tasks\":[{\"state\":\"RUNNING\"}]}";
    }

    static String record(String name, boolean snapshot) {
        return new JSONArray().put(name).put(new JSONObject().put("server", "kstshop")) + "\t"
                + (snapshot ? "{\"snapshot\":\"true\",\"file\":\"binlog.000003\",\"pos\":4}" : "{\"file\":\"binlog.000003\",\"pos\":157}");
    }

    static void fresh() throws IOException {
        connectDown = false;
        list = "[]";
        configs.clear();
        statusCode = 200;
        status = running();
        statusMissing.set(0);
        connectorCode = 404;
        validation = "{\"error_count\":0,\"configs\":[]}";
        postStatus = 201;
        postBody = "{}";
        asked.clear();
        posted.clear();
        requirementsSay = null;
        tablesSay = List.of("orders", "customers");
        made.clear();
        makerSays = null;
        offsetReads.set(0);
        snapshotReads = 0;
        Files.writeString(tools.resolve("topics"), "kstshop.shop.orders\nkstshop.shop.customers\nother.x.y\n");
    }

    static JSONObject remote() {
        return new JSONObject().put("dbHost", "db.example.net").put("dbPort", "3306").put("dbUser", "repl").put("dbPassword", "Remote-Pw-1")
                .put("dbName", "shop").put("sslMode", "verify_identity").put("baseName", "kst-shop").put("topicPrefix", "kstshop")
                .put("description", "Orders");
    }

    record Event(String name, JSONObject data) {}

    record Run(List<Event> events, String text) {
        Event last() { return events.isEmpty() ? new Event("", new JSONObject()) : events.get(events.size() - 1); }

        long count(String name) { return events.stream().filter(e -> e.name().equals(name)).count(); }

        boolean said(String message) {
            return events.stream().anyMatch(e -> e.name().equals("progress") && message.equals(e.data().optString("message")));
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

    static Run create(JSONObject fields, String turnId) throws IOException {
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        ConnectorCreation.create(fields, os, turnId);
        String text = os.toString(StandardCharsets.UTF_8);
        return new Run(events(text), text);
    }

    static Run follow(String name, int expected) throws IOException {
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        String why = ConnectorCreation.followSnapshot(name, expected, "kstshop", "shop", os, System.currentTimeMillis());
        if (why != null) os.write(("event: error_event\ndata: " + new JSONObject().put("error", why) + "\n\n").getBytes(StandardCharsets.UTF_8));
        String text = os.toString(StandardCharsets.UTF_8);
        return new Run(events(text), text);
    }

    /**
     * The machine's time zone in this run: one no server of the bench has (the VM's is Europe/Rome), so a zone written
     * into the connector instead of the machine's own is seen (06/12/2026).
     */
    static final String ZONE = "America/St_Johns";

    public static void main(String[] args) throws Exception {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(ZONE));
        I18n.setCurrent("en");
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        Main.dbManager.ownsKafka = true;
        FakeExchange.auditTable();
        Main.sessionsManager = new WebSessions();
        System.setOut(realOut);

        HttpServer connect = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        connect.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            String sent = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            asked.add(method + " " + path);
            int code = 200;
            String body = "{}";
            if (connectDown) {
                code = 503;
            } else if (method.equals("PUT") && path.endsWith("/config/validate")) {
                body = validation;
            } else if (method.equals("POST") && path.equals("/connectors")) {
                posted.add(sent);
                code = postStatus;
                body = postBody;
            } else if (path.equals("/connectors")) {
                body = list;
            } else if (path.startsWith("/connectors/") && path.endsWith("/config")) {
                String name = path.substring("/connectors/".length(), path.lastIndexOf('/'));
                body = configs.get(name);
                if (body == null) { code = 404; body = "{\"error_code\":404}"; }
            } else if (path.startsWith("/connectors/") && path.endsWith("/status")) {
                code = statusMissing.getAndUpdate(n -> Math.max(0, n - 1)) > 0 ? 404 : statusCode;
                body = code == 404 ? "{\"error_code\":404}" : status;
            } else if (path.startsWith("/connectors/") && method.equals("GET") && path.indexOf('/', "/connectors/".length()) < 0) {
                code = connectorCode;
                body = code == 404 ? "{\"error_code\":404}" : "{}";
            } else if (path.startsWith("/connectors/")) {
                code = 404;
                body = "{\"error_code\":404}";
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        });
        connect.start();
        String realBase = KafkaConnect.base;
        KafkaConnect.base = "http://127.0.0.1:" + connect.getAddress().getPort();

        tools = Files.createTempDirectory("kst-tools");
        Path tool = tools.resolve("kafka-topics.sh");
        Files.writeString(tool, "#!/bin/sh\ncase \"$*\" in\n  *--list*) cat '" + tools + "/topics'; exit 0;;\nesac\nexit 1\n");
        tool.toFile().setExecutable(true);
        KafkaTopics.tool = tool.toString();
        KafkaTopics.running = () -> true;
        ConnectorCreation.firstLookMs = 1;
        ConnectorCreation.longestLookMs = 4;
        ConnectorCreation.maxWaitMs = 20_000;
        ConnectorCreation.requirements = t -> requirementsSay;
        ConnectorCreation.tablesWithKey = t -> tablesSay;
        ConnectorCreation.maker = (name, t, prefix, tables) -> { made.add(new Object[]{name, t, prefix, tables}); return makerSays; };
        KafkaSnapshots.lastOffset = n -> {
            offsetReads.incrementAndGet();
            return record(n, snapshotReads-- > 0);
        };
        try {
            pure();
            refusals();
            creation();
            snapshot();
            inConnect();
            // Last: once in the work part, this process never leaves it (Shell.workPartOnly).
            workPart();
        } finally {
            ConnectorCreation.firstLookMs = 5000;
            ConnectorCreation.longestLookMs = 30000;
            ConnectorCreation.maxWaitMs = 15 * 60 * 1000;
            ConnectorCreation.requirements = t -> ConnectorMysql.checkMysqlRequirements(t.host(), t.port(), t.user(), t.password(), t.database(), t.sslMode());
            ConnectorCreation.tablesWithKey = t -> ConnectorMysql.getTablesWithPrimaryKey(t.host(), t.port(), t.user(), t.password(), t.database(), t.sslMode());
            KafkaSnapshots.lastOffset = KafkaTopics::lastOffsetOf;
            KafkaTopics.tool = KafkaTopics.KAFKA_TOPICS;
            KafkaTopics.running = () -> KafkaApi.checkServiceStatus("kafka");
            KafkaConnect.base = realBase;
            connect.stop(0);
            try (var walk = Files.walk(tools)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void pure() {
        OUT.println("== 1. The lists, the names, the causes ==");
        check("a list's entries as written", ConnectorCreation.entries("").isEmpty()
                && ConnectorCreation.entries("orders,shop.items").equals(List.of("orders", "shop.items")));
        check("entries of another database named, the connector's own and bare tables not",
                ConnectorCreation.otherDatabases(List.of("orders", "shop.items", "crm.users"), List.of("Shop.logs", "crm.x"), "shop")
                        .equals(List.of("crm.users", "Shop.logs", "crm.x")));
        check("the include entry: each name escaped where a pattern reads it otherwise, the dot between them as it is",
                ConnectorCreation.includeEntry("shop", "orders").equals("shop.orders")
                        && ConnectorCreation.includeEntry("shop", "order$items").equals("shop.order\\$items")
                        && ConnectorCreation.includeEntry("my-shop", "a.b").equals("my\\-shop.a\\.b")
                        && ConnectorCreation.includeEntry("shop_1", "Orders_2").equals("shop_1.Orders_2"));
        String dollar = ConnectorCreation.includeEntry("shop", "order$items");
        check("  an escaped entry still captures its table, and only it (ConnectorTopics.captured)",
                ConnectorTopics.captured(List.of(dollar), "shop.order$items") && !ConnectorTopics.captured(List.of(dollar), "shop.orderXitems")
                        && !ConnectorTopics.captured(List.of(dollar), "shop.order"));
        check("  and as Debezium reads it (a pattern over the whole name, case ignored)",
                java.util.regex.Pattern.compile(dollar, java.util.regex.Pattern.CASE_INSENSITIVE).matcher("shop.ORDER$items").matches()
                        && !java.util.regex.Pattern.compile(dollar).matcher("shop.order$itemsX").matches());

        ConnectorCreation.Chosen all = ConnectorCreation.chosen(List.of("orders", "Customers", "logs"), List.of(), List.of());
        check("no list: every table with a key", all.tables().equals(List.of("orders", "Customers", "logs")) && all.missing().isEmpty()
                && all.before() == 3 && all.excluded() == 0);
        ConnectorCreation.Chosen some = ConnectorCreation.chosen(List.of("orders", "Customers", "logs"),
                List.of("shop.ORDERS", "customers", "ghosts", "shop.ghosts"), List.of("shop.Logs"));
        check("a list: the requested ones, case ignored; one missing named once: " + some,
                some.tables().equals(List.of("orders", "Customers")) && some.missing().equals(List.of("ghosts")) && some.before() == 2
                        && some.excluded() == 0);
        ConnectorCreation.Chosen less = ConnectorCreation.chosen(List.of("orders", "Customers", "logs"), List.of(), List.of("shop.LOGS", "nothere"));
        check("excluded ones taken away, one that is not there excluded anyway: " + less,
                less.tables().equals(List.of("orders", "Customers")) && less.before() == 3 && less.excluded() == 1);

        String trace = "org.apache.kafka.connect.errors.ConnectException: An exception occurred in the change event producer.\n"
                + "\tat io.debezium.pipeline.ErrorHandler.setProducerThrowable(ErrorHandler.java:67)\n"
                + "Caused by: io.debezium.DebeziumException: Error reading MySQL variables\n\tat x.y(Z.java:1)\n"
                + "Caused by: java.sql.SQLException: Access denied for user 'repl'@'10.0.0.5' (using password: YES)\n\tat a.b(C.java:2)\n";
        check("a trace's cause: its last \"Caused by\"", ConnectorCreation.reasonOf(trace).equals("java.sql.SQLException: Access denied for user 'repl'@'10.0.0.5' (using password: YES)"));
        check("  without one, its first line; none, nothing", ConnectorCreation.reasonOf("  java.lang.IllegalStateException: no\n\tat a(B.java:1)")
                .equals("java.lang.IllegalStateException: no") && ConnectorCreation.reasonOf("").isEmpty() && ConnectorCreation.reasonOf(null).isEmpty()
                && ConnectorCreation.reasonOf("\n\n").isEmpty());
        check("  at most 300 characters", ConnectorCreation.reasonOf("x".repeat(500)).equals("x".repeat(300) + "..."));

        check("MySQL refusing the user: said with the user", ConnectorMysql.refusal(new SQLException("Access denied", "28000", 1045), "repl", "db", 3306, "shop")
                .equals(tr("server.kafka.mysql.denied", Map.of("user", "repl")))
                && ConnectorMysql.refusal(new SQLException("denied to database", "42000", 1044), "repl", "db", 3306, "shop")
                .equals(tr("server.kafka.mysql.denied", Map.of("user", "repl"))));
        check("  no such database", ConnectorMysql.refusal(new SQLException("Unknown database 'shop'", "42000", 1049), "repl", "db", 3306, "shop")
                .equals(tr("server.kafka.mysql.dbNotFound", Map.of("name", "shop"))));
        check("  TLS failing: said, without its text", ConnectorMysql.refusal(new SQLException("Communications link failure", "08S01", 0,
                new javax.net.ssl.SSLHandshakeException("PKIX path building failed: /etc/ssl/cert.pem")), "repl", "db", 3306, "shop")
                .equals(tr("server.kafka.mysql.ssl")));
        check("  not reached: host and port", ConnectorMysql.refusal(new SQLException("Communications link failure /10.0.0.5", "08S01", 0), "repl", "db", 3306, "shop")
                .equals(tr("server.kafka.mysql.noConnect", Map.of("host", "db", "port", 3306))));
        String other = ConnectorMysql.refusal(new SQLException("Table '/var/db/mysql/x' is read only", "HY000", 1036), "repl", "db", 3306, "shop");
        check("  anything else: its code and state, never its text: " + other,
                other.equals(tr("server.kafka.mysql.error", Map.of("code", 1036, "state", "HY000"))) && !other.contains("/var/db"));
        check("  no state: a dash", ConnectorMysql.refusal(new SQLException("x", null, 2000), "u", "h", 1, "d")
                .equals(tr("server.kafka.mysql.error", Map.of("code", 2000, "state", "-"))));
    }

    static void refusals() throws Exception {
        OUT.println("\n== 2. Refused before anything is made ==");
        fresh();
        connectDown = true;
        Run r = create(remote(), null);
        check("Connect not answering: said", tr("server.kafka.connectDown").equals(r.error()) && made.isEmpty());

        Object[][] fields = {
                {"a description with a line break", "description", "Orders\nx", "server.kafka.badDescription"},
                {"a port that is not one", "dbPort", "33o6", "server.kafka.param.port"},
                {"a port as a number, not as written", "dbPort", 3306, "server.kafka.param.port"},
                {"a base name with a space", "baseName", "kst shop", "server.kafka.preset.badBase"},
                {"a database that is not a name", "dbName", "shop;drop", "server.kafka.param.database"},
                {"a table list with a space", "tableIncludeList", "orders, items", "server.kafka.preset.badTables"},
                {"a host missing", "dbHost", null, "server.kafka.param.host"},
        };
        for (Object[] f : fields) {
            fresh();
            JSONObject in = remote();
            if (f[2] == null) in.remove((String) f[1]); else in.put((String) f[1], f[2]);
            r = create(in, null);
            check(f[0] + ": refused as written, nothing asked of MySQL or made (" + r.error() + ")",
                    tr((String) f[3]).equals(r.error()) && made.isEmpty() && posted.isEmpty());
        }
        fresh();
        r = create(remote().put("dbHost", "localhost").put("dbPassword", "Site-Pw-2"), null);
        check("this machine with a password: refused (its connector logs in with a user of its own)",
                tr("server.kafka.preset.noPasswordHere").equals(r.error()) && made.isEmpty());
        fresh();
        r = create(remote().put("dbPassword", ""), null);
        check("another machine without a password: refused", tr("server.kafka.param.password").equals(r.error()) && made.isEmpty());
        fresh();
        r = create(remote().put("tableIncludeList", "orders,crm.users").put("tableExcludeList", "other.logs"), null);
        check("a list naming another database: refused, the entries named",
                tr("server.kafka.sse.otherDatabase", Map.of("database", "shop", "list", "crm.users, other.logs")).equals(r.error()) && made.isEmpty());

        fresh();
        list = new JSONArray().put("kst-old").toString();
        configs.put("kst-old", new JSONObject().put("topic.prefix", "kstshop").toString());
        r = create(remote(), null);
        check("a prefix another connector writes under: refused, the connector named",
                tr("server.kafka.topicsOf.prefixTaken", Map.of("prefix", "kstshop", "name", "kst-old")).equals(r.error()) && made.isEmpty());
        fresh();
        list = new JSONArray().put("kst-old").toString();
        configs.put("kst-old", new JSONObject().put("topic.prefix", "older").put("schema.history.internal.kafka.topic", "schema-changes.kstshop").toString());
        r = create(remote(), null);
        check("  its schema history under that prefix: the same", tr("server.kafka.topicsOf.prefixTaken", Map.of("prefix", "kstshop", "name", "kst-old"))
                .equals(r.error()) && made.isEmpty());
        fresh();
        list = new JSONArray().put("kst-old").toString();
        r = create(remote(), null);
        check("  a connector whose configuration does not come: refused, not guessed",
                tr("server.kafka.topicsOf.configUnread", Map.of("name", "kst-old")).equals(r.error()) && made.isEmpty());
        fresh();
        list = new JSONArray().put("kst-old").toString();
        configs.put("kst-old", new JSONObject().put("topic.prefix", "older").toString());
        r = create(remote(), null);
        check("  another prefix: goes on", made.size() == 1);

        fresh();
        requirementsSay = "the binlog is off";
        r = create(remote(), null);
        check("the MySQL's requirements not met: said as the look said them", "the binlog is off".equals(r.error()) && made.isEmpty());
        fresh();
        tablesSay = null;
        r = create(remote(), null);
        check("its tables not read: said, not taken for \"no primary key\"", tr("server.kafka.sse.tablesUnread", Map.of("name", "shop")).equals(r.error())
                && made.isEmpty());
        fresh();
        tablesSay = List.of();
        r = create(remote(), null);
        check("no table with a primary key: said", tr("server.kafka.sse.noPk").equals(r.error()) && made.isEmpty());
        fresh();
        r = create(remote().put("tableIncludeList", "ghosts,shop.phantoms"), null);
        check("none of the requested tables has one: said with how many", tr("server.kafka.sse.noneWithPk", Map.of("n", 2)).equals(r.error()) && made.isEmpty());
        fresh();
        r = create(remote().put("tableExcludeList", "orders,customers"), null);
        check("every table excluded: said", tr("server.kafka.sse.noPk").equals(r.error()) && made.isEmpty());
    }

    static void creation() throws Exception {
        OUT.println("\n== 3. Made ==");
        fresh();
        tablesSay = List.of("orders", "customers", "order$items");
        int auditBefore = FakeExchange.audit("KAFKA_CONNECTOR_CREATED").size();
        check("another operation's turn is free", org.daemoxcp.web.system.KafkaOperation.take("kst-turn", "kst") == null);
        Run r = create(remote().put("tableIncludeList", "orders,shop.order$items,ghosts"), "kst-turn");
        Object[] m = made.isEmpty() ? new Object[]{"", null, "", List.of()} : made.get(0);
        String name = (String) m[0];
        ConnectorCreation.Target t = (ConnectorCreation.Target) m[1];
        check("made once, named by its base name and the time: " + name, made.size() == 1 && name.matches("kst-shop-[0-9]{13}"));
        check("  for the MySQL and the tables chosen, with the prefix written",
                t != null && t.host().equals("db.example.net") && t.port() == 3306 && t.user().equals("repl") && t.password().equals("Remote-Pw-1")
                        && t.database().equals("shop") && t.sslMode().equals("verify_identity") && "kstshop".equals(m[2])
                        && List.of("orders", "order$items").equals(m[3]));
        check("  the requested table that cannot be captured named", r.said(tr("server.kafka.sse.foundPk", Map.of("total", 2)) + " "
                + tr("server.kafka.sse.notCapturable", Map.of("n", 1, "list", "ghosts"))));
        List<String> lines = FakeExchange.audit("KAFKA_CONNECTOR_CREATED");
        check("  in the audit log, with its database and its MySQL's host: " + (lines.isEmpty() ? "none" : lines.get(lines.size() - 1)),
                lines.size() == auditBefore + 1 && lines.get(lines.size() - 1).contains("|connector=" + name + " database=shop host=db.example.net|"));
        boolean row = false;
        try (ResultSet rs = Main.dbManager.getKafkaConnectors()) {
            while (rs != null && rs.next())
                if (name.equals(rs.getString("connector_name"))) row = "Orders".equals(rs.getString("description"))
                        && "kstshop".equals(rs.getString("topic_prefix")) && "shop".equals(rs.getString("database_name"));
        }
        check("  its row with its description, prefix and database", row);
        check("  the turn given back once Connect has it", org.daemoxcp.web.system.KafkaOperation.take("kst-next", "kst") == null);
        org.daemoxcp.web.system.KafkaOperation.release("kst-next");
        JSONObject end = r.last().data();
        check("  followed to the binlog: \"complete\" once, last, with its real name: " + r.last(),
                r.last().name().equals("complete") && r.count("complete") == 1 && r.count("error_event") == 0 && end.optBoolean("success")
                        && name.equals(end.optString("connectorName")) && end.optInt("tablesAnalyzed") == 2 && end.optInt("topicsCreated") == 2
                        && !end.has("timeout"));
        Main.dbManager.deleteKafkaConnector(name);

        fresh();
        auditBefore = FakeExchange.audit("KAFKA_CONNECTOR_CREATED").size();
        makerSays = "Kafka Connect refused it";
        r = create(remote(), null);
        check("Connect refusing it: said, not in the audit log, no row", "Kafka Connect refused it".equals(r.error())
                && FakeExchange.audit("KAFKA_CONNECTOR_CREATED").size() == auditBefore && r.count("complete") == 0);

        fresh();
        r = create(remote().put("dbHost", "127.0.0.1").put("dbPassword", "").put("baseName", "").put("topicPrefix", "").put("sslMode", "disabled"), null);
        m = made.isEmpty() ? new Object[]{"", null, "", List.of()} : made.get(0);
        check("this machine, no password, the names left empty: the database's (" + m[0] + ", " + m[2] + ")",
                made.size() == 1 && ((String) m[0]).matches("mysql-shop-connector-[0-9]{13}") && "shop".equals(m[2])
                        && ((ConnectorCreation.Target) m[1]).password().isEmpty());
        Main.dbManager.deleteKafkaConnector((String) m[0]);

        fresh();
        JSONObject preset = remote().put("presetName", "kst preset");
        check("a preset saved", Main.dbManager.saveKafkaPreset(preset));
        r = create(new JSONObject(), null);
        check("no fields at all: refused", tr("server.kafka.param.host").equals(r.error()) && made.isEmpty());
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        ConnectorCreation.createFromPreset("kst preset", os, null);
        r = new Run(events(os.toString(StandardCharsets.UTF_8)), os.toString(StandardCharsets.UTF_8));
        check("from the preset: the same creation, its password from the panel", made.size() == 1 && r.last().name().equals("complete")
                && ((ConnectorCreation.Target) made.get(0)[1]).password().equals("Remote-Pw-1"));
        Main.dbManager.deleteKafkaConnector((String) made.get(0)[0]);
        Main.dbManager.deleteKafkaPreset("kst preset");
        for (Object[] p : new Object[][]{{"kst missing", tr("server.kafka.sse.presetNotFound", Map.of("name", "kst missing"))},
                {"bad\nname", tr("server.kafka.sse.noPreset")}, {5, tr("server.kafka.sse.noPreset")}, {null, tr("server.kafka.sse.noPreset")}}) {
            fresh();
            os = new ByteArrayOutputStream();
            ConnectorCreation.createFromPreset(p[0], os, null);
            r = new Run(events(os.toString(StandardCharsets.UTF_8)), os.toString(StandardCharsets.UTF_8));
            check("  a preset " + String.valueOf(p[0]).replace("\n", "\\n") + ": " + r.error(), p[1].equals(r.error()) && made.isEmpty());
        }

        fresh();
        ConnectorCreation.requirements = t2 -> { throw new IllegalStateException("boom at /usr/local/etc/kafka/auth"); };
        r = create(remote(), null);
        ConnectorCreation.requirements = t2 -> requirementsSay;
        check("anything going wrong: the generic sentence, no exception's text", tr("server.kafka.sse.failed").equals(r.error())
                && !r.text().contains("boom") && !r.text().contains("/usr/local"));
        OutputStream gone = new OutputStream() {
            @Override public void write(int b) throws IOException { throw new IOException("Broken pipe"); }
            @Override public void write(byte[] b, int off, int len) throws IOException { throw new IOException("Broken pipe"); }
        };
        fresh();
        boolean thrown = false;
        try {
            ConnectorCreation.create(remote(), gone, null);
        } catch (IOException e) {
            thrown = true;
        }
        check("the page gone: the creation stops at once, nothing made", thrown && made.isEmpty());
    }

    static void snapshot() throws Exception {
        OUT.println("\n== 4. The snapshot followed ==");
        fresh();
        snapshotReads = 2;
        Run r = follow("kst-shop-1", 2);
        check("snapshot, snapshot, then the binlog: progress, then \"complete\" (" + r.events().size() + " events)",
                r.count("progress") >= 3 && r.last().name().equals("complete") && offsetReads.get() == 3
                        && r.events().stream().filter(e -> e.name().equals("progress")).anyMatch(e -> "snapshot".equals(e.data().optString("phase"))
                        && e.data().optInt("percent") == 95 && e.data().optInt("topicsCreated") == 2));
        fresh();
        statusCode = 404;
        r = follow("kst-shop-1", 2);
        check("the connector deleted meanwhile: said, never \"complete\"", tr("server.kafka.sse.connectorGone", Map.of("name", "kst-shop-1")).equals(r.error())
                && r.count("complete") == 0);
        // Right after its creation, or while Connect's workers share the work out again, Connect answers 404 for the
        // status of a connector it has (measured on the VM on 06/12/2026): looked at again, never "deleted".
        fresh();
        statusMissing.set(2);
        connectorCode = 200;
        r = follow("kst-shop-1", 2);
        check("a status not written yet, the connector there: looked at again, then \"complete\", never \"deleted\"",
                r.count("error_event") == 0 && r.last().name().equals("complete") && statusMissing.get() == 0
                        && asked.stream().filter(a -> a.equals("GET /connectors/kst-shop-1")).count() == 2);
        // Connect busy sharing the work out (409) when asked for the connector: not an answer that it is gone.
        fresh();
        statusMissing.set(2);
        connectorCode = 409;
        r = follow("kst-shop-1", 2);
        check("a status not written yet, Connect busy (409) about the connector: looked at again, never \"deleted\"",
                r.count("error_event") == 0 && r.last().name().equals("complete") && statusMissing.get() == 0);
        fresh();
        String trace = "org.apache.kafka.connect.errors.ConnectException: failed\n\tat io.debezium.X.y(X.java:1)\n"
                + "Caused by: java.sql.SQLException: Access denied for user 'repl'\n\tat com.mysql.Z.q(Z.java:9)\n";
        status = new JSONObject().put("connector", new JSONObject().put("state", "RUNNING"))
                .put("tasks", new JSONArray().put(new JSONObject().put("state", "FAILED").put("trace", trace))).toString();
        r = follow("kst-shop-1", 2);
        check("its task failed: its cause said, never the Java trace: " + r.error(),
                tr("server.kafka.sse.connectorFailed", Map.of("reason", "java.sql.SQLException: Access denied for user 'repl'")).equals(r.error())
                        && !r.text().contains("\\tat ") && !r.text().contains("X.java") && r.count("complete") == 0);
        fresh();
        status = new JSONObject().put("connector", new JSONObject().put("state", "FAILED").put("trace", "")).put("tasks", new JSONArray()).toString();
        r = follow("kst-shop-1", 2);
        check("  failed without a trace: said so", tr("server.kafka.sse.connectorFailedNoReason").equals(r.error()));

        fresh();
        connectDown = true;
        Thread back = new Thread(() -> {
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            connectDown = false;
        });
        back.start();
        r = follow("kst-shop-1", 2);
        back.join();
        check("Connect not answering for a while: looked at again, then \"complete\"", r.last().name().equals("complete") && r.count("error_event") == 0);

        fresh();
        snapshotReads = Integer.MAX_VALUE;
        ConnectorCreation.maxWaitMs = 300;
        r = follow("kst-shop-1", 2);
        ConnectorCreation.maxWaitMs = 20_000;
        JSONObject end = r.last().data();
        check("the snapshot longer than the longest wait: \"complete\" with the timeout and its name, said so",
                r.last().name().equals("complete") && end.optBoolean("timeout") && "kst-shop-1".equals(end.optString("connectorName"))
                        && tr("server.kafka.sse.pollingStopped", Map.of("name", "kst-shop-1")).equals(end.optString("message")));

        fresh();
        snapshotReads = Integer.MAX_VALUE;
        Thread.currentThread().interrupt();
        r = follow("kst-shop-1", 2);
        boolean stillInterrupted = Thread.interrupted();
        check("stopped while it waits: said, the interruption kept", tr("server.kafka.sse.stopped", Map.of("name", "kst-shop-1")).equals(r.error())
                && stillInterrupted);
    }

    static void inConnect() throws Exception {
        OUT.println("\n== 5. In Connect ==");
        // Another machine's MySQL with no password: nothing written in Kafka's authentication folder, no MySQL user made.
        String name = "kst-shop-" + System.currentTimeMillis();
        fresh();
        String why = ConnectorCreation.inConnect(name, "db.example.net", 3306, "repl", "", "shop", "kstshop", "verify_identity",
                List.of("orders", "order$items"));
        JSONObject sent = posted.isEmpty() ? new JSONObject() : new JSONObject(posted.get(0));
        JSONObject c = sent.optJSONObject("config") == null ? new JSONObject() : sent.optJSONObject("config");
        check("made: validated by Connect first, then created (" + asked + ")", why == null && posted.size() == 1 && name.equals(sent.optString("name"))
                && asked.indexOf("PUT /connector-plugins/io.debezium.connector.mysql.MySqlConnector/config/validate") >= 0
                && asked.indexOf("PUT /connector-plugins/io.debezium.connector.mysql.MySqlConnector/config/validate") < asked.indexOf("POST /connectors"));
        check("  its tables as Debezium reads them, the names escaped: " + c.optString("table.include.list"),
                "shop.orders,shop.order\\$items".equals(c.optString("table.include.list")) && "shop".equals(c.optString("database.include.list")));
        check("  its prefix, its own schema history, the server's time zone, the mode chosen, no keystore for another machine",
                "kstshop".equals(c.optString("topic.prefix")) && "schema-changes.kstshop".equals(c.optString("schema.history.internal.kafka.topic"))
                        && ZONE.equals(c.optString("database.connectionTimeZone")) && "verify_identity".equals(c.optString("database.ssl.mode"))
                        && !c.has("database.ssl.keystore") && !c.has("database.ssl.truststore") && "db.example.net".equals(c.optString("database.hostname")));
        int id = Integer.parseInt(c.optString("database.server.id", "0"));
        check("  a server id of its own", id >= 50000 && id < 100000);

        fresh();
        validation = new JSONObject().put("error_count", 1).put("configs", new JSONArray().put(new JSONObject().put("value",
                new JSONObject().put("name", "database.hostname").put("errors", new JSONArray().put("Unable to connect"))))).toString();
        why = ConnectorCreation.inConnect(name, "db.example.net", 3306, "repl", "", "shop", "kstshop", "verify_identity", List.of("orders"));
        check("Connect's validation refusing it: said, never posted", tr("server.kafka.sse.invalidConfig", Map.of("list", "database.hostname: Unable to connect"))
                .equals(why) && posted.isEmpty());
        fresh();
        postStatus = 409;
        why = ConnectorCreation.inConnect(name, "db.example.net", 3306, "repl", "", "shop", "kstshop", "verify_identity", List.of("orders"));
        check("409 (a rebalance): said as one", tr("server.kafka.sse.conflict").equals(why));
        fresh();
        postStatus = 500;
        postBody = "{\"error_code\":500,\"message\":\"bad\",\"database.password\":\"Remote-Pw-1\"}";
        why = ConnectorCreation.inConnect(name, "db.example.net", 3306, "repl", "", "shop", "kstshop", "verify_identity", List.of("orders"));
        check("another error: its code and its answer, the passwords hidden: " + why, why != null && why.startsWith(tr("server.kafka.sse.createError",
                Map.of("code", 500, "body", "")).trim()) && why.contains("<hidden>") && !why.contains("Remote-Pw-1"));
        String base = KafkaConnect.base;
        int closed;
        try (ServerSocket s = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) { closed = s.getLocalPort(); }
        KafkaConnect.base = "http://127.0.0.1:" + closed;
        why = ConnectorCreation.inConnect(name, "db.example.net", 3306, "repl", "", "shop", "kstshop", "verify_identity", List.of("orders"));
        KafkaConnect.base = base;
        check("Connect gone: its port said", tr("server.kafka.connect.portDown").equals(why));
    }

    /** A request to /kafka_sse as root forwards it to the work part: a POST, the session's cookie, the body as given. */
    static Run inWorkPart(String method, String body, boolean cookie) throws Exception {
        FakeExchange ex = new FakeExchange(method, "/kafka_sse", body);
        if (cookie) ex.withCookie();
        lastExchange = ex = FakeExchange.run(new KafkaEventStream(), ex);
        return new Run(events(ex.text()), ex.text());
    }

    /** The exchange of the last inWorkPart: what of its body is left unread. */
    static FakeExchange lastExchange;

    /** A body of exactly {@code size} bytes: the fields given, then a padding field. */
    static String sized(JSONObject fields, int size) {
        String head = fields.toString();
        return head.substring(0, head.length() - 1) + ",\"pad\":\"" + "x".repeat(size - head.length() - 9) + "\"}";
    }

    static void workPart() throws Exception {
        OUT.println("\n== 6. The work part's side ==");
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        String prefix;
        try (ResultSet rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        FakeExchange.cookie = prefix + "=" + sid;
        org.daemoxcp.web.util.Shell.workPartOnly();
        String forbidden = tr("server.access.forbidden");
        JSONObject badPort = remote().put("dbPort", "33o6").put("action", "createConnector");
        String port = tr("server.kafka.param.port");

        fresh();
        Run r = inWorkPart("POST", badPort.toString(), true);
        check("a creation as root forwards it: the creation's own answer (" + r.error() + ")", port.equals(r.error()) && made.isEmpty());
        fresh();
        r = inWorkPart("POST", new JSONObject().put("action", "createFromPreset").put("preset", "kst missing").toString(), true);
        check("  from a preset: the preset's own answer (" + r.error() + ")",
                tr("server.kafka.sse.presetNotFound", Map.of("name", "kst missing")).equals(r.error()) && made.isEmpty());
        Object[][] refused = {
                {"a GET", "GET", badPort.toString(), true},
                {"no session", "POST", badPort.toString(), false},
                {"a body that is not JSON", "POST", "action=createConnector", true},
                {"the full reset (root's own)", "POST", new JSONObject().put("action", "fullCleanup").toString(), true},
                {"no action", "POST", remote().toString(), true},
                {"a body one byte over the Kafka page's bound", "POST", sized(badPort, 2 * 1024 * 1024 + 1), true},
        };
        for (Object[] c : refused) {
            fresh();
            r = inWorkPart((String) c[1], (String) c[2], (Boolean) c[3]);
            check(c[0] + ": refused, nothing else said or done (" + r.error() + ")",
                    forbidden.equals(r.error()) && r.events().size() == 1 && made.isEmpty() && asked.isEmpty());
        }
        fresh();
        r = inWorkPart("POST", sized(badPort, 2 * 1024 * 1024 + 4096), true);
        int left = lastExchange.getRequestBody().available();
        check("a body 4 KiB over the bound: refused, read no further than the bound and one byte (" + left + " bytes left)",
                forbidden.equals(r.error()) && made.isEmpty() && left == 4095);
        fresh();
        r = inWorkPart("POST", sized(badPort, 2 * 1024 * 1024), true);
        check("a body of exactly the bound: read, the creation's own answer (" + r.error() + ")", port.equals(r.error()));
    }
}
