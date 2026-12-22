package org.daemoxcp.web.handlers.kafka;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * The Kafka page's API (/kafka_api) in the pages' shape (PAGES-SHAPE.md section 7), with the real handler and the VM's
 * real Kafka and Connect: the frame (another Host, no session, another method, the token only in the header, the body
 * bounded, an action that is not one), a change while another holds Kafka's turn, an action that fails; the topics
 * (listed, created, deleted with their audit lines, every refusal with its status and nothing done); the connectors'
 * refusals (a name that is not one, one Connect does not have, Connect down); a job's failure said by its kind; and the
 * actions no page asked for, gone. Until 06/12/2026 every refusal was 200, a creation that failed said nothing, the
 * actions changed Kafka without a line in the audit log, and a job's failure put the exception's words on the page.
 *
 * <p>As root on the VM, Kafka and Connect running; the topics it makes start with "kat-" and are deleted at the end.
 * Prints ALL GREEN, exit 1 otherwise.
 */
public class KafkaApiTest {

    static final PrintStream OUT = System.out;
    static int failures = 0;
    static String csrf;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static FakeExchange api(String body, String token) throws Exception {
        FakeExchange ex = new FakeExchange("POST", "/kafka_api", body).withCookie();
        if (token != null) ex.withToken(token);
        return FakeExchange.run(new KafkaApi(), ex);
    }

    static FakeExchange api(JSONObject body) throws Exception {
        return api(body.toString(), csrf);
    }

    static FakeExchange act(String action, Object... kv) throws Exception {
        JSONObject b = new JSONObject().put("action", action);
        for (int i = 0; i < kv.length; i += 2) b.put((String) kv[i], kv[i + 1]);
        return api(b);
    }

    static JSONObject json(FakeExchange ex) {
        try { return ex.json(); } catch (Exception e) { return new JSONObject(); }
    }

    /** The answer's headers: JSON with its charset, never kept. */
    static boolean clean(FakeExchange ex) {
        String type = ex.responseHeaders.getFirst("Content-Type");
        return type != null && type.equalsIgnoreCase("application/json; charset=utf-8")
                && "no-store".equals(ex.responseHeaders.getFirst("Cache-Control"));
    }

    /** A refusal in the pages' shape: the status, {"success": false, "error": text} and nothing else. */
    static boolean refused(FakeExchange ex, int status, String text) {
        JSONObject j = json(ex);
        return ex.status == status && clean(ex) && j.length() == 2 && !j.optBoolean("success", true) && text.equals(j.optString("error"));
    }

    /** What came back, for a check's line: the status and the body's first words. */
    static String said(FakeExchange ex) {
        String t = ex.text();
        return ex.status + " " + (t.length() > 160 ? t.substring(0, 160) + "..." : t);
    }

    static String tr(String key) { return I18n.tr(key); }

    static String tr(String key, Map<String, Object> values) { return I18n.tr(key, values); }

    static List<String> topics() {
        List<String> t = KafkaTopics.names();
        return t == null ? List.of() : t;
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        FakeExchange.auditTable();
        connectPassword();
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "Admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        FakeExchange.cookie = prefix + "=" + sid;
        csrf = Main.sessionsManager.getCsrfToken(sid);
        check("Kafka and Connect answer on this machine (the test needs them)",
                KafkaApi.checkServiceStatus("kafka") && KafkaApi.checkServiceStatus("connect"));
        String mine = "kat-" + Long.toString(System.nanoTime(), 36);
        try {
            frame();
            topicsSection(mine);
            connectors();
            presets();
            jobs();
            sources();
        } finally {
            KafkaTopics.running = () -> KafkaApi.checkServiceStatus("kafka");
            KafkaConnectors.connectRunning = () -> KafkaApi.checkServiceStatus("connect");
            for (String t : topics()) if (t.startsWith("kat-")) KafkaTopics.deleteOne(t);
            // A fault that let Kafka's own names be made leaves them: removed here by the tool itself (the panel never
            // deletes those), so that a test round leaves Kafka as it found it.
            for (String t : List.of("__kat", "connect-kat")) {
                if (!topics().contains(t)) continue;
                List<String> cmd = new java.util.ArrayList<>(List.of(KafkaTopics.KAFKA_TOPICS));
                cmd.addAll(org.daemoxcp.web.system.KafkaAuth.cliArgList());
                cmd.addAll(List.of("--delete", "--topic", t));
                org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(30), cmd.toArray(new String[0]));
            }
        }
        workPart();
        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    /**
     * The panel's password for Connect's REST API, read from the panel's secrets and written alone into this run's own
     * secrets folder: the panel's file is only read, never written, and the test's other secrets (the key that
     * encrypts a preset's password) are made in that folder.
     */
    static void connectPassword() throws Exception {
        java.util.Properties real = new java.util.Properties();
        try (var in = Files.newInputStream(Path.of("/home/panel/config/panel-secrets.properties"))) { real.load(in); }
        Path dir = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "kat-secrets",
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        java.util.Properties mine = new java.util.Properties();
        mine.setProperty("kafka_rest_password", real.getProperty("kafka_rest_password", ""));
        Path file = dir.resolve("panel-secrets.properties");
        try (var out = Files.newOutputStream(file)) { mine.store(out, null); }
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        org.daemoxcp.web.security.TestHooks.secretsIn(dir);
    }

