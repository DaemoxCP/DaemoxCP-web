package org.daemoxcp.web.handlers.kafka;

import com.sun.net.httpserver.HttpServer;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.system.KafkaOperation;
import org.daemoxcp.web.system.PackageQueue;
import org.daemoxcp.web.util.Shell;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The move to KRaft (/kafka_api: migration_backup, migration_lock_packages, migration_set_compression,
 * migration_restore_connectors, migration_start, and kafka_job_status) in the pages' shape (PAGES-SHAPE.md section 7),
 * with the real handler and, of this run, the commands (each one recorded), the system's files under a folder of its
 * own, a Kafka Connect that answers on a port of its own, the time a backup is named by, the installation script the
 * move runs and the turning on of Kafka's password: the VM's Kafka, packages and files are never touched.
 *
 * <p>A backup is made whole or not at all, in a folder and files only root opens, Connect's words saved as they came,
 * links never followed; the lock, the compression and the restore refuse a value that is not one (400) and say what
 * they could not do; the move refuses a backup that lacks a connector Connect has now; every action that changes
 * something writes its audit line. Until 06/12/2026 a Connect that did not answer made a backup "with no connector",
 * which the move then relied on; date, install, tar, cp, sysrc, pkg, ls, rm, printf and sed went through sh -c; the
 * restore replaced "2147483647" anywhere in the file, a password too; a job no longer known was asked about for ever.
 *
 * <p>As root on the VM. Prints ALL GREEN, exit 1 otherwise.
 */
public class KafkaMigrationTest {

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

    static boolean clean(FakeExchange ex) {
        String type = ex.responseHeaders.getFirst("Content-Type");
        return type != null && type.equalsIgnoreCase("application/json; charset=utf-8")
                && "no-store".equals(ex.responseHeaders.getFirst("Cache-Control"));
    }

    static boolean refused(FakeExchange ex, int status, String text) {
        JSONObject j = json(ex);
        return ex.status == status && clean(ex) && j.length() == 2 && !j.optBoolean("success", true) && text.equals(j.optString("error"));
    }

    /** Refused with the steps it ran: success false, its reason, and its output. */
    static boolean refusedWithSteps(FakeExchange ex, int status, String text) {
        JSONObject j = json(ex);
        return ex.status == status && clean(ex) && j.length() == 3 && !j.optBoolean("success", true) && text.equals(j.optString("error"))
                && !j.optString("output").isEmpty();
    }

    static String said(FakeExchange ex) {
        String t = ex.text();
        return ex.status + " " + (t.length() > 300 ? t.substring(0, 300) + "..." : t);
    }

    static String tr(String key) { return I18n.tr(key); }

    static String tr(String key, Map<String, Object> values) { return I18n.tr(key, values); }

    static int lines(String action) throws Exception {
        return FakeExchange.audit(action).size();
    }

    static String lastLine(String action) throws Exception {
        List<String> all = FakeExchange.audit(action);
        return all.isEmpty() ? "" : all.getLast();
    }

