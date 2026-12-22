package org.daemoxcp.web.handlers.kafka;

import com.sun.net.httpserver.HttpServer;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.system.KafkaOperation;
import org.daemoxcp.web.system.PackageQueue;
import org.daemoxcp.web.system.SystemSeams;
import org.daemoxcp.web.util.Shell;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The upgrade to Kafka 4 and the uninstall (/kafka_api: kafka_upgrade_4x, kafka_uninstall, kafka_uninstall_preview) in
 * the pages' shape (PAGES-SHAPE.md section 7), with the real handler and, of this run, the commands (each one recorded,
 * answered in turn), the system's files under a folder of its own, a Kafka Connect on a port of its own, the package's
 * upgrade and the installation script as scripts of the test's, the turning on of Kafka's password, PackageQueue's list
 * in the test's folder, and KafkaUninstall made harmless (SystemSeams): not even a fault planted in the handler can
 * upgrade, unlock or take away the VM's Kafka.
 *
 * <p>The upgrade behind the move's gates (a backup holding every connector Connect has now); its job without a shell,
 * the packages locked again at its end, its end said in a sentence of the panel's; the uninstall's word refused when it
 * is not the one; both write an audit line when they start. Until 06/12/2026 pkg, grep, sed, ls and cut went through
 * sh -c, the job's failures were said by the exception's kind, a refusal answered 200.
 *
 * <p>As root on the VM. Prints ALL GREEN, exit 1 otherwise.
 */
public class KafkaUpgradeTest {

    static final PrintStream OUT = System.out;
    static int failures = 0;
    static String csrf;
    static final long MB = 1L << 20;
    static final String BACKUPS = "/root/kafka-migration-backup";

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

    static boolean refused(FakeExchange ex, int status, String text) {
        JSONObject j = json(ex);
        String type = ex.responseHeaders.getFirst("Content-Type");
        return ex.status == status && "application/json; charset=utf-8".equalsIgnoreCase(type) && j.length() == 2
                && !j.optBoolean("success", true) && text.equals(j.optString("error"));
    }

    static String said(FakeExchange ex) {
        String t = ex.text();
        return ex.status + " " + (t.length() > 300 ? t.substring(0, 300) + "..." : t);
    }

    static String tr(String key) { return I18n.tr(key); }

    static String tr(String key, Map<String, Object> values) { return I18n.tr(key, values); }

    static String lastLine(String action) throws Exception {
        List<String> all = FakeExchange.audit(action);
        return all.isEmpty() ? "" : all.getLast();
    }

    // The commands of this run, each answered in turn (the last answer stays), the uninstall's own, Connect's list.
    static final List<String> commands = Collections.synchronizedList(new ArrayList<>());
    static final Map<String, Deque<Shell.Result>> answers = new HashMap<>();
    static final List<String> uninstallCommands = Collections.synchronizedList(new ArrayList<>());
    static volatile String list = "[]";
    static volatile boolean down;
    static int authCalls;

    static synchronized Shell.Result fakeRun(List<String> cmd) {
        String line = String.join(" ", cmd);
        commands.add(line);
        Deque<Shell.Result> said = answers.get(line);
        if (said == null || said.isEmpty()) return new Shell.Result(1, "", false, cmd);
        return said.size() > 1 ? said.poll() : said.peek();
    }