    static void frame() throws Exception {
        OUT.println("== The frame ==");
        FakeExchange host = new FakeExchange("POST", "/kafka_api", "{\"action\":\"status\"}").withCookie().withToken(csrf);
        host.requestHeaders.set("Host", "evil.example.net");
        FakeExchange.run(new KafkaApi(), host);
        check("another Host: closed with no answer", host.closed && host.status == -1);
        FakeExchange none = FakeExchange.run(new KafkaApi(), new FakeExchange("POST", "/kafka_api", "{\"action\":\"list_topics\"}").withToken(csrf));
        check("no session: 401 in the shape (until 06/12/2026 in English)", refused(none, 401, tr("server.common.unauthorized")));
        FakeExchange get = FakeExchange.run(new KafkaApi(), new FakeExchange("GET", "/kafka_api", null).withCookie());
        check("GET: 405 with Allow: POST, in the panel's language (until 06/12/2026 in English, no Allow)",
                refused(get, 405, tr("server.common.methodNotAllowed")) && "POST".equals(get.responseHeaders.getFirst("Allow")));
        String create = new JSONObject().put("action", "create_topic").put("topic", "kat-frame").toString();
        check("no token: 403, nothing made", refused(api(create, null), 403, tr("server.common.invalidToken")) && !topics().contains("kat-frame"));
        check("the token in the body: 403, nothing made", refused(api(new JSONObject(create).put("csrf_token", csrf).toString(), null), 403,
                tr("server.common.invalidToken")) && !topics().contains("kat-frame"));
        check("a body over 2 MiB: 413, never read further, nothing made (the bound written here, never read from the class)",
                refused(api(new JSONObject(create).put("pad", "x".repeat(2 * 1024 * 1024)).toString(), csrf), 413, tr("server.common.tooLarge"))
                        && !topics().contains("kat-frame"));
        check("a body that is not JSON: 400", refused(api("action=create_topic", csrf), 400, tr("server.common.badRequest")));
        for (Object a : new Object[] { null, "", "nonsense", "CREATE_TOPIC", "create_topic ", 7, "describe_topic", "list_connectors",
                "full_cleanup", "get_mysql_databases", "kafka_job_list", "kafka_job_clear" }) {
            JSONObject b = new JSONObject().put("topic", "kat-frame");
            if (a != null) b.put("action", a);
            check("action " + (a == null ? "missing" : "\"" + a + "\"") + ": 400 (until 06/12/2026 200; the last six no page asked for, gone)",
                    refused(api(b), 400, tr("server.common.unknownRequest")));
        }

        String holder = "kat-test-" + System.nanoTime();
        check("Kafka's turn taken by another change", org.daemoxcp.web.system.KafkaOperation.take(holder, "a test's change") == null);
        try {
            FakeExchange busy = act("create_topic", "topic", "kat-frame");
            check("a change while another holds the turn: 409 with what holds it (until 06/12/2026 200), nothing made ("
                    + json(busy).optString("error") + ")", busy.status == 409 && clean(busy) && !json(busy).optBoolean("success", true)
                    && json(busy).optString("error").contains("a test's change") && !topics().contains("kat-frame"));
            check("  a reading goes on meanwhile", act("list_topics").status == 200);
        } finally {
            org.daemoxcp.web.system.KafkaOperation.release(holder);
        }
        KafkaTopics.running = () -> { throw new IllegalStateException("/var/db/kafka/secret-path"); };
        FakeExchange broken = act("create_topic", "topic", "kat-frame");
        check("an action that fails: 500 \"" + tr("server.kafka.unavailable") + "\", never the exception's words (until 06/12/2026 200)",
                refused(broken, 500, tr("server.kafka.unavailable")) && !broken.text().contains("secret-path"));
        KafkaTopics.running = () -> KafkaApi.checkServiceStatus("kafka");
        check("  and the turn it took is given back", org.daemoxcp.web.system.KafkaOperation.holder() == null);
    }

