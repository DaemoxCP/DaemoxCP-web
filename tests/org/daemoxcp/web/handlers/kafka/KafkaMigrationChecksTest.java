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
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The checks around the move to KRaft (/kafka_api: migration_sizing, migration_preflight, migration_verify) in the
 * pages' shape (PAGES-SHAPE.md section 7), with the real handler and, of this run, the commands (each one recorded),
 * the ports, the system's files under a folder of its own, MySQL's password and measure, the free space, a Kafka Connect
 * that answers on a port of its own, the machine's memory: the VM's Kafka, MySQL and files are only ever read by the
 * panel's code for real, never here. The size measured as the captured database's, its estimate and verdict as they
 * were calibrated; a size that cannot be measured refused with its status and a reason that is never the database's own
 * words; each check from the files and commands it names, none through a shell, kafka's meta.properties never followed
 * through a link. Until 06/12/2026 df, pkg, grep, sysrc and sysctl went through sh -c, a failed measure answered 200
 * with MySQL's own words in it, and a compression that was not one counted as one.
 *
 * <p>As root on the VM. Prints ALL GREEN, exit 1 otherwise.
 */
public class KafkaMigrationChecksTest {

    static final PrintStream OUT = System.out;
    static int failures = 0;
    static String csrf;
    static final long MB = 1L << 20;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static FakeExchange act(String action) throws Exception {
        return FakeExchange.run(new KafkaApi(), new FakeExchange("POST", "/kafka_api", new JSONObject().put("action", action).toString())
                .withCookie().withToken(csrf));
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

    // What this run answers: the commands, the ports, the measure (and the database it was asked for), the free space,
    // and Kafka Connect's connectors with the database the first one captures.
    static final List<String> commands = new ArrayList<>();
    static final Map<String, Shell.Result> answers = new HashMap<>();
    static final Map<String, Boolean> up = new HashMap<>();
    static String measured;
    static BigDecimal bytes;
    static SQLException failing;
    static long free;
    static volatile String connectors = "[]", captures = "";

    static Shell.Result fakeRun(List<String> cmd) {
        String line = String.join(" ", cmd);
        commands.add(line);
        Shell.Result r = answers.get(line);
        return r != null ? r : new Shell.Result(1, "", false, cmd);
    }

    static Shell.Result result(String output) {
        return new Shell.Result(0, output, false, List.of());
    }

    /** The checks' row named {@code name}: "status|detail", or null. */
    static String row(JSONArray checks, String name) {
        for (int i = 0; checks != null && i < checks.length(); i++) {
            JSONObject c = checks.getJSONObject(i);
            if (c.optString("name").equals(name)) return c.optString("status") + "|" + c.optString("detail");
        }
        return null;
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
            String body = path.equals("/connectors") ? connectors
                    : path.endsWith("/config") ? new JSONObject().put("database.include.list", captures).toString() : "{}";
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        });
        connect.start();
        String realBase = org.daemoxcp.web.system.KafkaConnect.base;
        org.daemoxcp.web.system.KafkaConnect.base = "http://127.0.0.1:" + connect.getAddress().getPort();

