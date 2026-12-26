package org.daemoxcp.web.handlers.kafka;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.system.KafkaOperation;
import org.daemoxcp.web.util.Shell;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Kafka's services (/kafka_api: status, start_all, stop_all, diagnostics, health_check, repair, clear_logs) in the
 * pages' shape (PAGES-SHAPE.md section 7), with the real handler and, of this run, the commands (each one recorded, the
 * services coming up and going down as the real ones do), the ports, the system's files under a folder of its own, the
 * logs: the VM's Kafka, its rc.conf, its logs and its health history are never touched. A service asked for that is not
 * one refused (400); the services started in order (Kafka, then Connect once Kafka answers) and stopped in the other;
 * a start, a stop or a repair that does not end as asked answers 500 with its reason and its steps; the three take
 * Kafka's turn, and they and the emptying of the logs write an audit line; the health check reads the files in Java and
 * never follows kafka's links. Until 06/12/2026 every command went through sh -c, a refusal was 200 with success false,
 * Connect was started five seconds after Kafka whether Kafka answered or not, no action took the turn or had a line, the
 * repair said "everything running" after eight seconds without waiting, and two dead actions (start, stop) answered.
 *
 * <p>As root on the VM (the logs' part reads as kafka). Prints ALL GREEN, exit 1 otherwise.
 */
public class KafkaServicesTest {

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

    /** A refusal with only its reason. */
    static boolean refused(FakeExchange ex, int status, String text) {
        JSONObject j = json(ex);
        return ex.status == status && clean(ex) && j.length() == 2 && !j.optBoolean("success", true) && text.equals(j.optString("error"));
    }

    /** A refusal with its reason and the steps that ran. */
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

    static String hash(Path f) throws Exception {
        return Files.exists(f) ? HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f))) : "none";
    }

    // The services of this run: which answer on their port, whether each one comes up when started and goes down when
    // stopped, and after how many looks Connect answers once started.
    static final Map<String, Boolean> up = new HashMap<>();
    static boolean kafkaStarts, connectStarts, kafkaStops, connectStops;
    static int connectLooksLate;
    // The commands asked, in order, and the answers given to some of them (the others end well, saying nothing).
    static final List<String> commands = new ArrayList<>();
    static final Map<String, Shell.Result> answers = new HashMap<>();

    static Shell.Result fakeRun(List<String> cmd) {
        String line = String.join(" ", cmd);
        commands.add(line);
        switch (line) {
            case "/usr/sbin/service kafka start" -> { if (kafkaStarts) { up.put("kafka", true); up.put("controller", true); } }
            case "/usr/sbin/service kafka_connect start" -> { if (connectStarts && connectLooksLate == 0) up.put("connect", true); }
            case "/usr/sbin/service kafka stop" -> { if (kafkaStops) { up.put("kafka", false); up.put("controller", false); } }
            case "/usr/sbin/service kafka_connect stop" -> { if (connectStops) up.put("connect", false); }
            default -> { }
        }
        Shell.Result r = answers.get(line);
        return r != null ? r : new Shell.Result(0, "", false, cmd);
    }

    static boolean fakeAnswers(String service) {
        if ("connect".equals(service) && connectStarts && connectLooksLate > 0 && commands.contains("/usr/sbin/service kafka_connect start")) {
            if (--connectLooksLate == 0) up.put("connect", true);
        }
        return up.getOrDefault(service, false);
    }

    static void reset(boolean kafka, boolean controller, boolean connect) {
        up.clear();
        up.put("kafka", kafka);
        up.put("controller", controller);
        up.put("connect", connect);
        kafkaStarts = connectStarts = kafkaStops = connectStops = true;
        connectLooksLate = 0;
        commands.clear();
        answers.clear();
    }

    static Shell.Result result(int exit, String output) {
        return new Shell.Result(exit, output, false, List.of());
    }

    static int lines(String action) throws Exception {
        return FakeExchange.audit(action).size();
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

        Path root = Files.createTempDirectory("kss");
        Path realHistory = Path.of(KafkaServices.HEALTH_LOG);
        String realHistoryBefore = hash(realHistory);
        KafkaServices.root = root;
        KafkaServices.run = KafkaServicesTest::fakeRun;
        KafkaServices.answers = KafkaServicesTest::fakeAnswers;
        KafkaServices.logs = () -> "THE LOGS OF THIS RUN";
        KafkaServices.looks = 4;
        KafkaServices.lookEveryMs = 1;
        try {
            status();
            start();
            stop();
            repair();
            health(root);
            logs();
            dead();
            check("the VM's own health history never written (" + realHistory + ")", hash(realHistory).equals(realHistoryBefore));
            sources();
        } finally {
            try (var walk = Files.walk(root)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void status() throws Exception {
        OUT.println("== The state of each service ==");
        reset(true, true, false);
        boolean right = true;
        StringBuilder seen = new StringBuilder();
        for (String s : List.of("controller", "kafka", "connect")) {
            FakeExchange r = act("status", "service", s);
            seen.append(' ').append(s).append('=').append(said(r));
            right &= r.status == 200 && clean(r) && json(r).optBoolean("success") && json(r).optBoolean("running") == up.get(s);
        }
        check("each of the three: 200 with whether it answers on its port (" + seen + ")", right);
        String notOne = tr("server.kafka.svc.notOne");
        Object[] bad = { null, "", "zookeeper", "KAFKA", " kafka", "kafka ", 5, true, new JSONArray().put("kafka") };
        boolean allRefused = true;
        StringBuilder which = new StringBuilder();
        for (Object b : bad) {
            FakeExchange r = act("status", "service", b);
            if (!refused(r, 400, notOne)) { allRefused = false; which.append(" [").append(b).append("] ").append(said(r)); }
        }
        check("none, empty, another name, another case, spaces, a number, true, a list: 400, said (until 06/12/2026 200,"
                + " \"not running\")" + which, allRefused);
        check("  no command run for any of them", commands.isEmpty());
    }

    static void start() throws Exception {
        OUT.println("== Starting them ==");
        reset(false, false, false);
        int before = lines("KAFKA_STARTED");
        FakeExchange ok = act("start_all");
        String out = json(ok).optString("output");
        check("both coming up: 200 with the steps (" + said(ok) + ")", ok.status == 200 && clean(ok) && json(ok).optBoolean("success")
                && out.contains("$ /usr/sbin/service kafka start") && out.contains("$ /usr/sbin/service kafka_connect start")
                && out.contains(tr("server.kafka.svc.finalState")) && !out.contains("THE LOGS"));
        check("  in order, no shell: the pid folder kafka's, Kafka, then Connect (" + commands + ")", commands.equals(List.of(
                "/usr/bin/install -d -o kafka -g kafka -m 755 /var/run/kafka", "/usr/sbin/service kafka start", "/usr/sbin/service kafka_connect start")));
        check("  its line: " + FakeExchange.audit("KAFKA_STARTED"), lines("KAFKA_STARTED") == before + 1
                && FakeExchange.audit("KAFKA_STARTED").getLast().equals("Admin|controller=up kafka=up connect=up|" + FakeExchange.IP));
        check("  the turn free again", KafkaOperation.holder() == null);

        reset(false, false, false);
        connectLooksLate = 3;
        FakeExchange late = act("start_all");
        check("Connect answering only at its third look: awaited, 200 (until 06/12/2026 the state was read once)",
                late.status == 200 && json(late).optBoolean("success"));

        reset(false, false, false);
        kafkaStarts = false;
        FakeExchange noKafka = act("start_all");
        String said = json(noKafka).optString("output");
        check("Kafka not coming up: 500 with its reason and the steps (" + said(noKafka) + ")",
                refusedWithSteps(noKafka, 500, tr("server.kafka.svc.notStarted")));
        check("  Connect never started without it, said so, and the logs shown", !commands.contains("/usr/sbin/service kafka_connect start")
                && said.contains(tr("server.kafka.svc.connectSkipped")) && said.contains("THE LOGS OF THIS RUN"));
        check("  its line all the same: " + FakeExchange.audit("KAFKA_STARTED").getLast(),
                FakeExchange.audit("KAFKA_STARTED").getLast().equals("Admin|controller=down kafka=down connect=down|" + FakeExchange.IP));

        reset(false, false, false);
        connectStarts = false;
        FakeExchange noConnect = act("start_all");
        check("Connect not coming up: 500, both started, the logs shown (" + said(noConnect) + ")",
                refusedWithSteps(noConnect, 500, tr("server.kafka.svc.notStarted")) && commands.contains("/usr/sbin/service kafka_connect start")
                        && json(noConnect).optString("output").contains("THE LOGS OF THIS RUN"));

        reset(false, false, false);
        KafkaOperation.take("kst-other", "something else on Kafka");
        int lines = lines("KAFKA_STARTED");
        FakeExchange busy;
        try {
            busy = act("start_all");
        } finally {
            KafkaOperation.release("kst-other");
        }
        check("another operation on Kafka running: 409 naming it, nothing run, no line (until 06/12/2026 a start took no turn) ("
                + said(busy) + ")", busy.status == 409 && json(busy).optString("error").contains("something else on Kafka")
                && commands.isEmpty() && lines("KAFKA_STARTED") == lines);
    }

    static void stop() throws Exception {
        OUT.println("== Stopping them ==");
        reset(true, true, true);
        int before = lines("KAFKA_STOPPED");
        FakeExchange ok = act("stop_all");
        check("both going down: 200 with the steps (" + said(ok) + ")", ok.status == 200 && clean(ok) && json(ok).optBoolean("success")
                && json(ok).optString("output").contains("$ /usr/sbin/service kafka stop"));
        check("  Connect first, then Kafka, no shell (" + commands + ")",
                commands.equals(List.of("/usr/sbin/service kafka_connect stop", "/usr/sbin/service kafka stop")));
        check("  its line: " + FakeExchange.audit("KAFKA_STOPPED"), lines("KAFKA_STOPPED") == before + 1
                && FakeExchange.audit("KAFKA_STOPPED").getLast().equals("Admin|controller=down kafka=down connect=down|" + FakeExchange.IP));
        reset(true, true, true);
        kafkaStops = false;
        FakeExchange still = act("stop_all");
        check("Kafka still answering: 500 with its reason and the steps (" + said(still) + ")",
                refusedWithSteps(still, 500, tr("server.kafka.svc.notStopped")));
        reset(true, true, true);
        connectStops = false;
        FakeExchange connect = act("stop_all");
        check("  Connect still answering: 500 too", refusedWithSteps(connect, 500, tr("server.kafka.svc.notStopped")));
    }

    static void repair() throws Exception {
        OUT.println("== The repair ==");
        Path meta = KafkaServices.file("/var/db/kafka/meta.properties");
        Files.createDirectories(meta.getParent());
        Files.writeString(meta, "version=1\ncluster.id=kss-cluster\n");

        reset(false, false, false);
        answers.put("/usr/sbin/pkg info -e kafka", result(1, ""));
        int before = lines("KAFKA_REPAIRED");
        FakeExchange noPackage = act("repair");
        check("the package missing: 409, said, only the package asked about, no line (" + said(noPackage) + ")",
                refused(noPackage, 409, tr("server.kafka.repair.noPackage")) && commands.equals(List.of("/usr/sbin/pkg info -e kafka"))
                        && lines("KAFKA_REPAIRED") == before);

        reset(false, false, false);
        FakeExchange ok = act("repair");
        String out = json(ok).optString("output");
        check("all coming up: 200, said as such, nothing about the storage (" + said(ok) + ")", ok.status == 200 && json(ok).optBoolean("success")
                && out.contains(tr("server.kafka.repair.allUp")) && !out.contains(tr("server.kafka.repair.mustFormat")));
        check("  the rc.conf values by sysrc's own arguments, then the start in order (" + commands + ")", commands.equals(List.of(
                "/usr/sbin/pkg info -e kafka",
                "/usr/sbin/sysrc kafka_enable=YES kafka_connect_enable=YES",
                "/usr/sbin/sysrc kafka_connect_config=/usr/local/etc/kafka/connect-distributed.properties kafka_connect_standalone=NO",
                "/usr/bin/install -d -o kafka -g kafka -m 755 /var/run/kafka", "/usr/sbin/service kafka start", "/usr/sbin/service kafka_connect start")));
        check("  its line: " + FakeExchange.audit("KAFKA_REPAIRED"), lines("KAFKA_REPAIRED") == before + 1
                && FakeExchange.audit("KAFKA_REPAIRED").getLast().equals("Admin|controller=up kafka=up connect=up|" + FakeExchange.IP));

        Files.delete(meta);
        reset(false, false, false);
        kafkaStarts = false;
        FakeExchange unformatted = act("repair");
        String said = json(unformatted).optString("output");
        check("the storage not formatted, Kafka not starting: 500 with its reason, the full reset said, no command to type and none run (" + said(unformatted) + ")",
                refusedWithSteps(unformatted, 500, tr("server.kafka.repair.notUp")) && said.contains(tr("server.kafka.repair.metaMissing"))
                        && said.contains(tr("server.kafka.repair.mustFormat")) && !said.contains("kafka-storage") && commands.stream().noneMatch(c -> c.contains("kafka-storage")));

        Path secret = Files.createTempFile(KafkaServices.root, "root-only", ".properties");
        Files.writeString(secret, "version=1\ncluster.id=ROOTS-OWN\n");
        Files.createSymbolicLink(meta, secret);
        reset(false, false, false);
        FakeExchange link = act("repair");
        check("  meta.properties a link (kafka's folder): not followed, taken as missing",
                json(link).optString("output").contains(tr("server.kafka.repair.metaMissing")));
        Files.delete(meta);
        Files.writeString(meta, "version=1\ncluster.id=kss-cluster\n");
    }

    /** The health check's row named {@code name}: "status|detail", or null. */
    static String row(JSONArray checks, String name) {
        for (int i = 0; i < checks.length(); i++) {
            JSONObject c = checks.getJSONObject(i);
            if (c.optString("name").equals(name)) return c.optString("status") + "|" + c.optString("detail");
        }
        return null;
    }

    static void health(Path root) throws Exception {
        OUT.println("== The health check ==");
        for (String exe : List.of("/usr/local/etc/rc.d/kafka", "/usr/local/etc/rc.d/kafka_connect",
                "/usr/local/share/java/kafka/bin/connect-distributed.sh")) {
            Path f = KafkaServices.file(exe);
            Files.createDirectories(f.getParent());
            Files.writeString(f, "#!/bin/sh\n");
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        Path server = KafkaServices.file("/usr/local/etc/kafka/server.properties");
        Files.createDirectories(server.getParent());
        Files.writeString(server, "# KRaft\nprocess.roles=broker,controller\nnode.id=1\n");
        Files.writeString(KafkaServices.file("/usr/local/etc/kafka/connect-distributed.properties"), "group.id=connect\n");
        Files.createDirectories(KafkaServices.file("/usr/local/openjdk25"));
        Files.createDirectories(KafkaServices.file("/usr/local/openjdk21"));
        Files.createDirectories(KafkaServices.file("/var/log"));

        reset(true, true, false);
        answers.put("/usr/sbin/pkg query %v kafka", result(0, "4.1.1\n"));
        answers.put("/usr/sbin/sysrc -n kafka_enable", result(0, "YES\n"));
        answers.put("/usr/sbin/sysrc -n kafka_connect_enable", result(1, "sysrc: unknown variable 'kafka_connect_enable'\n"));
        answers.put("/usr/sbin/sysrc -n kafka_connect_config", result(0, "/usr/local/etc/kafka/connect-distributed.properties\n"));
        answers.put("/usr/sbin/sysrc -n kafka_connect_standalone", result(0, "NO\n"));
        List<String> quorum = new ArrayList<>(List.of("/usr/bin/timeout", "30", "/usr/local/share/java/kafka/bin/kafka-metadata-quorum.sh"));
        quorum.addAll(org.daemoxcp.web.system.KafkaAuth.cliArgList());
        quorum.addAll(List.of("describe", "--status"));
        answers.put(String.join(" ", quorum), result(0, "ClusterId: kss-cluster\nLeaderId: 1\n"));
        FakeExchange got = act("health_check");
        JSONArray checks = json(got).optJSONArray("checks");
        check("200 with its rows (" + (checks == null ? said(got) : checks.length() + " rows") + ")", got.status == 200 && clean(got)
                && json(got).optBoolean("success") && checks != null);
        if (checks == null) return;
        check("  the package and its version: " + row(checks, tr("server.kafka.check.version")),
                ("ok|" + tr("server.kafka.check.pkgOk")).equals(row(checks, tr("server.kafka.check.pkg")))
                        && "ok|4.1.1".equals(row(checks, tr("server.kafka.check.version"))));
        check("  the JDKs, read in Java: " + row(checks, tr("server.kafka.check.jdk")),
                "ok|/usr/local/openjdk21  /usr/local/openjdk25".equals(row(checks, tr("server.kafka.check.jdk"))));
        check("  the rc.d scripts and the launcher, executable", row(checks, tr("server.kafka.check.rcKafka")).startsWith("ok|")
                && row(checks, tr("server.kafka.check.rcConnect")).startsWith("ok|") && row(checks, "Launcher connect-distributed.sh").startsWith("ok|"));
        check("  an rc.conf value not set: said as not set, never sysrc's own words (" + row(checks, "sysrc kafka_connect_enable") + ")",
                ("warn|= " + tr("server.kafka.check.notSet")).equals(row(checks, "sysrc kafka_connect_enable"))
                        && "ok|= YES".equals(row(checks, "sysrc kafka_enable")) && "ok|= NO".equals(row(checks, "sysrc kafka_connect_standalone")));
        check("  KRaft's roles and the storage: " + row(checks, tr("server.kafka.check.storage")),
                row(checks, tr("server.kafka.check.kraftConfig")).startsWith("ok|")
                        && "ok|version=1, cluster.id kss-cluster".equals(row(checks, tr("server.kafka.check.storage"))));
        check("  the ports: controller and Kafka up, Connect down", row(checks, tr("server.kafka.check.controllerPort")).startsWith("ok|")
                && row(checks, tr("server.kafka.check.kafkaPort")).startsWith("ok|") && row(checks, tr("server.kafka.check.connectPort")).startsWith("fail|"));
        check("  the quorum asked with the panel's client file, without a shell: " + row(checks, "Quorum KRaft"),
                row(checks, "Quorum KRaft") != null && row(checks, "Quorum KRaft").startsWith("ok|") && commands.contains(String.join(" ", quorum)));
        check("  Connect down: none of its rows", row(checks, tr("server.kafka.check.auth")) == null);
        check("  no command through a shell (" + commands + ")", commands.stream().noneMatch(c -> c.startsWith("/bin/sh") || c.contains(" -c ")));
        Path history = KafkaServices.file(KafkaServices.HEALTH_LOG);
        List<String> written = Files.exists(history) ? Files.readAllLines(history) : List.of();
        check("  one line in its history, under this run's folder: " + written, written.size() == 1
                && written.get(0).matches("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} health: [0-9]+ ok, [0-9]+ warn, 1 fail \\| pkg kafka=1 \\| ports controller=1 kafka=1 connect=0"));

        Files.writeString(server, "node.id=1\n# process.roles=broker\n");
        Path meta = KafkaServices.file("/var/db/kafka/meta.properties");
        Files.writeString(meta, "version=0\ncluster.id=kss-cluster\n");
        reset(false, false, false);
        answers.put("/usr/sbin/pkg info -e kafka", result(1, ""));
        got = act("health_check");
        checks = json(got).optJSONArray("checks");
        check("no package, no roles, a storage of another version, all down: each said", checks != null
                && row(checks, tr("server.kafka.check.pkg")).startsWith("fail|") && row(checks, tr("server.kafka.check.kraftConfig")).startsWith("fail|")
                && ("fail|" + I18n.tr("server.kafka.check.metaBad", Map.of("version", "0"))).equals(row(checks, tr("server.kafka.check.storage")))
                && row(checks, "Quorum KRaft") == null);
        Files.delete(meta);
        Path secret = Files.createTempFile(root, "root-only", ".properties");
        Files.writeString(secret, "version=1\ncluster.id=ROOTS-OWN\n");
        Files.createSymbolicLink(meta, secret);
        got = act("health_check");
        checks = json(got).optJSONArray("checks");
        check("  meta.properties a link: not followed, said as missing, nothing of the file it names",
                checks != null && row(checks, tr("server.kafka.check.storage")).startsWith("fail|") && !got.text().contains("ROOTS-OWN"));
        Files.delete(meta);
        Files.writeString(meta, "version=1\ncluster.id=kss-cluster\n");
        Files.writeString(server, "process.roles=broker,controller\n");

        reset(true, true, true);
        String base = org.daemoxcp.web.system.KafkaConnect.base;
        org.daemoxcp.web.system.KafkaConnect.base = "http://127.0.0.1:9";
        try {
            got = act("health_check");
        } finally {
            org.daemoxcp.web.system.KafkaConnect.base = base;
        }
        checks = json(got).optJSONArray("checks");
        check("Connect's port open but its API not answering: its rows said as not answering (" + (checks == null ? said(got)
                : row(checks, tr("server.kafka.check.connectors"))) + ")", checks != null
                && ("warn|" + tr("server.kafka.check.noAnswer")).equals(row(checks, tr("server.kafka.check.connectors"))));
    }

    static void logs() throws Exception {
        OUT.println("== The logs ==");
        reset(true, true, true);
        FakeExchange diag = act("diagnostics");
        check("the diagnostics: 200 with the logs (" + said(diag) + ")", diag.status == 200 && clean(diag)
                && "THE LOGS OF THIS RUN".equals(json(diag).optString("output")) && commands.isEmpty());
        java.util.function.Supplier<int[]> real = KafkaServices.clear;
        try {
            KafkaServices.clear = () -> new int[] { 2, 1 };
            int before = lines("KAFKA_LOGS_CLEARED");
            FakeExchange ok = act("clear_logs");
            check("emptied: 200 with the counts (" + said(ok) + ")", ok.status == 200 && json(ok).optBoolean("success")
                    && I18n.tr("server.kafka.logs.cleared", Map.of("current", 2, "rotated", 1)).equals(json(ok).optString("output")));
            check("  its line: " + FakeExchange.audit("KAFKA_LOGS_CLEARED"), lines("KAFKA_LOGS_CLEARED") == before + 1
                    && FakeExchange.audit("KAFKA_LOGS_CLEARED").getLast().equals("Admin|current=2 rotated=1|" + FakeExchange.IP));
            KafkaServices.clear = () -> null;
            FakeExchange failed = act("clear_logs");
            check("not emptied: 500 with a reason, never the command's words, no line (until 06/12/2026 200 with what the shell"
                    + " wrote) (" + said(failed) + ")", refused(failed, 500, tr("server.kafka.logs.clearFailed"))
                    && lines("KAFKA_LOGS_CLEARED") == before + 1);
        } finally {
            KafkaServices.clear = real;
        }
    }

    static void dead() throws Exception {
        OUT.println("== Two actions no page asked for ==");
        reset(false, false, false);
        for (String a : List.of("start", "stop")) {
            FakeExchange r = act(a, "service", "kafka");
            check(a + ": 400, not one (until 06/12/2026 200 with success false)", refused(r, 400, tr("server.common.unknownRequest")) && commands.isEmpty());
        }
    }

    static void sources() throws Exception {
        OUT.println("== The sources ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/KafkaServices.java");
        if (!Files.exists(src)) {
            OUT.println("  (no sources here: skipped)");
            return;
        }
        String s = Files.readString(src);
        check("no shell of root's: every command with its arguments apart (until 06/12/2026 sh -c for service, sysrc, pkg,"
                + " grep, ls and echo)", !s.contains("executeCommand") && !s.contains("KafkaApi.sh(") && !s.contains("runServiceStep"));
        int shells = s.split("\"/bin/sh\", \"-c\"", -1).length - 1;
        int asKafka = s.split("RunAs\\.run\\(java\\.time\\.Duration\\.ofSeconds\\([0-9]+\\), \"kafka\", \"kafka\",\\s+\"/bin/sh\", \"-c\"", -1).length - 1;
        check("  the two scripts left run as kafka on kafka's folders (" + shells + ", " + asKafka + " as kafka)", shells == 2 && asKafka == 2);
        check("an exception's words only in the panel's log, never in an answer", s.lines().filter(l -> l.contains("e.getMessage()"))
                .allMatch(l -> l.contains("LOGGER.")));
    }
}