    static void topicsSection(String mine) throws Exception {
        OUT.println("== Topics ==");
        FakeExchange list = act("list_topics");
        check("the list: 200, Kafka's own topics (__*) left out", list.status == 200 && clean(list) && json(list).optBoolean("success")
                && json(list).optJSONArray("topics") != null && !json(list).getJSONArray("topics").toList().stream().anyMatch(t -> String.valueOf(t).startsWith("__")));
        int auditBefore = FakeExchange.audit("KAFKA_TOPIC_CREATED").size();
        Object[] bad = { "", "-kat", "kat x", "kat/x", "katè", "x".repeat(250), " kat-a", "kat-a ", 7, true, JSONObject.NULL };
        for (Object b : bad) {
            String said = b instanceof String t ? (t.length() > 20 ? t.substring(0, 6) + "...(" + t.length() + ")" : "\"" + t + "\"") : String.valueOf(b);
            check("create " + said + ": 400, never trimmed or cleaned (rule r4)", refused(act("create_topic", "topic", b), 400, tr("server.kafka.badTopic")));
        }
        check("create with no topic: 400", refused(act("create_topic"), 400, tr("server.kafka.badTopic")));
        check("create __kat or connect-kat (Kafka's and Connect's own, which the page neither lists nor deletes): 403, nothing made",
                refused(act("create_topic", "topic", "__kat"), 403, tr("server.kafka.topic.systemCreate"))
                        && refused(act("create_topic", "topic", "connect-kat"), 403, tr("server.kafka.topic.systemCreate"))
                        && !topics().contains("__kat") && !topics().contains("connect-kat"));
        check("  no line for the refusals", FakeExchange.audit("KAFKA_TOPIC_CREATED").size() == auditBefore);

        FakeExchange made = act("create_topic", "topic", mine);
        List<String> created = FakeExchange.audit("KAFKA_TOPIC_CREATED");
        check("create " + mine + ": 200, the topic there, one line with who, what and from where (rule r22): " + created,
                made.status == 200 && clean(made) && json(made).optBoolean("success") && topics().contains(mine)
                        && created.size() == auditBefore + 1 && created.get(created.size() - 1).equals("Admin|topic=" + mine + "|" + FakeExchange.IP));
        check("  in the list", json(act("list_topics")).getJSONArray("topics").toList().contains(mine));
        check("create it again: 409, no second line (until 06/12/2026 a failure without a word)",
                refused(act("create_topic", "topic", mine), 409, tr("server.kafka.topic.exists", Map.of("name", mine)))
                        && FakeExchange.audit("KAFKA_TOPIC_CREATED").size() == auditBefore + 1);

        int deletedBefore = FakeExchange.audit("KAFKA_TOPIC_DELETED").size();
        check("delete __consumer_offsets and connect-offsets: 403, still there",
                refused(act("delete_topic", "topic", "__consumer_offsets"), 403, tr("server.kafka.topic.system"))
                        && refused(act("delete_topic", "topic", "connect-offsets"), 403, tr("server.kafka.topic.system"))
                        && topics().contains("__consumer_offsets"));
        check("delete a name that is not one: 400", refused(act("delete_topic", "topic", mine + " "), 400, tr("server.kafka.badTopic"))
                && topics().contains(mine));
        // "At once" against one list's time measured here: each run of Kafka's tool is a JVM, 6 to 10 s on the loaded VM
        // (12/12/2026; the bound was 5 s). Three tries would be a list, three deletions and 4 s of waiting.
        long l0 = System.nanoTime();
        topics();
        long listMs = (System.nanoTime() - l0) / 1_000_000;
        long t0 = System.nanoTime();
        FakeExchange missing = act("delete_topic", "topic", mine + "-none");
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check("delete one that is not there: 404 at once, about one list's time (until 06/12/2026 three tries and 6 s; " + ms
                + " ms, a list " + listMs + " ms)",
                refused(missing, 404, tr("server.kafka.topic.notFound", Map.of("name", mine + "-none"))) && ms < 2 * listMs + 3000);
        FakeExchange gone = act("delete_topic", "topic", mine);
        List<String> deleted = FakeExchange.audit("KAFKA_TOPIC_DELETED");
        check("delete " + mine + ": 200, gone, its line: " + deleted.subList(deletedBefore, deleted.size()), gone.status == 200
                && json(gone).optBoolean("success") && !topics().contains(mine) && deleted.size() == deletedBefore + 1
                && deleted.get(deleted.size() - 1).equals("Admin|topic=" + mine + "|" + FakeExchange.IP));

        KafkaTopics.running = () -> false;
        try {
            String down = tr("server.kafka.notRunning");
            check("Kafka not running: the list, a creation and a deletion 503 (until 06/12/2026 the list said \"no topics\"), nothing made",
                    refused(act("list_topics"), 503, down) && refused(act("create_topic", "topic", mine), 503, down)
                            && refused(act("delete_topic", "topic", mine), 503, down) && !topics().contains(mine));
        } finally {
            KafkaTopics.running = () -> KafkaApi.checkServiceStatus("kafka");
        }

        KafkaTopics.tool = "/usr/bin/false";
        try {
            String failed = tr("server.kafka.topic.listFailed");
            check("Kafka's tool failing: the list, a creation and a deletion 500 (until 06/12/2026 the list said \"no topics\")",
                    refused(act("list_topics"), 500, failed) && refused(act("create_topic", "topic", mine), 500, failed)
                            && refused(act("delete_topic", "topic", mine), 500, failed));
        } finally {
            KafkaTopics.tool = KafkaTopics.KAFKA_TOPICS;
        }
        // A tool that lists one topic, kat-only, and refuses every change: the change's own failure said, no line.
        Path fake = Files.createTempFile("kat-topics", ".sh");
        Files.writeString(fake, "#!/bin/sh\ncase \"$*\" in *--list*) echo kat-only; exit 0;; *) exit 1;; esac\n");
        fake.toFile().setExecutable(true);
        int createdLines = FakeExchange.audit("KAFKA_TOPIC_CREATED").size(), deletedLines = FakeExchange.audit("KAFKA_TOPIC_DELETED").size();
        KafkaTopics.tool = fake.toString();
        try {
            check("a creation Kafka refuses: 500, no line (until 06/12/2026 a failure without a word)",
                    refused(act("create_topic", "topic", mine), 500, tr("server.kafka.topic.createFailed"))
                            && FakeExchange.audit("KAFKA_TOPIC_CREATED").size() == createdLines);
            check("a deletion Kafka refuses three times: 500, no line",
                    refused(act("delete_topic", "topic", "kat-only"), 500, tr("server.kafka.topic.deleteFailed"))
                            && FakeExchange.audit("KAFKA_TOPIC_DELETED").size() == deletedLines);
        } finally {
            KafkaTopics.tool = KafkaTopics.KAFKA_TOPICS;
            Files.deleteIfExists(fake);
        }
        // Kafka's tool is a JVM of its own: on a small server under load its start alone took over 10 s (12/12/2026, the
        // 4 GB VM during the closing round), and the list answered 500 with Kafka well. One that lists in 12 s and
        // creates or deletes in 17 s (until then 10 s for a list, 15 s for a change) does all three; one that never
        // answers is still refused, not waited for.
        Path slow = Files.createTempFile("kat-topics", ".sh");
        Files.writeString(slow, "#!/bin/sh\ncase \"$*\" in *--list*) sleep 12; echo kat-slow; exit 0;; *--create*|*--delete*) sleep 17; exit 0;; esac\nexit 1\n");
        slow.toFile().setExecutable(true);
        Path never = Files.createTempFile("kat-topics", ".sh");
        Files.writeString(never, "#!/bin/sh\nexec sleep 60\n");
        never.toFile().setExecutable(true);
        try {
            KafkaTopics.tool = slow.toString();
            long slowStart = System.currentTimeMillis();
            FakeExchange late = act("list_topics");
            long tookLate = System.currentTimeMillis() - slowStart;
            check("a tool that lists in 12 s: listed, 200 (" + said(late) + ", " + tookLate + " ms)", late.status == 200
                    && json(late).optJSONArray("topics") != null && json(late).getJSONArray("topics").toList().equals(List.of("kat-slow")));
            FakeExchange slowMade = act("create_topic", "topic", "kat-slow-new");
            check("  a creation through it, 17 s: 200 (" + said(slowMade) + ")", slowMade.status == 200 && json(slowMade).optBoolean("success"));
            FakeExchange slowGone = act("delete_topic", "topic", "kat-slow");
            check("  a deletion through it, 17 s: 200 (" + said(slowGone) + ")", slowGone.status == 200 && json(slowGone).optBoolean("success"));
            KafkaTopics.tool = never.toString();
            long silentStart = System.currentTimeMillis();
            FakeExchange silent = act("list_topics");
            long tookSilent = System.currentTimeMillis() - silentStart;
            check("a tool that never answers: 500 within 40 s, not waited for (" + tookSilent + " ms)",
                    refused(silent, 500, tr("server.kafka.topic.listFailed")) && tookSilent < 40000);
        } finally {
            KafkaTopics.tool = KafkaTopics.KAFKA_TOPICS;
            Files.deleteIfExists(slow);
            Files.deleteIfExists(never);
        }
        check("  nothing made", !topics().contains(mine));
    }