        Path root = Files.createTempDirectory("kmc");
        Path script = Path.of(KafkaMaintenance.INSTALL_SCRIPT);
        boolean scriptWasThere = Files.exists(script);
        KafkaServices.root = root;
        KafkaServices.run = KafkaMigrationChecksTest::fakeRun;
        KafkaServices.answers = s -> up.getOrDefault(s, false);
        KafkaMigrationChecks.password = () -> "kmc-password";
        KafkaMigrationChecks.measure = (pw, database) -> {
            measured = database;
            if (failing != null) throw failing;
            return bytes;
        };
        KafkaMigrationChecks.freeMb = () -> free;
        KafkaSettings.physicalMb = () -> 4096;
        try {
            sizing();
            preflight(script, scriptWasThere);
            verify();
            sources();
        } finally {
            org.daemoxcp.web.system.KafkaConnect.base = realBase;
            connect.stop(0);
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

    static void sizing() throws Exception {
        OUT.println("== The size of the new snapshot ==");
        bytes = BigDecimal.valueOf(2048 * MB);
        free = 7000;
        connectors = "[\"mysql-db_shop-connector\",\"mysql-db_x-connector\"]";
        captures = "db_shop,db_other";
        FakeExchange got = act("migration_sizing");
        JSONObject j = json(got);
        check("measured on the database the first connector captures, its first one (" + said(got) + ")", got.status == 200 && clean(got)
                && j.optBoolean("success") && "db_shop".equals(measured) && "db_shop".equals(j.optString("database")));
        check("  2048 MB, no compression: between 2048 and 6144 MB, 7000 MB free is tight", j.optLong("dbMb") == 2048
                && j.optLong("estLowMb") == 2048 && j.optLong("estHighMb") == 6144 && j.optLong("freeMb") == 7000
                && "tight".equals(j.optString("verdict")) && "".equals(j.optString("compression", "x")));
        free = 6000;
        check("  6000 MB free: insufficient", "insufficient".equals(json(act("migration_sizing")).optString("verdict")));
        free = 11264;
        check("  11264 MB free (the estimate and 5 GB more): ok", "ok".equals(json(act("migration_sizing")).optString("verdict")));

        Path chosen = KafkaServices.file("/usr/local/etc/kafka/panel-compression");
        Files.createDirectories(chosen.getParent());
        Files.writeString(chosen, "zstd\n");
        free = 7168;
        j = json(act("migration_sizing"));
        check("the panel's compression (zstd): between 1024 and 2048 MB, 7168 MB free is ok (" + j + ")", "zstd".equals(j.optString("compression"))
                && j.optLong("estLowMb") == 1024 && j.optLong("estHighMb") == 2048 && "ok".equals(j.optString("verdict")));
        Files.writeString(chosen, "zstd; rm -rf /\n");
        j = json(act("migration_sizing"));
        check("  a choice that is not a compression: none (until 06/12/2026 it counted as one)", "".equals(j.optString("compression", "x"))
                && j.optLong("estHighMb") == 6144);
        Files.delete(chosen);
        Files.writeString(KafkaServices.file("/usr/local/etc/kafka/connect-distributed.properties"),
                "group.id=connect\nproducer.compression.type=lz4\n");
        check("  no choice: Connect's own file (lz4)", "lz4".equals(json(act("migration_sizing")).optString("compression")));
        Files.delete(KafkaServices.file("/usr/local/etc/kafka/connect-distributed.properties"));

        connectors = "[]";
        bytes = BigDecimal.valueOf(MB / 2 - 1);
        j = json(act("migration_sizing"));
        check("no connector: all the users' databases, said as such; under half a MB is still 1 MB (" + j + ")", "".equals(measured)
                && tr("server.kafka.sizing.allDatabases").equals(j.optString("database")) && j.optLong("dbMb") == 1);

        bytes = null;
        check("no table at all: 404, said with the database (until 06/12/2026 \"could not be measured (0 MB)\")",
                refused(act("migration_sizing"), 404, tr("server.kafka.sizing.noTables", Map.of("database", tr("server.kafka.sizing.allDatabases")))));
        bytes = BigDecimal.ONE;
        failing = new SQLException("Access denied for user 'root'@'localhost' /var/db/mysql/secret-path");
        FakeExchange broken = act("migration_sizing");
        check("MySQL failing: 500 with a reason, never MySQL's own words (until 06/12/2026 they were in it) (" + said(broken) + ")",
                refused(broken, 500, tr("server.kafka.sizing.failed")) && !broken.text().contains("secret-path") && !broken.text().contains("Access denied"));
        failing = null;
        KafkaMigrationChecks.password = () -> "";
        check("no password: 500, said", refused(act("migration_sizing"), 500, tr("server.kafka.sizing.noPassword")));
        KafkaMigrationChecks.password = () -> null;
        check("  none at all: the same", refused(act("migration_sizing"), 500, tr("server.kafka.sizing.noPassword")));
        KafkaMigrationChecks.password = () -> "kmc-password";
        check("no command for the sizing (" + commands + ")", commands.isEmpty());
    }

    static void preflight(Path script, boolean scriptWasThere) throws Exception {
        OUT.println("== Before the move ==");
        commands.clear();
        answers.clear();
        bytes = BigDecimal.valueOf(1024 * MB);
        free = 20000;
        Path meta = KafkaServices.file("/var/db/kafka/meta.properties");
        Files.createDirectories(meta.getParent());
        Files.writeString(meta, "version=1\ncluster.id=kmc-cluster\n");
        answers.put("/usr/sbin/pkg query %v kafka", result("4.3.1\n"));
        answers.put("/usr/sbin/pkg lock -l", result("Currently locked packages:\nkafka-4.3.1\nlibrdkafka-2.16.0\n"));
        answers.put("/usr/sbin/sysrc -n kafka_connect_java_opts", result("-Xms2048m -Xmx2048m -Djava.security.auth.login.config=/x\n"));
        if (!scriptWasThere) {
            Files.createDirectories(script.getParent());
            Files.writeString(script, "cat > \"$CFG\" <<EOF\nprocess.roles=broker,controller\nEOF\n");
        }
        Path backups = KafkaServices.file(KafkaMaintenance.MIGRATION_BACKUP_ROOT);
        Files.createDirectories(backups.resolve("20261130-101010"));
        Files.createDirectories(backups.resolve("20261206-010101"));
        Files.writeString(backups.resolve("20261231-not-a-folder"), "x");
        connectors = "[\"mysql-db_shop-connector\"]";
        captures = "db_shop";
        FakeExchange got = act("migration_preflight");
        JSONArray checks = json(got).optJSONArray("checks");
        String latest = KafkaMaintenance.MIGRATION_BACKUP_ROOT + "/20261206-010101";
        check("200 with its rows and the latest backup, a folder (" + (checks == null ? said(got) : json(got).optString("backupDir")) + ")",
                got.status == 200 && clean(got) && json(got).optBoolean("success") && checks != null && latest.equals(json(got).optString("backupDir")));
        check("  the mode: KRaft already (meta.properties version=1) " + row(checks, tr("server.kafka.mig.mode")),
                ("warn|" + tr("server.kafka.mig.alreadyKraft")).equals(row(checks, tr("server.kafka.mig.mode"))));
        check("  the version, from pkg's own arguments: " + row(checks, tr("server.kafka.mig.version")),
                ("ok|4.3.1" + tr("server.kafka.mig.kraftOnly")).equals(row(checks, tr("server.kafka.mig.version"))));
        check("  the package locked (kafka-4.3.1 in pkg lock -l): " + row(checks, tr("server.kafka.mig.locked")),
                row(checks, tr("server.kafka.mig.locked")).startsWith("ok|"));
        check("  the space, measured: " + row(checks, tr("server.kafka.mig.space")), row(checks, tr("server.kafka.mig.space")) != null
                && row(checks, tr("server.kafka.mig.space")).startsWith("ok|"));
        check("  the script that installs Kafka, KRaft's: " + row(checks, tr("server.kafka.mig.script")),
                row(checks, tr("server.kafka.mig.script")).startsWith("ok|"));
        check("  one connector: " + row(checks, tr("server.kafka.mig.connectors")),
                ("ok|" + tr("server.kafka.mig.someConnectors", Map.of("n", 1))).equals(row(checks, tr("server.kafka.mig.connectors"))));
        check("  the backup: " + row(checks, tr("server.kafka.mig.backup")), ("ok|" + latest).equals(row(checks, tr("server.kafka.mig.backup"))));
        check("  Connect's heap from rc.conf (2048 MB): " + row(checks, tr("server.kafka.mig.heap")),
                ("ok|" + tr("server.kafka.mig.heapSet", Map.of("mb", 2048L))).equals(row(checks, tr("server.kafka.mig.heap"))));
        check("  no command through a shell (" + commands + ")", !commands.isEmpty() && commands.stream().allMatch(c -> c.startsWith("/usr/sbin/pkg ")
                || c.startsWith("/usr/sbin/sysrc ")));

        Files.delete(meta);
        Path secret = Files.createTempFile(KafkaServices.root, "root-only", ".properties");
        Files.writeString(secret, "version=1\ncluster.id=ROOTS-OWN\n");
        Files.createSymbolicLink(meta, secret);
        answers.put("/usr/sbin/pkg lock -l", result("Currently locked packages:\nkafkacat-1.7.0\n"));
        answers.remove("/usr/sbin/pkg query %v kafka");
        answers.put("/usr/sbin/sysrc -n kafka_connect_java_opts", result("-Xmx1g\n"));
        try (var dirs = Files.list(backups)) { for (Path d : dirs.toList()) { if (Files.isDirectory(d)) Files.delete(d); } }
        got = act("migration_preflight");
        checks = json(got).optJSONArray("checks");
        check("meta.properties a link (kafka's folder): not followed, said as missing, nothing of the file it names",
                ("ok|" + tr("server.kafka.mig.metaMissing")).equals(row(checks, tr("server.kafka.mig.mode"))) && !got.text().contains("ROOTS-OWN"));
        check("  no package: a failure, said", ("fail|" + tr("server.kafka.mig.noPkg")).equals(row(checks, tr("server.kafka.mig.version"))));
        check("  another package locked (kafkacat), not kafka: not locked", row(checks, tr("server.kafka.mig.locked")).startsWith("warn|"));
        check("  no backup folder (a file is not one): said, and none given", ("warn|" + tr("server.kafka.mig.noBackup")).equals(row(checks, tr("server.kafka.mig.backup")))
                && "".equals(json(got).optString("backupDir", "x")));
        check("  -Xmx1g: 1024 MB, enough", ("ok|" + tr("server.kafka.mig.heapSet", Map.of("mb", 1024L))).equals(row(checks, tr("server.kafka.mig.heap"))));
        Files.delete(meta);

        answers.remove("/usr/sbin/sysrc -n kafka_connect_java_opts");
        bytes = null;
        free = 9000;
        got = act("migration_preflight");
        checks = json(got).optJSONArray("checks");
        check("Connect's heap not set: a failure, with the JVM's default on this machine (4096 MB / 4): " + row(checks, tr("server.kafka.mig.heap")),
                ("fail|" + tr("server.kafka.mig.heapUnset") + tr("server.kafka.mig.heapDefault", Map.of("mb", 1024L, "ram", 4096L))
                        + tr("server.kafka.mig.heapAdvice")).equals(row(checks, tr("server.kafka.mig.heap"))));
        check("  the size not measured (no table): the free space alone, under 10 GB a failure: " + row(checks, tr("server.kafka.mig.freeSpace")),
                row(checks, tr("server.kafka.mig.freeSpace")) != null && row(checks, tr("server.kafka.mig.freeSpace")).startsWith("fail|")
                        && row(checks, tr("server.kafka.mig.freeSpace")).contains(tr("server.kafka.mig.freeMb", Map.of("n", 9000L))));
        if (!scriptWasThere) {
            Files.delete(script);
            got = act("migration_preflight");
            check("  the script not there: a failure", json(got).optJSONArray("checks") != null
                    && row(json(got).optJSONArray("checks"), tr("server.kafka.mig.script")).startsWith("fail|"));
        }
    }

    static void verify() throws Exception {
        OUT.println("== After the move ==");
        commands.clear();
        answers.clear();
        Path meta = KafkaServices.file("/var/db/kafka/meta.properties");
        Files.writeString(meta, "version=1\ncluster.id=kmc-cluster\n");
        up.put("kafka", true);
        up.put("controller", true);
        up.put("connect", false);
        List<String> quorum = new ArrayList<>(List.of("/usr/bin/timeout", "30", "/usr/local/share/java/kafka/bin/kafka-metadata-quorum.sh"));
        quorum.addAll(org.daemoxcp.web.system.KafkaAuth.cliArgList());
        quorum.addAll(List.of("describe", "--status"));
        answers.put(String.join(" ", quorum), result("LeaderId: 1\nHighWatermark: 10\n"));
        FakeExchange got = act("migration_verify");
        JSONArray checks = json(got).optJSONArray("checks");
        check("200 with its rows (" + said(got) + ")", got.status == 200 && clean(got) && json(got).optBoolean("success") && checks != null);
        check("  the storage: version=1 and its cluster", "ok|version=1, cluster.id kmc-cluster".equals(row(checks, tr("server.kafka.verify.storage"))));
        check("  the ports: the broker and the controller up, Connect down", row(checks, tr("server.kafka.verify.broker")).startsWith("ok|")
                && row(checks, tr("server.kafka.check.controllerPort")).startsWith("ok|") && row(checks, tr("server.kafka.check.connectPort")).startsWith("fail|"));
        check("  the quorum, asked with the panel's client file: " + row(checks, "Quorum KRaft"), row(checks, "Quorum KRaft") != null
                && row(checks, "Quorum KRaft").startsWith("ok|LeaderId: 1") && commands.equals(List.of(String.join(" ", quorum))));
        Files.writeString(meta, "version=0\n");
        up.put("kafka", false);
        commands.clear();
        got = act("migration_verify");
        checks = json(got).optJSONArray("checks");
        check("another version, Kafka down: said, no quorum asked", ("fail|" + tr("server.kafka.verify.expected", Map.of("version", "0")))
                .equals(row(checks, tr("server.kafka.verify.storage"))) && row(checks, "Quorum KRaft") == null && commands.isEmpty());
        Files.delete(meta);
        got = act("migration_verify");
        check("  no meta.properties: said as absent", ("fail|" + tr("server.kafka.verify.expected", Map.of("version", tr("server.kafka.verify.absent"))))
                .equals(row(json(got).optJSONArray("checks"), tr("server.kafka.verify.storage"))));
    }

    static void sources() throws Exception {
        OUT.println("== The sources ==");
        Path dir = Path.of("src/main/java/org/daemoxcp/web/handlers/kafka");
        if (!Files.exists(dir.resolve("KafkaMigrationChecks.java"))) {
            OUT.println("  (no sources here: skipped)");
            return;
        }
        String checks = Files.readString(dir.resolve("KafkaMigrationChecks.java"));
        String maintenance = Files.readString(dir.resolve("KafkaMaintenance.java"));
        String migration = Files.readString(dir.resolve("KafkaMigration.java"));
        int a = migration.indexOf("static String currentConnectCompression()");
        String compression = a < 0 ? "" : migration.substring(a, migration.indexOf("\n    }\n", a));
        check("no shell in the checks, the latest backup and the compression read (until 06/12/2026 df, pkg, grep, sysrc,"
                + " sysctl, ls and cat through sh -c)", !checks.contains("KafkaApi.sh(") && !checks.contains("executeCommand")
                && !maintenance.contains("KafkaApi.sh(") && !compression.isEmpty() && !compression.contains("KafkaApi.sh("));
        check("an exception's words only in the panel's log, never in an answer", !checks.contains("getMessage()"));
    }
}