    static synchronized void answer(String line, String... outputs) {
        Deque<Shell.Result> d = new ArrayDeque<>();
        for (String o : outputs) d.add(new Shell.Result(0, o, false, List.of()));
        answers.put(line, d);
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
            int status = down ? 503 : 200;
            String body = path.equals("/connectors") ? list
                    : path.endsWith("/config") ? "{\"database.include.list\":\"db_a\"}" : "{}";
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        });
        connect.start();
        String realBase = org.daemoxcp.web.system.KafkaConnect.base;
        org.daemoxcp.web.system.KafkaConnect.base = "http://127.0.0.1:" + connect.getAddress().getPort();

        Path root = Files.createTempDirectory("kut");
        Path script = Path.of(KafkaMaintenance.INSTALL_SCRIPT);
        boolean scriptWasThere = Files.exists(script);
        Path realList = SystemSeams.packageListAt(root.resolve("panel-maintenance-locks"));
        SystemSeams.uninstallFaked(root, uninstallCommands);
        KafkaServices.root = root;
        KafkaServices.run = KafkaUpgradeTest::fakeRun;
        KafkaServices.answers = s -> !down;
        KafkaMigrationChecks.password = () -> "kut-password";
        KafkaMigrationChecks.measure = (pw, database) -> BigDecimal.valueOf(1024 * MB);
        KafkaMigrationChecks.freeMb = () -> 20000;
        KafkaSettings.physicalMb = () -> 8192;
        KafkaMigration.authOn = () -> { authCalls++; return true; };
        // Before anything that can start the upgrade, gates() included: a fault that let one of its refusals through
        // would otherwise run the real pkg upgrade and the real installation script, which empties Kafka's storage
        // (until 06/12/2026 these were set only by job()). Here they fail at once; job() gives scripts of its own.
        KafkaUpgrade.upgrade = List.of("/usr/bin/false");
        KafkaMigration.install = List.of("/usr/bin/false");
        try {
            Files.createDirectories(KafkaServices.file(BACKUPS + "/20261206-120000"));
            Files.writeString(KafkaServices.file(BACKUPS + "/20261206-120000/connector-mysql-db_a-connector.json"), "{}");
            if (!scriptWasThere) {
                Files.createDirectories(script.getParent());
                Files.writeString(script, "cat > \"$CFG\" <<EOF\nprocess.roles=broker,controller\nEOF\n");
            }
            gates();
            job(root);
            uninstall(root);
            sources();
        } finally {
            org.daemoxcp.web.system.KafkaConnect.base = realBase;
            connect.stop(0);
            SystemSeams.packageListAt(realList);
            try (var walk = Files.walk(root)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
            if (!scriptWasThere) {
                Files.deleteIfExists(script);
                Files.deleteIfExists(script.getParent());
            }
        }
        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    /** The checks before the move, none blocking: Kafka 3.9, Connect's heap. */
    static void preflightPasses() {
        answer("/usr/sbin/pkg query %v kafka", "3.9.0");
        answer("/usr/sbin/sysrc -n kafka_connect_java_opts", "-Xms2048m -Xmx2048m");
    }

    static void gates() throws Exception {
        OUT.println("== Before the upgrade ==");
        preflightPasses();
        list = "[\"mysql-db_a-connector\"]";
        for (Object v : new Object[] { null, "upgrade-kafka", "UPGRADE-KAFKA ", 1 })
            check("confirm " + v + ": 400", refused(act("kafka_upgrade_4x", "confirm", v), 400, tr("server.common.confirmMissing")));
        Path bk = KafkaServices.file(BACKUPS + "/20261206-120000");
        Files.move(bk, bk.resolveSibling(".kept"));
        check("no backup: 409", refused(act("kafka_upgrade_4x", "confirm", "UPGRADE-KAFKA"), 409, tr("server.kafka.noBackupOp")));
        Files.move(bk.resolveSibling(".kept"), bk);
        down = true;
        check("Kafka Connect down: 503 (until 06/12/2026 any backup would do)",
                refused(act("kafka_upgrade_4x", "confirm", "UPGRADE-KAFKA"), 503, tr("server.kafka.backup.connectDown")));
        down = false;
        list = "[\"mysql-db_a-connector\",\"mysql-db_b-connector\"]";
        check("a connector not in the latest backup: 409 naming it", refused(act("kafka_upgrade_4x", "confirm", "UPGRADE-KAFKA"), 409,
                tr("server.kafka.mig.backupMissing", Map.of("dir", BACKUPS + "/20261206-120000", "list", "mysql-db_b-connector"))));
        list = "[\"mysql-db_a-connector\"]";
        answers.remove("/usr/sbin/sysrc -n kafka_connect_java_opts");
        FakeExchange blocked = act("kafka_upgrade_4x", "confirm", "UPGRADE-KAFKA");
        check("a blocking check: 409 naming it (" + said(blocked) + ")", blocked.status == 409
                && json(blocked).optString("error").contains(tr("server.kafka.mig.heap")));
        preflightPasses();
        Files.writeString(root().resolve("panel-maintenance-locks"), "kafka\n");
        FakeExchange open = act("kafka_upgrade_4x", "confirm", "UPGRADE-KAFKA");
        check("the list of an interrupted job still there: 409, no job (" + said(open) + ")", open.status == 409
                && json(open).optString("error").equals(tr("server.turn.openList", Map.of("file", root().resolve("panel-maintenance-locks").toString()))));
        Files.delete(root().resolve("panel-maintenance-locks"));
        PackageQueue.take("kut-packages", "a test's packages");
        FakeExchange busy;
        try {
            busy = act("kafka_upgrade_4x", "confirm", "UPGRADE-KAFKA");
        } finally {
            PackageQueue.release("kut-packages");
        }
        check("the packages' turn taken: 409 naming who has it", busy.status == 409 && json(busy).optString("error").contains("a test's packages"));
    }

    static Path root() { return KafkaServices.root; }

    /** Started, then followed until its end; its state. */
    static JSONObject run() throws Exception {
        FakeExchange go = act("kafka_upgrade_4x", "confirm", "UPGRADE-KAFKA");
        if (go.status != 200) return new JSONObject().put("startedAs", said(go));
        String id = json(go).optString("jobId");
        JSONObject job = new JSONObject();
        for (int i = 0; i < 200; i++) {
            job = json(act("kafka_job_status", "jobId", id)).optJSONObject("job");
            if (job == null) return new JSONObject();
            if (!"running".equals(job.optString("status")) && !"pending".equals(job.optString("status"))) break;
            Thread.sleep(100);
        }
        for (int i = 0; i < 50 && (KafkaOperation.holder() != null || PackageQueue.holder() != null); i++) Thread.sleep(100);
        return job;
    }

    static void job(Path root) throws Exception {
        OUT.println("== The upgrade's job ==");
        Path upgrade = root.resolve("upgrade.sh"), install = root.resolve("install.sh");
        Files.writeString(upgrade, "echo 'Upgrading kafka-3.9.0 to 4.1.0'\nexit 0\n");
        Files.writeString(install, "echo '[1/9] packages'\necho \"reset=$KAFKA_RESET_DATA\"\nexit 0\n");
        KafkaUpgrade.upgrade = List.of("/bin/sh", upgrade.toString());
        KafkaMigration.install = List.of("/bin/sh", install.toString());
        Path jar = KafkaServices.file("/usr/local/share/kafka/plugins/debezium/debezium-connector-mysql/debezium-connector-mysql-3.1.2.Final.jar");
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, "JAR");
        Path meta = KafkaServices.file("/var/db/kafka/meta.properties");
        Files.createDirectories(meta.getParent());
        Files.writeString(meta, "version=1\n");
        Path state = root.resolve("panel-maintenance-locks");

        answer("/usr/sbin/pkg query %v kafka", "3.9.0", "3.9.0", "4.1.0");
        answer("/usr/sbin/pkg version -vRL=", "librdkafka-2.16.0                  =   up-to-date with remote\n"
                + "kafka-3.9.0                        <   needs updating (remote has 4.1.0)\n");
        answer("/usr/sbin/pkg lock -l", "Currently locked packages:\nkafka-3.9.0\nlibrdkafka-2.16.0\n");
        answer("/usr/sbin/pkg unlock -y kafka", "Unlocking kafka-3.9.0");
        answer("/usr/sbin/pkg unlock -y librdkafka", "Unlocking librdkafka-2.16.0");
        answer("/usr/sbin/pkg info -e kafka", "");
        answer("/usr/sbin/pkg info -e librdkafka", "");
        answer("/usr/sbin/pkg lock -y kafka", "Locking kafka-4.1.0");
        answer("/usr/sbin/pkg lock -y librdkafka", "Locking librdkafka-2.16.0");
        commands.clear();
        int started = FakeExchange.audit("KAFKA_UPGRADE_STARTED").size();
        JSONObject j = run();
        String log = j.optString("consoleLog");
        check("upgraded: the job ended well (" + j.optString("status") + " " + j.optString("errorMessage") + j.optString("startedAs") + ")",
                "completed".equals(j.optString("status")));
        check("  its audit line", FakeExchange.audit("KAFKA_UPGRADE_STARTED").size() == started + 1
                && lastLine("KAFKA_UPGRADE_STARTED").equals("Admin|" + BACKUPS + "/20261206-120000|" + FakeExchange.IP));
        check("  the catalog's version read from pkg version (4.1.0), the upgrade's and the script's lines in the log, told to empty the storage",
                log.contains(tr("server.kafka.up.available", Map.of("version", "4.1.0"))) && log.contains("Upgrading kafka-3.9.0 to 4.1.0")
                && log.contains("reset=1") && log.contains(tr("server.kafka.auth.on")) && authCalls == 1);
        List<String> pkg = commands.stream().filter(c -> c.matches("/usr/sbin/pkg (un)?lock -y .*")).toList();
        check("  the two locked unlocked first, locked again at the end: " + pkg, pkg.equals(List.of("/usr/sbin/pkg unlock -y kafka",
                "/usr/sbin/pkg unlock -y librdkafka", "/usr/sbin/pkg lock -y kafka", "/usr/sbin/pkg lock -y librdkafka")));
        check("  the list for a restart written before and removed after: " + Files.exists(state),
                log.contains(tr("server.kafka.up.stateSaved", Map.of("file", PackageQueue.STATE_FILE))) && !Files.exists(state));
        check("  the end's summary: Kafka 4.1.0, Debezium from its jar, the storage's version, Connect up",
                log.contains("Kafka:         4.1.0") && log.contains("Debezium:      3.1.2.Final") && log.contains("meta.properties: version=1")
                && log.contains("Connect 8083:  " + tr("server.w.kafka.up")));
        check("  no command through a shell: " + commands, commands.stream().noneMatch(c -> c.startsWith("sh ") || c.contains(" -c ")));

        answer("/usr/sbin/pkg query %v kafka", "3.9.0", "4.1.0");
        j = run();
        check("already at 4.1.0 when the job looks: said, nothing unlocked (" + j.optString("errorMessage") + ")", "error".equals(j.optString("status"))
                && tr("server.kafka.up.already", Map.of("version", "4.1.0")).equals(j.optString("errorMessage")));

        answer("/usr/sbin/pkg query %v kafka", "3.9.0", "");
        j = run();
        check("the package gone when the job looks: said in the panel's words (" + j.optString("errorMessage") + ")",
                "error".equals(j.optString("status")) && tr("server.kafka.up.noPkg").equals(j.optString("errorMessage")));

        Files.writeString(upgrade, "echo 'pkg: no'\nexit 1\n");
        answer("/usr/sbin/pkg query %v kafka", "3.9.0", "3.9.0");
        commands.clear();
        j = run();
        check("pkg upgrade ending with 1: said with its code, never the exception's kind (until 06/12/2026 \"IllegalStateException\") ("
                + j.optString("errorMessage") + ")", "error".equals(j.optString("status"))
                && tr("server.kafka.up.pkgFailed", Map.of("code", 1)).equals(j.optString("errorMessage")));
        check("  the packages locked again all the same", commands.contains("/usr/sbin/pkg lock -y kafka") && commands.contains("/usr/sbin/pkg lock -y librdkafka")
                && !Files.exists(state));

        Files.writeString(upgrade, "exit 0\n");
        answer("/usr/sbin/pkg query %v kafka", "3.9.0", "3.9.0", "3.9.0");
        j = run();
        check("still at 3.9.0 after pkg: said (" + j.optString("errorMessage") + ")", "error".equals(j.optString("status"))
                && tr("server.kafka.up.stillOld", Map.of("version", "3.9.0")).equals(j.optString("errorMessage")));

        Files.writeString(install, "exit 2\n");
        answer("/usr/sbin/pkg query %v kafka", "3.9.0", "3.9.0", "4.1.0");
        int auth = authCalls;
        j = run();
        check("the script ending with 2: said, the password not turned on (" + j.optString("errorMessage") + ")", "error".equals(j.optString("status"))
                && tr("server.kafka.up.scriptExit", Map.of("code", 2)).equals(j.optString("errorMessage")) && authCalls == auth);

        Files.writeString(install, "exit 0\n");
        answer("/usr/sbin/pkg query %v kafka", "3.9.0", "3.9.0", "4.1.0");
        answers.remove("/usr/sbin/pkg lock -y librdkafka");
        j = run();
        log = j.optString("consoleLog");
        check("librdkafka not locked again: said, the list kept for the next start (" + Files.exists(state) + ")",
                log.contains(tr("server.kafka.up.relockFailed", Map.of("name", "librdkafka")))
                && log.contains(tr("server.kafka.up.stateKept", Map.of("file", PackageQueue.STATE_FILE))) && Files.exists(state));
        Files.delete(state);
        answer("/usr/sbin/pkg lock -y librdkafka", "Locking librdkafka-2.16.0");
    }

    static void uninstall(Path root) throws Exception {
        OUT.println("== The uninstall ==");
        for (Object v : new Object[] { null, "uninstall-kafka", "UNINSTALL-KAFKA ", 1 })
            check("confirm " + v + ": 400, no job (until 06/12/2026 200)", refused(act("kafka_uninstall", "confirm", v), 400, tr("server.common.confirmMissing"))
                    && uninstallCommands.isEmpty());
        PackageQueue.take("kut-packages", "a test's packages");
        FakeExchange busy;
        try {
            busy = act("kafka_uninstall", "confirm", "UNINSTALL-KAFKA");
        } finally {
            PackageQueue.release("kut-packages");
        }
        check("the packages' turn taken: 409 naming who has it, nothing run", busy.status == 409
                && json(busy).optString("error").contains("a test's packages") && uninstallCommands.isEmpty());
        FakeExchange preview = act("kafka_uninstall_preview");
        check("the preview: 200, what it would take away (" + said(preview) + ")", preview.status == 200 && json(preview).optBoolean("success")
                && json(preview).has("packages") && json(preview).has("paths"));
        int started = FakeExchange.audit("KAFKA_UNINSTALL_STARTED").size();
        FakeExchange go = act("kafka_uninstall", "confirm", "UNINSTALL-KAFKA");
        check("started: 200, its job, its audit line (" + said(go) + ")", go.status == 200 && json(go).optString("jobId").startsWith("kafka-uninstall-")
                && FakeExchange.audit("KAFKA_UNINSTALL_STARTED").size() == started + 1
                && lastLine("KAFKA_UNINSTALL_STARTED").equals("Admin|" + json(go).optString("jobId") + "|" + FakeExchange.IP));
        for (int i = 0; i < 100 && (KafkaOperation.holder() != null || PackageQueue.holder() != null); i++) Thread.sleep(100);
        check("  only the test's commands run, stopped where the package is not removed, the turns released at its end: " + uninstallCommands,
                KafkaOperation.holder() == null && PackageQueue.holder() == null && uninstallCommands.contains("pkg delete -y kafka")
                && uninstallCommands.stream().noneMatch(c -> c.startsWith("rm ") || c.startsWith("pw ")));
    }

    static void sources() throws Exception {
        OUT.println("== In the sources ==");
        String upgrade = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/KafkaUpgrade.java"));
        for (String gone : List.of("executeCommand", "KafkaApi.sh(", "isPortOpen", "\"sh\"", "\"-c\"", "optString(", "IllegalStateException"))
            check("KafkaUpgrade without " + gone, !upgrade.contains(gone));
        String removal = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/KafkaRemoval.java"));
        check("KafkaRemoval without optString(", !removal.contains("optString("));
    }
}