    static String mode(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    static List<String> names(Path folder) throws Exception {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var s = Files.list(folder)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    // What this run answers: the commands, Kafka Connect (its list, each connector's configuration, what it says to a
    // creation), the measure, the free space.
    static final List<String> commands = new ArrayList<>();
    static final Map<String, Shell.Result> answers = new HashMap<>();
    static boolean tarFails;
    static volatile int listStatus = 200;
    static volatile String list = "[]";
    static volatile boolean down;
    static final Map<String, String> configs = new ConcurrentHashMap<>();
    static final Map<String, Integer> createStatus = new ConcurrentHashMap<>();
    static final List<JSONObject> created = java.util.Collections.synchronizedList(new ArrayList<>());
    static int authCalls;

    static Shell.Result fakeRun(List<String> cmd) {
        String line = String.join(" ", cmd);
        commands.add(line);
        if (cmd.get(0).equals("/usr/bin/tar")) {
            if (tarFails) return new Shell.Result(1, "tar: no", false, cmd);
            try { Files.writeString(Path.of(cmd.get(2)), "AN ARCHIVE"); } catch (Exception e) { return new Shell.Result(1, "", false, cmd); }
            return result("");
        }
        Shell.Result r = answers.get(line);
        return r != null ? r : new Shell.Result(1, "", false, cmd);
    }

    static Shell.Result result(String output) {
        return new Shell.Result(0, output, false, List.of());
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
        // Before any action: a fault that let a refusal of the move through would otherwise run the real installation
        // script, which empties Kafka's storage (until 06/12/2026 set only before the move's own checks).
        KafkaMigration.install = List.of("/usr/bin/false");
        KafkaUpgrade.upgrade = List.of("/usr/bin/false");
        FakeExchange.cookie = prefix + "=" + sid;
        csrf = Main.sessionsManager.getCsrfToken(sid);

        HttpServer connect = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        connect.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            int status = 200;
            String body = "{}";
            if (down) {
                status = 503;
            } else if (ex.getRequestMethod().equals("POST") && path.equals("/connectors")) {
                JSONObject asked = new JSONObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                created.add(asked);
                status = createStatus.getOrDefault(asked.optString("name"), 201);
            } else if (path.equals("/connectors")) {
                status = listStatus;
                body = list;
            } else if (path.startsWith("/connectors/") && path.endsWith("/config")) {
                String name = path.substring("/connectors/".length(), path.length() - "/config".length());
                body = configs.get(name);
                if (body == null) { status = 404; body = "{\"error_code\":404}"; }
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        });
        connect.start();
        String realBase = org.daemoxcp.web.system.KafkaConnect.base;
        org.daemoxcp.web.system.KafkaConnect.base = "http://127.0.0.1:" + connect.getAddress().getPort();

        Path root = Files.createTempDirectory("kmt");
        Path script = Path.of(KafkaMaintenance.INSTALL_SCRIPT);
        boolean scriptWasThere = Files.exists(script);
        KafkaServices.root = root;
        KafkaServices.run = KafkaMigrationTest::fakeRun;
        KafkaServices.answers = s -> !down;
        KafkaMigrationChecks.password = () -> "kmt-password";
        KafkaMigrationChecks.measure = (pw, database) -> BigDecimal.valueOf(1024 * MB);
        KafkaMigrationChecks.freeMb = () -> 20000;
        KafkaSettings.physicalMb = () -> 8192;
        KafkaMigration.authOn = () -> { authCalls++; return true; };
        try {
            backup(root);
            lock();
            compression(root);
            restore(root);
            start(root, script, scriptWasThere);
            jobStatus();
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

    static void backup(Path root) throws Exception {
        OUT.println("== The backup before the move ==");
        Path backups = KafkaServices.file(BACKUPS);
        // root's home, as on every machine: the backups' folder is made in it.
        Files.createDirectories(backups.getParent(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        KafkaMigration.now = () -> LocalDateTime.of(2026, 12, 6, 12, 0, 0);
        String dir = BACKUPS + "/20261206-120000";
        Path folder = KafkaServices.file(dir);
        answers.put("/usr/sbin/sysrc -a", result("kafka_enable: YES\nsshd_enable: YES\nkafka_connect_enable: YES\nkafka_connect_java_opts: -Xmx2048m\n"));
        answers.put("/usr/sbin/pkg info kafka", result("kafka-4.3.1\nName           : kafka\n"));
        String configA = "{\"connector.class\":\"io.debezium.connector.mysql.MySqlConnector\",\"database.include.list\":\"db_a\",\"database.password\":\"pw-a\",\"name\":\"mysql-db_a-connector\"}";
        String configB = "{ \"name\" : \"mysql-db_b-connector\", \"database.include.list\" : \"db_b\" }";
        configs.put("mysql-db_a-connector", configA);
        configs.put("mysql-db_b-connector", configB);
        int made = lines("KAFKA_BACKUP_MADE");

        down = true;
        commands.clear();
        check("Kafka Connect down: 503, nothing made, nothing run (until 06/12/2026 a backup \"with no connector\", the move's)",
                refused(act("migration_backup"), 503, tr("server.kafka.backup.connectDown")) && !Files.exists(backups) && commands.isEmpty());
        down = false;
        list = "not a list";
        check("  Connect answering with something that is not its list: 503 likewise",
                refused(act("migration_backup"), 503, tr("server.kafka.backup.connectDown")) && !Files.exists(backups));
        list = "[\"mysql-db_a-connector\",\"a b\"]";
        check("a connector whose name the panel does not handle: 409, nothing made (it could not be put back after the move)",
                refused(act("migration_backup"), 409, tr("server.kafka.backup.oddName")) && !Files.exists(backups) && commands.isEmpty());
        list = "[\"mysql-db_a-connector\",7]";
        check("  a name that is not text: 409 likewise", refused(act("migration_backup"), 409, tr("server.kafka.backup.oddName")));

        list = "[\"mysql-db_a-connector\",\"mysql-db_gone-connector\"]";
        FakeExchange gone = act("migration_backup");
        check("a configuration Connect does not give: 500 naming the connector, no folder left, hidden or not (until 06/12/2026 \"saved empty\" and done) ("
                + said(gone) + ")", refused(gone, 500, tr("server.kafka.backup.connectorNotRead", Map.of("name", "mysql-db_gone-connector")))
                && names(backups).isEmpty() && KafkaMaintenance.latestMigrationBackup().isEmpty());
        check("  the backups' folder made only root's (rwx------): " + mode(backups), mode(backups).equals("rwx------"));

        list = "[\"mysql-db_a-connector\",\"mysql-db_b-connector\"]";
        tarFails = true;
        check("tar not ending well: 500, nothing left (until 06/12/2026 its failure was not even read)",
                refused(act("migration_backup"), 500, tr("server.kafka.backup.stepFailed", Map.of("what", "tar"))) && names(backups).isEmpty());
        tarFails = false;
        answers.remove("/usr/sbin/sysrc -a");
        check("sysrc not ending well: 500, nothing left",
                refused(act("migration_backup"), 500, tr("server.kafka.backup.stepFailed", Map.of("what", "sysrc -a"))) && names(backups).isEmpty());
        answers.put("/usr/sbin/sysrc -a", result("kafka_enable: YES\nsshd_enable: YES\nkafka_connect_enable: YES\nkafka_connect_java_opts: -Xmx2048m\n"));

        Path meta = KafkaServices.file("/var/db/kafka/meta.properties");
        Files.createDirectories(meta.getParent());
        Files.writeString(meta, "version=0\nbroker.id=1\n");
        commands.clear();
        FakeExchange ok = act("migration_backup");
        JSONObject j = json(ok);
        check("made (" + said(ok) + ")", ok.status == 200 && clean(ok) && j.optBoolean("success") && dir.equals(j.optString("dir"))
                && j.optInt("connectorsSaved", -1) == 2);
        check("  the folder named by the time, only root's (rwx------): " + names(backups) + " " + mode(folder),
                names(backups).equals(List.of("20261206-120000")) && mode(folder).equals("rwx------"));
        List<String> files = names(folder);
        check("  its files: " + files, files.equals(List.of("connector-mysql-db_a-connector.json", "connector-mysql-db_b-connector.json",
                "etc-kafka.tgz", "meta.properties.before", "pkg.before", "sysrc.before")));
        boolean rootOnly = true;
        for (String f : files) rootOnly &= mode(folder.resolve(f)).equals("rw-------");
        check("  every file only root's (rw-------): they hold the connectors' passwords", rootOnly);
        check("  each connector's configuration as Connect gave it", Files.readString(folder.resolve("connector-mysql-db_a-connector.json")).equals(configA)
                && Files.readString(folder.resolve("connector-mysql-db_b-connector.json")).equals(configB));
        check("  meta.properties, the rc.conf values of Kafka's only, the package's description",
                Files.readString(folder.resolve("meta.properties.before")).equals("version=0\nbroker.id=1\n")
                && Files.readString(folder.resolve("sysrc.before")).equals("kafka_enable: YES\nkafka_connect_enable: YES\nkafka_connect_java_opts: -Xmx2048m\n")
                && Files.readString(folder.resolve("pkg.before")).equals("kafka-4.3.1\nName           : kafka"));
        String tar = commands.stream().filter(c -> c.startsWith("/usr/bin/tar ")).findFirst().orElse("");
        check("  tar with its arguments apart, the members as before (usr/local/etc/kafka), written in a hidden folder first: " + tar,
                tar.matches("/usr/bin/tar -czf \\Q" + backups + "\\E/\\.20261206-120000\\.[^/ ]+/etc-kafka\\.tgz -C / usr/local/etc/kafka"));
        check("  the commands, none through a shell: " + commands, commands.size() == 3 && commands.contains("/usr/sbin/sysrc -a")
                && commands.contains("/usr/sbin/pkg info kafka") && commands.stream().noneMatch(c -> c.contains("sh -c")));
        check("  the page told the folder, each connector saved and the files", j.optString("output").contains(tr("server.kafka.backup.folder", Map.of("dir", dir)))
                && j.optString("output").contains(tr("server.kafka.backup.saved", Map.of("name", "mysql-db_a-connector", "size", configA.length())))
                && j.optString("output").contains("sysrc.before ("));
        check("  its audit line: " + lastLine("KAFKA_BACKUP_MADE"), lines("KAFKA_BACKUP_MADE") == made + 1
                && lastLine("KAFKA_BACKUP_MADE").equals("Admin|" + dir + " connectors=2|" + FakeExchange.IP));
        check("  the latest backup: " + KafkaMaintenance.latestMigrationBackup(), dir.equals(KafkaMaintenance.latestMigrationBackup()));

        check("again in the same second: 409, the backup there left as it was",
                refused(act("migration_backup"), 409, tr("server.kafka.backup.exists")) && names(backups).equals(List.of("20261206-120000"))
                && Files.readString(folder.resolve("connector-mysql-db_a-connector.json")).equals(configA));

        // kafka's folder: meta.properties a link to a file of root's is never followed.
        Path secret = root.resolve("secret");
        Files.writeString(secret, "ROOT'S SECRET");
        Files.delete(meta);
        Files.createSymbolicLink(meta, secret);
        list = "[]";
        KafkaMigration.now = () -> LocalDateTime.of(2026, 12, 6, 12, 5, 0);
        FakeExchange linked = act("migration_backup");
        Path second = KafkaServices.file(BACKUPS + "/20261206-120500");
        check("no connector, and meta.properties a link: made, said as such, the link not followed (" + said(linked) + ")",
                linked.status == 200 && json(linked).optInt("connectorsSaved", -1) == 0
                && json(linked).optString("output").contains(tr("server.kafka.backup.none"))
                && json(linked).optString("output").contains(tr("server.kafka.backup.noMeta"))
                && !Files.exists(second.resolve("meta.properties.before")));
        Files.delete(meta);

        // The backups' folder a link: nothing written where it points.
        Path elsewhere = root.resolve("elsewhere");
        Files.createDirectories(elsewhere);
        Path moved = root.resolve("backups-kept");
        Files.move(backups, moved);
        Files.createSymbolicLink(backups, elsewhere);
        KafkaMigration.now = () -> LocalDateTime.of(2026, 12, 6, 12, 10, 0);
        check("the backups' folder a link: 500, nothing written where it points",
                refused(act("migration_backup"), 500, tr("server.kafka.backup.cannotCreate", Map.of("dir", BACKUPS + "/20261206-121000")))
                && names(elsewhere).isEmpty());
        Files.delete(backups);
        Files.move(moved, backups);

        KafkaOperation.take("kmt-other", "something else on Kafka");
        FakeExchange busy;
        try {
            busy = act("migration_backup");
        } finally {
            KafkaOperation.release("kmt-other");
        }
        check("another operation on Kafka running: 409 naming it (until 06/12/2026 a backup took no turn) (" + said(busy) + ")",
                busy.status == 409 && json(busy).optString("error").contains("something else on Kafka"));
        // The backup of 12:05 holds no connector: the one of 12:00 is the move's.
        Files.walk(second).sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }

    static void lock() throws Exception {
        OUT.println("== Kafka's package locked ==");
        commands.clear();
        for (Object v : new Object[] { null, "yes", 1, JSONObject.NULL })
            check("lock " + v + ": 400, nothing run", refused(act("migration_lock_packages", "lock", v), 400, tr("server.kafka.lock.notOne")) && commands.isEmpty());
        check("the package not installed: 409, no lock tried",
                refused(act("migration_lock_packages", "lock", true), 409, tr("server.kafka.lock.noPackage"))
                && commands.equals(List.of("/usr/sbin/pkg info -e kafka")));
        answers.put("/usr/sbin/pkg info -e kafka", result(""));
        answers.put("/usr/sbin/pkg lock -y kafka", result("Locking kafka-4.3.1"));
        answers.put("/usr/sbin/pkg lock -l", result("Currently locked packages:\nkafka-4.3.1\n"));
        int locked = lines("KAFKA_PACKAGE_LOCKED");
        commands.clear();
        FakeExchange on = act("migration_lock_packages", "lock", true);
        check("locked: 200, the step's output, the state read again (" + said(on) + ")", on.status == 200 && json(on).optBoolean("success")
                && json(on).optBoolean("locked") && json(on).optString("output").contains("Locking kafka-4.3.1")
                && commands.contains("/usr/sbin/pkg lock -y kafka"));
        check("  its audit line", lines("KAFKA_PACKAGE_LOCKED") == locked + 1 && lastLine("KAFKA_PACKAGE_LOCKED").equals("Admin|kafka|" + FakeExchange.IP));
        answers.put("/usr/sbin/pkg lock -l", result("Currently locked packages:\nkafkacat-1.7.0\nlibrdkafka-2.16.0\n"));
        FakeExchange notOn = act("migration_lock_packages", "lock", true);
        check("pkg said it locked, but kafka is not among the locked (kafkacat is not kafka): 500 with the step (" + said(notOn) + ")",
                refusedWithSteps(notOn, 500, tr("server.kafka.lock.unchanged")) && lines("KAFKA_PACKAGE_LOCKED") == locked + 1);
        answers.put("/usr/sbin/pkg unlock -y kafka", result("Unlocking kafka-4.3.1"));
        int unlocked = lines("KAFKA_PACKAGE_UNLOCKED");
        FakeExchange off = act("migration_lock_packages", "lock", false);
        check("unlocked: 200, locked false, its audit line", off.status == 200 && json(off).optBoolean("success") && json(off).has("locked")
                && !json(off).optBoolean("locked", true) && lines("KAFKA_PACKAGE_UNLOCKED") == unlocked + 1);
        PackageQueue.take("kmt-packages", "a test's packages");
        FakeExchange busy;
        try {
            commands.clear();
            busy = act("migration_lock_packages", "lock", true);
        } finally {
            PackageQueue.release("kmt-packages");
        }
        check("the packages' turn taken: 409 naming who has it, nothing run (" + said(busy) + ")",
                busy.status == 409 && json(busy).optString("error").contains("a test's packages") && commands.isEmpty());
    }

    static void compression(Path root) throws Exception {
        OUT.println("== Kafka Connect's compression ==");
        for (Object v : new Object[] { null, 5, "LZ4", "lz4;id", " lz4", "none", JSONObject.NULL })
            check("type " + v + ": 400", refused(act("migration_set_compression", "type", v), 400, tr("server.kafka.compression.badType")));
        Path etc = KafkaServices.file("/usr/local/etc/kafka");
        check("no Kafka (its folder not there): 409, nothing made", refused(act("migration_set_compression", "type", "lz4"), 409,
                tr("server.kafka.compression.noKafka")) && !Files.exists(etc));
        Files.createDirectories(etc);
        Path chosen = etc.resolve("panel-compression"), live = etc.resolve("connect-distributed.properties");
        Files.writeString(live, "group.id=connect\nproducer.compression.type=snappy\n  producer.compression.type : gzip\nproducer.compression.type zstd\nrest.port=8083\n");
        Files.setPosixFilePermissions(live, PosixFilePermissions.fromString("rw-r-----"));
        int set = lines("KAFKA_COMPRESSION_SET");
        FakeExchange lz4 = act("migration_set_compression", "type", "lz4");
        check("lz4: 200, said (" + said(lz4) + ")", lz4.status == 200 && json(lz4).optBoolean("success") && "lz4".equals(json(lz4).optString("compression"))
                && tr("server.kafka.compression.set", Map.of("type", "lz4")).equals(json(lz4).optString("output")));
        check("  the panel's choice written (rw-r--r--, install_kafka.sh reads it as root)", Files.readString(chosen).equals("lz4\n")
                && mode(chosen).equals("rw-r--r--"));
        check("  Connect's file: every line that set it gone, however written, one at the end; its mode kept (" + Files.readString(live).replace("\n", "|") + ")",
                Files.readString(live).equals("group.id=connect\nrest.port=8083\nproducer.compression.type=lz4\n") && mode(live).equals("rw-r-----"));
        check("  read back as the compression in use", "lz4".equals(KafkaMigration.currentConnectCompression()));
        check("  its audit line", lines("KAFKA_COMPRESSION_SET") == set + 1 && lastLine("KAFKA_COMPRESSION_SET").equals("Admin|lz4|" + FakeExchange.IP));
        FakeExchange none = act("migration_set_compression", "type", "");
        check("none: the choice removed, Connect's file without the line",
                none.status == 200 && !Files.exists(chosen) && Files.readString(live).equals("group.id=connect\nrest.port=8083\n")
                && lastLine("KAFKA_COMPRESSION_SET").equals("Admin|none|" + FakeExchange.IP));
        Path outside = root.resolve("outside");
        Files.writeString(outside, "NOT KAFKA'S\n");
        Files.createSymbolicLink(chosen, outside);
        Files.move(live, etc.resolve("connect-real.properties"));
        Files.createSymbolicLink(live, outside);
        FakeExchange links = act("migration_set_compression", "type", "zstd");
        check("both files links: the choice a file of its own in the link's place, Connect's link left alone, what they point to untouched ("
                + said(links) + ")", links.status == 200 && Files.isRegularFile(chosen, LinkOption.NOFOLLOW_LINKS)
                && Files.readString(chosen).equals("zstd\n") && Files.isSymbolicLink(live) && Files.readString(outside).equals("NOT KAFKA'S\n"));
        Files.delete(live);
        Files.move(etc.resolve("connect-real.properties"), live);
        Files.delete(chosen);
        KafkaOperation.take("kmt-other", "something else on Kafka");
        FakeExchange busy;
        try {
            busy = act("migration_set_compression", "type", "gzip");
        } finally {
            KafkaOperation.release("kmt-other");
        }
        check("another operation on Kafka running: 409, nothing written", busy.status == 409 && !Files.exists(chosen));
    }

    static void restore(Path root) throws Exception {
        OUT.println("== The connectors put back ==");
        String dir = BACKUPS + "/20261206-120000";
        for (Object v : new Object[] { 5, "../etc", BACKUPS + "/20261206-1200", BACKUPS + "/20261206-120000;id", BACKUPS + "/../20261206-120000", "/tmp/20261206-120000" })
            check("dir " + v + ": 400", refused(act("migration_restore_connectors", "dir", v), 400, tr("server.kafka.restore.badPath")));
        check("a backup named well that is not there: 404",
                refused(act("migration_restore_connectors", "dir", BACKUPS + "/20250101-000000"), 404, tr("server.kafka.restore.notThere")));
        down = true;
        check("Kafka Connect down: 503", refused(act("migration_restore_connectors"), 503, tr("server.kafka.connect.noAnswer8083")));
        down = false;

        Path folder = KafkaServices.file(BACKUPS + "/20261207-090000");
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("connector-mysql-db_link-connector.json.txt"), "{}");
        Path elsewhere = root.resolve("a-config.json");
        Files.writeString(elsewhere, "{\"connector.class\":\"x\"}");
        Files.createSymbolicLink(folder.resolve("connector-mysql-db_link-connector.json"), elsewhere);
        check("the latest backup with no file of a connector's (a link is none): 404",
                refused(act("migration_restore_connectors"), 404, tr("server.kafka.restore.noFiles", Map.of("dir", BACKUPS + "/20261207-090000"))));
        Files.walk(folder).sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());

        Path bk = KafkaServices.file(dir);
        Files.writeString(bk.resolve("connector-mysql-db_a-connector.json"), "{\"connector.class\":\"io.debezium.connector.mysql.MySqlConnector\","
                + "\"database.password\":\"2147483647\",\"producer.override.max.request.size\":\"2147483647\","
                + "\"producer.override.buffer.memory\":\"2147483647\",\"snapshot.fetch.size\":\"2147483647\",\"name\":\"mysql-db_a-connector\"}");
        Files.writeString(bk.resolve("connector-x y.json"), "{}");
        Files.writeString(bk.resolve("connector-mysql-db_c-connector.json"), "not json");
        Files.writeString(bk.resolve("connector-mysql-db_d-connector.json"), "{\"name\":\"mysql-db_e-connector\"}");
        createStatus.put("mysql-db_b-connector", 409);
        created.clear();
        int restored = lines("KAFKA_CONNECTORS_RESTORED");
        FakeExchange some = act("migration_restore_connectors");
        String out = json(some).optString("output");
        check("three files that cannot be a connector's: 500 with the steps, the others made (" + said(some) + ")",
                refusedWithSteps(some, 500, tr("server.kafka.restore.someFailed", Map.of("n", 3))));
        check("  each said: made, already there, skipped, not JSON, another name",
                out.contains(tr("server.w.kafka.recreated", Map.of("name", "mysql-db_a-connector")))
                && out.contains(tr("server.kafka.restore.already", Map.of("name", "mysql-db_b-connector")))
                && out.contains(tr("server.kafka.restore.skipped")) && out.contains(tr("server.kafka.restore.notJson", Map.of("name", "mysql-db_c-connector")))
                && out.contains(tr("server.kafka.restore.otherName", Map.of("name", "mysql-db_d-connector"))));
        JSONObject a = created.stream().filter(c -> c.optString("name").equals("mysql-db_a-connector")).findFirst().orElse(new JSONObject());
        JSONObject config = a.optJSONObject("config");
        check("  sent to Connect: its name and its configuration, the two producer values out of scale made the panel's, nothing else "
                + "(until 06/12/2026 every \"2147483647\" in the file, a password too): " + a, config != null
                && "20971520".equals(config.optString("producer.override.max.request.size"))
                && "41943040".equals(config.optString("producer.override.buffer.memory"))
                && "2147483647".equals(config.optString("database.password")) && "2147483647".equals(config.optString("snapshot.fetch.size"))
                && out.contains(tr("server.kafka.restore.fixed", Map.of("name", "mysql-db_a-connector"))));
        check("  only those two sent: " + created.size(), created.size() == 2);
        check("  its audit line: " + lastLine("KAFKA_CONNECTORS_RESTORED"), lines("KAFKA_CONNECTORS_RESTORED") == restored + 1
                && lastLine("KAFKA_CONNECTORS_RESTORED").equals("Admin|" + dir + " restored=1 already=1 failed=3|" + FakeExchange.IP));
        Files.delete(bk.resolve("connector-x y.json"));
        Files.delete(bk.resolve("connector-mysql-db_c-connector.json"));
        Files.delete(bk.resolve("connector-mysql-db_d-connector.json"));
        createStatus.put("mysql-db_a-connector", 409);
        createStatus.remove("mysql-db_b-connector");
        FakeExchange all = act("migration_restore_connectors", "dir", dir);
        check("all made or there: 200 with the counts (" + said(all) + ")", all.status == 200 && json(all).optBoolean("success")
                && json(all).optInt("restored", -1) == 1 && json(all).optInt("already", -1) == 1);
        createStatus.clear();
        Files.writeString(bk.resolve("connector-mysql-db_a-connector.json"), configs.get("mysql-db_a-connector"));
        KafkaOperation.take("kmt-other", "something else on Kafka");
        FakeExchange busy;
        try {
            created.clear();
            busy = act("migration_restore_connectors");
        } finally {
            KafkaOperation.release("kmt-other");
        }
        check("another operation on Kafka running: 409, nothing sent", busy.status == 409 && created.isEmpty());
    }

    static void start(Path root, Path script, boolean scriptWasThere) throws Exception {
        OUT.println("== The move ==");
        // The checks before the move, none blocking: Kafka 3, its package, the space, the script, the connectors, the
        // backup, Connect's heap.
        answers.put("/usr/sbin/pkg query %v kafka", result("3.9.0\n"));
        answers.put("/usr/sbin/sysrc -n kafka_connect_java_opts", result("-Xms2048m -Xmx2048m\n"));
        if (!scriptWasThere) {
            Files.createDirectories(script.getParent());
            Files.writeString(script, "cat > \"$CFG\" <<EOF\nprocess.roles=broker,controller\nEOF\n");
        }
        Path job = root.resolve("install-test.sh");
        Files.writeString(job, "echo '[1/9] packages'\necho \"reset=$KAFKA_RESET_DATA\"\necho '[5/9] storage'\nexit 0\n");
        KafkaMigration.install = List.of("/bin/sh", job.toString());
        String bk = BACKUPS + "/20261206-120000";
        list = "[\"mysql-db_a-connector\",\"mysql-db_b-connector\"]";

        for (Object v : new Object[] { null, "migrate", "MIGRATE ", 1 })
            check("confirm " + v + ": 400", refused(act("migration_start", "confirm", v), 400, tr("server.common.confirmMissing")));
        down = true;
        check("Kafka Connect down: 503 (its connectors cannot be checked against the backup)",
                refused(act("migration_start", "confirm", "MIGRATE"), 503, tr("server.kafka.backup.connectDown")));
        down = false;
        list = "[\"mysql-db_a-connector\",\"mysql-db_b-connector\",\"mysql-db_new-connector\"]";
        check("a connector made after the latest backup: 409 naming it (until 06/12/2026 any backup, however old, would do)",
                refused(act("migration_start", "confirm", "MIGRATE"), 409, tr("server.kafka.mig.backupMissing",
                        Map.of("dir", bk, "list", "mysql-db_new-connector"))));
        list = "[\"mysql-db_a-connector\",\"bad name\"]";
        check("  a connector whose name the panel does not handle: 409, said as ?",
                refused(act("migration_start", "confirm", "MIGRATE"), 409, tr("server.kafka.mig.backupMissing", Map.of("dir", bk, "list", "?"))));
        list = "[\"mysql-db_a-connector\",\"mysql-db_b-connector\"]";
        answers.remove("/usr/sbin/sysrc -n kafka_connect_java_opts");
        FakeExchange blocked = act("migration_start", "confirm", "MIGRATE");
        check("a blocking check (Connect's heap not set): 409 naming it (" + said(blocked) + ")", blocked.status == 409
                && json(blocked).optString("error").startsWith(tr("server.kafka.preflightBlocking", Map.of("list", "")))
                && json(blocked).optString("error").contains(tr("server.kafka.mig.heap")));
        answers.put("/usr/sbin/sysrc -n kafka_connect_java_opts", result("-Xms2048m -Xmx2048m\n"));
        down = true;
        FakeExchange preflight = act("migration_preflight");
        down = false;
        String row = "";
        var checks = json(preflight).optJSONArray("checks");
        for (int i = 0; checks != null && i < checks.length(); i++)
            if (checks.getJSONObject(i).optString("name").equals(tr("server.kafka.mig.connectors")))
                row = checks.getJSONObject(i).optString("status") + "|" + checks.getJSONObject(i).optString("detail");
        check("the checks with Connect down: its connectors' row fails, never \"no connector\" (" + row + ")",
                row.equals("fail|" + tr("server.kafka.mig.connectDown")));

        PackageQueue.take("kmt-packages", "a test's packages");
        int jobs = KafkaJobRegistry.kafkaJobs.size();
        FakeExchange busy;
        try {
            busy = act("migration_start", "confirm", "MIGRATE");
        } finally {
            PackageQueue.release("kmt-packages");
        }
        check("the packages' turn taken: 409 naming who has it, no job (" + said(busy) + ")", busy.status == 409
                && json(busy).optString("error").contains("a test's packages") && KafkaJobRegistry.kafkaJobs.size() == jobs);
        check("  Kafka's turn released", KafkaOperation.holder() == null);

        int started = lines("KAFKA_MIGRATION_STARTED");
        FakeExchange go = act("migration_start", "confirm", "MIGRATE");
        String id = json(go).optString("jobId");
        check("started: 200, its job, the backup it relies on (" + said(go) + ")", go.status == 200 && json(go).optBoolean("success")
                && id.startsWith("kafka-migration-") && bk.equals(json(go).optString("backupDir")));
        check("  its audit line", lines("KAFKA_MIGRATION_STARTED") == started + 1
                && lastLine("KAFKA_MIGRATION_STARTED").equals("Admin|" + bk + "|" + FakeExchange.IP));
        JSONObject state = until(id);
        String log = state.optString("consoleLog");
        check("  the job ended well, the script's lines in its log, told to empty the storage, Kafka's password turned on once ("
                + state.optString("status") + ")", "completed".equals(state.optString("status")) && log.contains("[5/9] storage")
                && log.contains("reset=1") && log.contains(tr("server.kafka.auth.on")) && authCalls == 1 && state.optInt("progressPercent") == 100);
        check("  Kafka's turn and the packages' released at its end", KafkaOperation.holder() == null && PackageQueue.holder() == null);

        Files.writeString(job, "echo '[1/9] packages'\nexit 3\n");
        FakeExchange bad = act("migration_start", "confirm", "MIGRATE");
        state = until(json(bad).optString("jobId"));
        check("the script ending with 3: the job's error says so, the password not turned on (" + state.optString("errorMessage") + ")",
                "error".equals(state.optString("status")) && tr("server.kafka.up.scriptExit", Map.of("code", 3)).equals(state.optString("errorMessage"))
                && authCalls == 1);
    }

    /**
     * A job's state once it has ended (at most 20 seconds), and its thread with it: the turns are released just after
     * the job says it has ended, so they are waited for too (at most 5 seconds more), and read by the checks.
     */
    static JSONObject until(String id) throws Exception {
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

    static void jobStatus() throws Exception {
        OUT.println("== A job's state ==");
        for (Object v : new Object[] { null, "", 5, JSONObject.NULL })
            check("jobId " + v + ": 400", refused(act("kafka_job_status", "jobId", v), 400, tr("server.kafka.job.idRequired")));
        check("a job not known: 404, so that the page stops asking (until 06/12/2026 200 and asked for ever)",
                refused(act("kafka_job_status", "jobId", "kafka-migration-1"), 404, tr("server.kafka.job.notFound")));
    }

    static void sources() throws Exception {
        OUT.println("== In the sources ==");
        String migration = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/KafkaMigration.java"));
        for (String gone : List.of("executeCommand", "KafkaApi.sh(", "runServiceStep", "\"sh\"", "\"-c\"", "optString(", "optBoolean(", ".replace(\"\\\"2147483647"))
            check("KafkaMigration without " + gone, !migration.contains(gone));
        String jobs = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/KafkaJobs.java"));
        check("the job's state without optString(\"jobId\"", !jobs.contains("optString(\"jobId\""));
        String js = Files.readString(Path.of("src/main/resources/assets/pages/kafka.js"));
        check("the page stops asking about a job it is refused (both pollers)", js.split("if \\(jobNotFollowed\\(s, el\\)\\) return;", -1).length == 3);
    }
}