    static void connectors() throws Exception {
        OUT.println("== Connectors ==");
        FakeExchange list = act("list_connectors_with_status");
        check("the list with each state: 200", list.status == 200 && clean(list) && json(list).optJSONArray("connectors") != null);
        String nope = "kat-none-" + Long.toString(System.nanoTime(), 36);
        for (String a : new String[] { "pause_connector", "resume_connector", "restart_connector", "copy_connector_again", "delete_connector", "connector_status" }) {
            check(a + " of a name that is not one (\"a b\", \"x;y\", a number, none): 400",
                    refused(act(a, "name", "a b"), 400, tr("server.kafka.badConnector")) && refused(act(a, "name", "x;y"), 400, tr("server.kafka.badConnector"))
                            && refused(act(a, "name", 7), 400, tr("server.kafka.badConnector")) && refused(act(a), 400, tr("server.kafka.badConnector")));
            FakeExchange missing = act(a, "name", nope);
            check(a + " of one Connect does not have: 404 (until 06/12/2026 200; " + said(missing) + ")",
                    refused(missing, 404, tr("server.kafka.conn.notFound", Map.of("name", nope))));
        }
        check("delete with deleteTopics that is not true or false: 400, before anything",
                refused(act("delete_connector", "name", nope, "deleteTopics", "yes"), 400, tr("server.common.badData")));
        check("the description of a name that is not one, or a description that is not one: 400",
                refused(act("update_connector_description", "name", "a b", "description", "x"), 400, tr("server.kafka.badConnector"))
                        && refused(act("update_connector_description", "name", nope, "description", " spaced"), 400, tr("server.kafka.badDescription"))
                        && refused(act("update_connector_description", "name", nope, "description", 7), 400, tr("server.kafka.badDescription")));
        check("  of a connector the panel has no row of: 404",
                refused(act("update_connector_description", "name", nope, "description", "Shop orders"), 404, tr("server.kafka.conn.notFound", Map.of("name", nope))));
        KafkaConnectors.connectRunning = () -> false;
        try {
            String down = tr("server.kafka.connectNotRunning");
            check("Connect down: the list, a pause, a deletion 503 (until 06/12/2026 the list said \"no connectors\")",
                    refused(act("list_connectors_with_status"), 503, down) && refused(act("pause_connector", "name", nope), 503, down)
                            && refused(act("delete_connector", "name", nope), 503, down));
        } finally {
            KafkaConnectors.connectRunning = () -> KafkaApi.checkServiceStatus("connect");
        }
        String realBase = org.daemoxcp.web.system.KafkaConnect.base;
        org.daemoxcp.web.system.KafkaConnect.base = "http://127.0.0.1:9";
        try {
            String mute = tr("server.kafka.conn.listFailed");
            check("Connect up but mute (it does not say which connectors it has): the list and a pause 500, never an empty list"
                    + " (until 06/12/2026 the list said \"no connectors\")", refused(act("list_connectors_with_status"), 500, mute)
                    && refused(act("pause_connector", "name", nope), 500, mute));
        } finally {
            org.daemoxcp.web.system.KafkaConnect.base = realBase;
        }
        check("no line for any refusal", FakeExchange.audit("KAFKA_CONNECTOR_PAUSED").isEmpty() && FakeExchange.audit("KAFKA_CONNECTOR_DELETED").isEmpty()
                && FakeExchange.audit("KAFKA_CONNECTOR_RESTARTED").isEmpty() && FakeExchange.audit("KAFKA_CONNECTOR_COPIED_AGAIN").isEmpty() && FakeExchange.audit("KAFKA_CONNECTOR_DESCRIPTION_CHANGED").isEmpty());
        // MySQL's address, from this run's own configuration (a database of its own, in its folder): each case written.
        String[] kept = new String[2];
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); kept[0] = rs.getString("mysql_public_host"); kept[1] = rs.getString("panel_ip"); }
        try {
            hosts("", "");
            check("MySQL's address with none configured: 404 with a text (until 06/12/2026 200 with an empty address)",
                    refused(act("get_mysql_host"), 404, tr("server.kafka.noMysqlHost")));
            hosts(null, null);
            check("  none written at all: 404", refused(act("get_mysql_host"), 404, tr("server.kafka.noMysqlHost")));
            // The panel's address is also the Host its requests must carry (HostCheck): the one these requests carry.
            hosts("", "127.0.0.1");
            FakeExchange panel = act("get_mysql_host");
            check("  only the panel's address: 200 with it (" + said(panel) + ")", panel.status == 200 && "127.0.0.1".equals(json(panel).optString("host")));
            hosts("db.example.net", "127.0.0.1");
            FakeExchange pub = act("get_mysql_host");
            check("  the MySQL page's public host: 200 with it, before the panel's (" + said(pub) + ")",
                    pub.status == 200 && "db.example.net".equals(json(pub).optString("host")));
        } finally {
            hosts(kept[0], kept[1]);
        }
    }

    /** This run's configuration: MySQL's public host and the panel's address. */
    static void hosts(String mysqlPublicHost, String panelIp) throws Exception {
        try (java.sql.PreparedStatement p = Main.dbManager.get_connection().prepareStatement(
                "UPDATE config SET mysql_public_host = ?, panel_ip = ? WHERE id = 1")) {
            p.setString(1, mysqlPublicHost);
            p.setString(2, panelIp);
            p.executeUpdate();
        }
    }

    /** One statement on this run's own database (its folder's): a trigger, a row as an earlier version wrote it. */
    static void sql(String statement) throws Exception {
        try (java.sql.Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate(statement);
        }
    }

    /** A good preset for another machine, every field as the form sends it. */
    static JSONObject preset(String name) {
        return new JSONObject().put("presetName", name).put("description", "The shop").put("baseName", "").put("dbHost", "db.example.net")
                .put("dbPort", "3306").put("dbUser", "repl").put("dbPassword", "Remote-Pw-1").put("dbName", "db_shop").put("topicPrefix", "")
                .put("sslMode", "verify_identity").put("tableIncludeList", "orders,db_shop.items").put("tableExcludeList", "");
    }

    static FakeExchange save(JSONObject p) throws Exception {
        return api(new JSONObject(p.toString()).put("action", "save_preset"));
    }

    static String line(String name) {
        return "Admin|preset=" + name + "|" + FakeExchange.IP;
    }

    /**
     * The bounds of the presets, written here and never read from the class: a fault that raises one there would raise
     * the test's own count with it.
     */
    static final int MOST_PRESETS = 200, MOST_IMPORTED = 200;

    static void presets() throws Exception {
        OUT.println("== Presets ==");
        Main.dbManager.ownsKafka = true;
        try {
            presetsOwned();
        } finally {
            for (String n : Main.dbManager.kafkaPresetNames()) if (n.startsWith("kat")) Main.dbManager.deleteKafkaPreset(n);
            Main.dbManager.ownsKafka = false;
        }
    }

    static void presetsOwned() throws Exception {
        FakeExchange list = act("list_presets");
        check("the list: 200, none yet", list.status == 200 && clean(list) && json(list).getJSONArray("presets").isEmpty());
        FakeExchange saved = save(preset("kat shop"));
        JSONObject stored = Main.dbManager.getKafkaPreset("kat shop");
        check("a preset for another machine, every field as written: 200, kept as it is, a line with who, what and from where",
                saved.status == 200 && json(saved).optBoolean("success") && stored != null && "db.example.net".equals(stored.optString("dbHost"))
                        && "3306".equals(stored.optString("dbPort")) && "Remote-Pw-1".equals(stored.optString("dbPassword"))
                        && "orders,db_shop.items".equals(stored.optString("tableIncludeList")) && "The shop".equals(stored.optString("description"))
                        && FakeExchange.audit("KAFKA_PRESET_SAVED").equals(List.of(line("kat shop"))));
        for (String a : new String[] { "list_presets", "export_presets" }) {
            JSONObject p = json(act(a)).getJSONArray("presets").getJSONObject(0);
            check(a + ": the preset, never its password (only that it has one), none of the fields the connector never used",
                    "kat shop".equals(p.optString("presetName")) && !p.has("dbPassword") && p.optBoolean("hasPassword") && !p.optBoolean("local", true)
                            && !p.has("snapshotMode") && !p.has("maxRequestSize") && !p.has("includeSchemaChanges") && !p.has("connType"));
        }
        FakeExchange again = save(preset("kat shop").put("description", "Shop orders").put("dbPassword", ""));
        stored = Main.dbManager.getKafkaPreset("kat shop");
        check("saved again, the password empty: changed, its password kept (same host, port, user), a line of a change",
                again.status == 200 && "Shop orders".equals(stored.optString("description")) && "Remote-Pw-1".equals(stored.optString("dbPassword"))
                        && FakeExchange.audit("KAFKA_PRESET_CHANGED").equals(List.of(line("kat shop"))));

        String nameKey = tr("server.kafka.preset.badName");
        Object[][] bad = {
                { "presetName", " kat bad", nameKey }, { "presetName", "kat bad ", nameKey }, { "presetName", "kat  bad", nameKey },
                { "presetName", "kat badè", nameKey }, { "presetName", "k".repeat(65), nameKey }, { "presetName", 7, nameKey },
                { "presetName", null, nameKey },
                { "description", " The shop", tr("server.kafka.badDescription") }, { "description", "<b>shop</b>", tr("server.kafka.badDescription") },
                { "description", 5, tr("server.kafka.badDescription") },
                { "baseName", "shop cdc", tr("server.kafka.preset.badBase") }, { "baseName", "b".repeat(81), tr("server.kafka.preset.badBase") },
                { "baseName", 3, tr("server.kafka.preset.badBase") },
                { "dbHost", " db.example.net", tr("server.kafka.param.host") }, { "dbHost", "db.example.net?allowLoadLocalInfile=true", tr("server.kafka.param.host") },
                { "dbHost", "", tr("server.kafka.param.host") }, { "dbHost", null, tr("server.kafka.param.host") },
                { "dbHost", "2001:db8::7", tr("server.kafka.param.hostIpv6") },
                { "dbPort", "03306", tr("server.kafka.param.port") }, { "dbPort", "3306 ", tr("server.kafka.param.port") },
                { "dbPort", 3306, tr("server.kafka.param.port") }, { "dbPort", "70000", tr("server.kafka.param.port") }, { "dbPort", "", tr("server.kafka.param.port") },
                { "dbUser", "repl user", tr("server.kafka.param.user") }, { "dbUser", "", tr("server.kafka.param.user") },
                { "dbUser", "u".repeat(33), tr("server.kafka.param.user") }, { "dbUser", null, tr("server.kafka.param.user") },
                { "dbUser", 5, tr("server.kafka.param.user") },
                { "dbName", "db shop", tr("server.kafka.param.database") }, { "dbName", "", tr("server.kafka.param.database") },
                { "topicPrefix", "shop cdc", tr("server.kafka.param.topicPrefix") }, { "topicPrefix", 1, tr("server.kafka.param.topicPrefix") },
                { "sslMode", "VERIFY_IDENTITY", tr("server.kafka.param.sslMode") }, { "sslMode", "preferred", tr("server.kafka.param.sslRemote") },
                { "sslMode", null, tr("server.kafka.param.sslMode") },
                { "dbPassword", "Pw with space", tr("server.kafka.preset.badPassword") }, { "dbPassword", "abc", tr("server.kafka.preset.badPassword") },
                { "dbPassword", "Pässword", tr("server.kafka.preset.badPassword") }, { "dbPassword", 1234, tr("server.kafka.preset.badPassword") },
                { "tableIncludeList", "orders, items", tr("server.kafka.preset.badTables") }, { "tableIncludeList", "orders,", tr("server.kafka.preset.badTables") },
                { "tableIncludeList", " orders", tr("server.kafka.preset.badTables") }, { "tableIncludeList", "a.b.c", tr("server.kafka.preset.badTables") },
                { "tableExcludeList", "logs;drop", tr("server.kafka.preset.badTables") },
                { "tableExcludeList", "t".repeat(64) + ("," + "t".repeat(64)).repeat(1100), tr("server.kafka.preset.badTables") } };
        int lines = FakeExchange.audit("KAFKA_PRESET_SAVED").size();
        for (Object[] b : bad) {
            JSONObject p = preset("kat bad");
            if (b[1] == null) p.remove((String) b[0]); else p.put((String) b[0], b[1]);
            String said = b[1] instanceof String t ? (t.length() > 24 ? t.substring(0, 12) + "...(" + t.length() + ")" : "\"" + t + "\"") : String.valueOf(b[1]);
            FakeExchange r = save(p);
            check(b[0] + " " + said + ": 400 \"" + b[2] + "\", never cleaned, nothing kept (" + said(r) + ")",
                    refused(r, 400, (String) b[2]) && Main.dbManager.getKafkaPreset("kat bad") == null && Main.dbManager.getKafkaPreset(" kat bad") == null);
        }
        check("  no line for any of them", FakeExchange.audit("KAFKA_PRESET_SAVED").size() == lines);

        JSONObject local = preset("kat here").put("dbHost", "localhost").put("sslMode", "preferred");
        check("a preset for this machine with a password: 400 (its connector gets a MySQL user of its own), nothing kept",
                refused(save(local), 400, tr("server.kafka.preset.noPasswordHere")) && Main.dbManager.getKafkaPreset("kat here") == null);
        FakeExchange here = save(local.put("dbPassword", ""));
        check("  without one: 200, kept for this machine", here.status == 200 && Main.dbManager.getKafkaPreset("kat here").optBoolean("local"));
        check("a preset for this machine at 127.0.0.1, its base name and prefix empty: the creation's own names are valid, 200",
                save(preset("kat lo").put("dbHost", "127.0.0.1").put("dbPassword", "").put("sslMode", "disabled")).status == 200);

        for (int i = 0; Main.dbManager.kafkaPresetNames().size() < MOST_PRESETS - 1; i++)
            Main.dbManager.saveKafkaPreset(preset("kat fill " + i));
        FakeExchange capped = act("import_presets", "presets", new org.json.JSONArray().put(preset("kat cap a")).put(preset("kat cap b")));
        org.json.JSONArray cappedWhy = json(capped).optJSONArray("refused");
        check("one place left, an import of two new ones: the first kept, the second refused with its place and why (" + said(capped) + ")",
                capped.status == 200 && json(capped).optInt("imported") == 1 && json(capped).optInt("failed") == 1 && cappedWhy != null
                        && cappedWhy.length() == 1 && cappedWhy.getJSONObject(0).optInt("place") == 2
                        && tr("server.kafka.preset.full", Map.of("max", MOST_PRESETS)).equals(cappedWhy.getJSONObject(0).optString("error"))
                        && Main.dbManager.getKafkaPreset("kat cap a") != null && Main.dbManager.getKafkaPreset("kat cap b") == null
                        && FakeExchange.audit("KAFKA_PRESETS_IMPORTED").equals(List.of("Admin|new=1 updated=0 skipped=0 refused=1|" + FakeExchange.IP)));
        check(MOST_PRESETS + " presets: a new one 409, nothing kept",
                refused(save(preset("kat one more")), 409, tr("server.kafka.preset.full", Map.of("max", MOST_PRESETS)))
                        && Main.dbManager.getKafkaPreset("kat one more") == null);
        check("  one already there changed: 200", save(preset("kat shop").put("description", "Full")).status == 200
                && "Full".equals(Main.dbManager.getKafkaPreset("kat shop").optString("description")));
        for (String n : Main.dbManager.kafkaPresetNames()) if (n.startsWith("kat fill ") || n.startsWith("kat cap ")) Main.dbManager.deleteKafkaPreset(n);

        // The storage refusing every write (triggers on this run's own table): each failure said, nothing said as done.
        int savedLines = FakeExchange.audit("KAFKA_PRESET_SAVED").size(), changedLines = FakeExchange.audit("KAFKA_PRESET_CHANGED").size();
        int importLines = FakeExchange.audit("KAFKA_PRESETS_IMPORTED").size();
        for (String when : new String[] { "INSERT", "UPDATE", "DELETE" })
            sql("CREATE TRIGGER kat_no_" + when.toLowerCase() + " BEFORE " + when + " ON kafka_presets BEGIN SELECT RAISE(ABORT, 'kat refused'); END");
        try {
            String notSaved = tr("server.kafka.preset.saveError");
            check("the storage refusing: a new preset 500, one changed 500, a deletion 500, nothing changed, no line",
                    refused(save(preset("kat refused")), 500, notSaved) && refused(save(preset("kat shop").put("description", "Refused")), 500, notSaved)
                            && refused(act("delete_preset", "presetName", "kat shop"), 500, tr("server.kafka.preset.deleteFailed"))
                            && Main.dbManager.getKafkaPreset("kat refused") == null && "Full".equals(Main.dbManager.getKafkaPreset("kat shop").optString("description"))
                            && FakeExchange.audit("KAFKA_PRESET_SAVED").size() == savedLines && FakeExchange.audit("KAFKA_PRESET_CHANGED").size() == changedLines
                            && FakeExchange.audit("KAFKA_PRESET_DELETED").isEmpty());
            FakeExchange imported = act("import_presets", "presets", new org.json.JSONArray().put(preset("kat refused")));
            org.json.JSONArray importWhy = json(imported).optJSONArray("refused");
            check("  an import: 200, none kept, the preset refused with its place and why, no line (" + said(imported) + ")",
                    imported.status == 200 && json(imported).optInt("imported") == 0 && json(imported).optInt("failed") == 1 && importWhy != null
                            && importWhy.length() == 1 && importWhy.getJSONObject(0).optInt("place") == 1 && notSaved.equals(importWhy.getJSONObject(0).optString("error"))
                            && FakeExchange.audit("KAFKA_PRESETS_IMPORTED").size() == importLines);
        } finally {
            for (String when : new String[] { "insert", "update", "delete" }) sql("DROP TRIGGER IF EXISTS kat_no_" + when);
        }

        // A row as an earlier version may have written it, the host with spaces: still this machine's, no password asked.
        sql("INSERT INTO kafka_presets (preset_name, db_host, db_port, db_user, db_password, db_name, ssl_mode)"
                + " VALUES ('kat before', ' localhost ', '3306', 'u_before', '', 'db_before', 'preferred')");
        JSONObject before = null;
        org.json.JSONArray all = json(act("list_presets")).getJSONArray("presets");
        for (int i = 0; i < all.length(); i++) if ("kat before".equals(all.getJSONObject(i).optString("presetName"))) before = all.getJSONObject(i);
        check("a row of before, its host \" localhost \": listed as this machine's (" + before + ")", before != null && before.optBoolean("local")
                && !before.optBoolean("hasPassword"));
        Main.dbManager.deleteKafkaPreset("kat before");

        check("delete a name that is not one (\" kat shop\", a number, none): 400, still there",
                refused(act("delete_preset", "presetName", " kat shop"), 400, nameKey) && refused(act("delete_preset", "presetName", 7), 400, nameKey)
                        && refused(act("delete_preset"), 400, nameKey) && Main.dbManager.getKafkaPreset("kat shop") != null);
        check("delete one that is not there: 404 (until 06/12/2026 \"error\")",
                refused(act("delete_preset", "presetName", "kat none"), 404, tr("server.kafka.preset.notFound", Map.of("name", "kat none"))));
        FakeExchange deleted = act("delete_preset", "presetName", "kat lo");
        check("delete one: 200, gone, its line", deleted.status == 200 && Main.dbManager.getKafkaPreset("kat lo") == null
                && FakeExchange.audit("KAFKA_PRESET_DELETED").equals(List.of(line("kat lo"))));

        Main.dbManager.ownsKafka = false;
        org.daemoxcp.web.db.DatabaseManager.kafkaFromWorkPart = name -> null;
        try {
            String unread = tr("server.kafka.preset.loadFailed");
            check("the presets' table out of reach: the list, the export, a save, an import 500 (until 06/12/2026 an empty list), a deletion 500",
                    refused(act("list_presets"), 500, unread) && refused(act("export_presets"), 500, unread) && refused(save(preset("kat x")), 500, unread)
                            && refused(act("import_presets", "presets", new org.json.JSONArray().put(preset("kat x"))), 500, unread)
                            && refused(act("delete_preset", "presetName", "kat shop"), 500, tr("server.kafka.preset.deleteFailed")));
        } finally {
            org.daemoxcp.web.db.DatabaseManager.kafkaFromWorkPart = null;
            Main.dbManager.ownsKafka = true;
        }

        OUT.println("== Presets' import ==");
        String none = tr("server.kafka.preset.nothingToImport");
        check("no list, a list that is empty, a text: 400", refused(act("import_presets"), 400, none)
                && refused(act("import_presets", "presets", new org.json.JSONArray()), 400, none) && refused(act("import_presets", "presets", "[]"), 400, none));
        org.json.JSONArray many = new org.json.JSONArray();
        for (int i = 0; i <= MOST_IMPORTED; i++) many.put(preset("kat many " + i));
        check("more than " + MOST_IMPORTED + " presets: 400, none kept",
                refused(act("import_presets", "presets", many), 400, tr("server.kafka.preset.tooMany", Map.of("max", MOST_IMPORTED)))
                        && Main.dbManager.getKafkaPreset("kat many 0") == null);
        org.json.JSONArray mixed = new org.json.JSONArray().put(preset("kat imp")).put(preset("kat imp bad").put("dbHost", "db.example.net/x"))
                .put(7).put(preset("kat shop").put("description", "Imported"));
        check("overwrite that is not true or false: 400, none kept", refused(act("import_presets", "presets", mixed, "overwrite", "yes"), 400,
                tr("server.common.badData")) && Main.dbManager.getKafkaPreset("kat imp") == null);
        FakeExchange imp = act("import_presets", "presets", mixed);
        JSONObject j = json(imp);
        org.json.JSONArray why = j.optJSONArray("refused");
        check("a file with a good one, a bad host, a number, one already there: 200, 1 new, 1 skipped, 2 refused, each with its place and"
                + " reason (until 06/12/2026 a count without reasons): " + why, imp.status == 200 && j.optInt("imported") == 1 && j.optInt("skipped") == 1
                && j.optInt("updated") == 0 && j.optInt("failed") == 2 && why != null && why.length() == 2
                && why.getJSONObject(0).optInt("place") == 2 && tr("server.kafka.param.host").equals(why.getJSONObject(0).optString("error"))
                && why.getJSONObject(1).optInt("place") == 3 && tr("server.common.badData").equals(why.getJSONObject(1).optString("error"))
                && Main.dbManager.getKafkaPreset("kat imp") != null && Main.dbManager.getKafkaPreset("kat imp bad") == null
                && !"Imported".equals(Main.dbManager.getKafkaPreset("kat shop").optString("description")));
        List<String> importedLines = FakeExchange.audit("KAFKA_PRESETS_IMPORTED");
        check("  its line: " + importedLines, importedLines.size() == importLines + 1
                && importedLines.get(importedLines.size() - 1).equals("Admin|new=1 updated=0 skipped=1 refused=2|" + FakeExchange.IP));
        FakeExchange over = act("import_presets", "presets", mixed, "overwrite", true);
        check("again, overwriting: the one already there changed", over.status == 200 && json(over).optInt("updated") == 2
                && "Imported".equals(Main.dbManager.getKafkaPreset("kat shop").optString("description")));
        org.json.JSONArray exported = json(act("export_presets")).getJSONArray("presets");
        for (int i = 0; i < exported.length(); i++) Main.dbManager.deleteKafkaPreset(exported.getJSONObject(i).getString("presetName"));
        exported.getJSONObject(0).put("snapshotMode", "never").put("maxRequestSize", 1).put("connType", "remote");
        FakeExchange back = act("import_presets", "presets", exported);
        check("the export's own file (with id, hasPassword, local, updatedAt, and the fields of before): read back whole, keys it does not keep"
                + " not read (" + said(back) + ")", back.status == 200 && json(back).optInt("imported") == exported.length() && json(back).optInt("failed") == 0);
    }

    /**
     * In the work part (Shell.workPartOnly, for good: the last section): only its own actions are served
     * (WorkPart.KAFKA_ACTIONS), every other one 404 before any turn is taken or anything is read. Those asked here only
     * read, so that a fault which serves them changes nothing.
     */
    static void workPart() throws Exception {
        OUT.println("== In the work part ==");
        org.daemoxcp.web.util.Shell.workPartOnly();
        for (String a : new String[] { "status", "get_broker_config", "get_memory_config", "migration_sizing" }) {
            FakeExchange r = act(a, "service", "kafka");
            check(a + ": 404, the root part's own (" + said(r) + ")", refused(r, 404, tr("server.access.forbidden")));
        }
        check("  and Kafka's turn never taken", org.daemoxcp.web.system.KafkaOperation.holder() == null);
        // One of its own reaches its handler, which answers by its own rule (Kafka's client file of the work part is
        // root's copy for the running panel, not this run's: an action that needs no Kafka).
        FakeExchange own = act("update_connector_description", "name", "a b", "description", "x");
        check("update_connector_description, one of its own: served, its own refusal (" + said(own) + ")",
                refused(own, 400, tr("server.kafka.badConnector")));
    }

    static void jobs() throws Exception {
        OUT.println("== A job's failure ==");
        KafkaJob job = new KafkaJob("kat-job", "delete_connector", "kat");
        job.failed(new java.io.IOException("/var/db/kafka/secret-path: Permission denied"));
        check("said by its kind, in its state and its log, never the exception's words (rule r19; until 06/12/2026 the page got them): "
                + job.errorMessage, "error".equals(job.status) && job.endTime > 0 && job.errorMessage.contains("IOException")
                && !job.toJson().toString().contains("secret-path"));
    }

    static void sources() throws Exception {
        OUT.println("== The sources ==");
        String dir = "src/main/java/org/daemoxcp/web/handlers/kafka/";
        String api = Files.readString(Path.of(dir + "KafkaApi.java"));
        check("KafkaApi in the frame (serve, csrf, request), no answer or body of its own",
                api.contains("ExchangeHelpers.serve(") && api.contains("ExchangeHelpers.csrf(") && api.contains("ExchangeHelpers.request(")
                        && !api.contains("sendResponseHeaders") && !api.contains("getRequestBody") && !api.contains("Method not allowed"));
        StringBuilder words = new StringBuilder();
        for (String f : List.of("KafkaTopics.java", "KafkaConnectors.java", "KafkaJob.java", "KafkaMigration.java", "KafkaUpgrade.java", "KafkaRemoval.java")) {
            String text = Files.readString(Path.of(dir + f));
            if (text.contains("errorMessage = e.getMessage()") || text.contains("String.valueOf(e.getMessage())")) words.append(f).append(' ');
        }
        check("no job and no topic or connector action puts an exception's words on the page" + (words.length() > 0 ? ": " + words : ""), words.length() == 0);
        String presets = Files.readString(Path.of(dir + "KafkaPresets.java"));
        check("the presets: nothing trimmed, nothing filled in (rule r4)", !presets.contains(".trim()") && !presets.contains("optString(\"presetName\", \"\")"));
    }
}
