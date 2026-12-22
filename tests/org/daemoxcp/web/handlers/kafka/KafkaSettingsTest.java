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
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Kafka's settings (/kafka_api: get_broker_config, update_broker_config, get_memory_config, update_memory_config) in the
 * pages' shape (PAGES-SHAPE.md section 7), with the real handler, the real sysrc on a file of this run (sysrc -f), and
 * server.properties, the heaps' record, the restarts and the machine's memory of this run: the VM's Kafka and rc.conf
 * are never touched. Each value refused as it came (400) with nothing written and nothing restarted; the same values
 * again change nothing; new values written in place, the other lines kept, its owner and mode kept, a line in the audit
 * log; the services not starting with them: the values of before back, and said. Until 06/12/2026 the files went
 * through cat, sed and echo in a shell, a failed reading said 1024 MB, a missing value was taken as 1024 MB, a failed
 * change of the memory left the services stopped, and no change had a line.
 *
 * <p>As root on the VM (sysrc). Prints ALL GREEN, exit 1 otherwise.
 */
public class KafkaSettingsTest {

    static final PrintStream OUT = System.out;
    static int failures = 0;
    static String csrf;
    static final long MB = 1L << 20;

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
        return ex.status + " " + (t.length() > 200 ? t.substring(0, 200) + "..." : t);
    }

    static String tr(String key) { return I18n.tr(key); }

    static String tr(String key, Map<String, Object> values) { return I18n.tr(key, values); }

    static String hash(Path f) throws Exception {
        return Files.exists(f) ? HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f))) : "none";
    }

    /** The restarts asked, and what each answers in turn (the last answer repeated). */
    static int kafkaRestarts, bothRestarts;
    static final Deque<Boolean> kafkaAnswers = new ArrayDeque<>();
    static final Deque<String> bothAnswers = new ArrayDeque<>();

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

        Path dir = Files.createTempDirectory("kst");
        KafkaSettings.brokerFile = dir.resolve("server.properties");
        KafkaSettings.heapFile = dir.resolve("heap-config.properties");
        Path rc = dir.resolve("rc.conf");
        Files.writeString(rc, "# this run's own rc.conf\n");
        KafkaSettings.rcFile = rc.toString();
        // Each fake restart gives the next answer queued, the last one again once they are used up (none queued: Kafka down).
        KafkaSettings.restartKafka = () -> { kafkaRestarts++; return Boolean.TRUE.equals(kafkaAnswers.size() > 1 ? kafkaAnswers.pop() : kafkaAnswers.peek()); };
        KafkaSettings.restartServices = () -> { bothRestarts++; String a = bothAnswers.size() > 1 ? bothAnswers.pop() : bothAnswers.peek(); return a == null ? "Kafka" : a; };
        KafkaSettings.physicalMb = () -> 4096;
        try {
            broker();
            memory();
            sources();
        } finally {
            try (var files = Files.list(dir)) { for (Path f : files.toList()) Files.deleteIfExists(f); }
            Files.deleteIfExists(dir);
        }
        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void broker() throws Exception {
        OUT.println("== The broker ==");
        Path f = KafkaSettings.brokerFile;
        String text = "# The broker\nbroker.id=1\nmessage.max.bytes=20971520\n  replica.fetch.max.bytes : 31457280\nlog.dirs=/var/db/kafka\n";
        Files.writeString(f, text);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r-----"));
        FakeExchange got = act("get_broker_config");
        check("read: the two sizes as Kafka reads them (" + said(got) + ")", got.status == 200 && clean(got)
                && json(got).optLong("messageMaxBytes") == 20971520L && json(got).optLong("replicaFetchMaxBytes") == 31457280L);
        Files.writeString(f, "broker.id=1\n");
        got = act("get_broker_config");
        check("  none named: Kafka's own defaults (" + said(got) + ")", got.status == 200
                && json(got).optLong("messageMaxBytes") == 1048588L && json(got).optLong("replicaFetchMaxBytes") == 1048576L);
        Files.writeString(f, "message.max.bytes=lots\n");
        check("  a value that is not a number: 500, said by its key (until 06/12/2026 Kafka's default, as if all were well)",
                refused(act("get_broker_config"), 500, tr("server.kafka.broker.badValue", Map.of("key", "message.max.bytes"))));
        Files.delete(f);
        check("  no file: 500", refused(act("get_broker_config"), 500, tr("server.kafka.broker.noConfig")));

        Files.writeString(f, text);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r-----"));
        String before = hash(f);
        String range = tr("server.kafka.broker.range");
        Object[][] bad = { { -5, 20 * MB }, { 0, 0 }, { MB - 1, MB }, { 20 * MB, 100 * MB + 1 }, { 20 * MB, 10 * MB },
                { "20 MB", 20 * MB }, { " 20971520", 20 * MB }, { "20971520 ", 20 * MB }, { new java.math.BigDecimal("20971520.5"), 20 * MB },
                { true, 20 * MB }, { null, 20 * MB }, { 20 * MB, null }, { "", "" } };
        boolean allRefused = true;
        StringBuilder which = new StringBuilder();
        for (Object[] b : bad) {
            FakeExchange r = act("update_broker_config", "messageMaxBytes", b[0], "replicaFetchMaxBytes", b[1]);
            if (!refused(r, 400, range)) { allRefused = false; which.append(" [").append(b[0]).append(", ").append(b[1]).append("] ").append(said(r)); }
        }
        check("values that are not whole numbers in range (negative, 0, under 1 MB, over 100 MB, the fetch under the message,"
                + " text, spaces, a fraction, true, missing): 400 each" + which, allRefused);
        check("  nothing written, nothing restarted, no line", hash(f).equals(before) && kafkaRestarts == 0
                && FakeExchange.audit("KAFKA_BROKER_CHANGED").isEmpty());

        FakeExchange same = act("update_broker_config", "messageMaxBytes", 20971520, "replicaFetchMaxBytes", 31457280);
        check("the values already there: 200, said as unchanged, nothing written, Kafka not restarted (" + said(same) + ")",
                same.status == 200 && json(same).optBoolean("unchanged") && tr("server.kafka.broker.unchanged").equals(json(same).optString("message"))
                        && hash(f).equals(before) && kafkaRestarts == 0 && FakeExchange.audit("KAFKA_BROKER_CHANGED").isEmpty());

        kafkaAnswers.clear();
        kafkaAnswers.push(true);
        FakeExchange done = act("update_broker_config", "messageMaxBytes", "41943040", "replicaFetchMaxBytes", 52428800);
        String after = Files.readString(f);
        check("new values (one as digits): 200, Kafka restarted once (" + said(done) + ")", done.status == 200 && json(done).optBoolean("success")
                && tr("server.kafka.broker.updated").equals(json(done).optString("message")) && kafkaRestarts == 1);
        check("  written in place: each line of before kept, the two set, nothing added (" + after.replace("\n", " | ") + ")",
                after.equals("# The broker\nbroker.id=1\nmessage.max.bytes=41943040\nreplica.fetch.max.bytes=52428800\nlog.dirs=/var/db/kafka\n"));
        check("  its mode kept (rw-r-----)", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)).equals("rw-r-----"));
        check("  its line: " + FakeExchange.audit("KAFKA_BROKER_CHANGED"), FakeExchange.audit("KAFKA_BROKER_CHANGED")
                .equals(List.of("Admin|message.max.bytes=41943040 replica.fetch.max.bytes=52428800|" + FakeExchange.IP)));

        Files.writeString(f, "broker.id=1");
        kafkaRestarts = 0;
        act("update_broker_config", "messageMaxBytes", 20971520, "replicaFetchMaxBytes", 20971520);
        check("a file that names neither: both added at its end, on lines of their own",
                Files.readString(f).equals("broker.id=1\nmessage.max.bytes=20971520\nreplica.fetch.max.bytes=20971520\n") && kafkaRestarts == 1);

        Files.writeString(f, text);
        before = hash(f);
        kafkaRestarts = 0;
        kafkaAnswers.clear();
        kafkaAnswers.add(false);
        kafkaAnswers.add(true);
        int lines = FakeExchange.audit("KAFKA_BROKER_CHANGED").size();
        FakeExchange back = act("update_broker_config", "messageMaxBytes", 41943040, "replicaFetchMaxBytes", 41943040);
        check("Kafka not starting with them: 500, the file of before back, Kafka restarted with it, no line (" + said(back) + ")",
                refused(back, 500, tr("server.kafka.broker.restartFailedRestored")) && hash(f).equals(before) && kafkaRestarts == 2
                        && FakeExchange.audit("KAFKA_BROKER_CHANGED").size() == lines);
        kafkaRestarts = 0;
        kafkaAnswers.clear();
        kafkaAnswers.add(false);
        FakeExchange down = act("update_broker_config", "messageMaxBytes", 41943040, "replicaFetchMaxBytes", 41943040);
        check("  not with the ones of before either: 500, said as such, the file of before back (" + said(down) + ")",
                refused(down, 500, tr("server.kafka.broker.restartFailed")) && hash(f).equals(before) && kafkaRestarts == 2);
        Files.delete(f);
        kafkaRestarts = 0;
        check("no file: 500, nothing made, nothing restarted",
                refused(act("update_broker_config", "messageMaxBytes", 41943040, "replicaFetchMaxBytes", 41943040), 500, tr("server.kafka.broker.noConfig"))
                        && !Files.exists(f) && kafkaRestarts == 0);
    }

    static void memory() throws Exception {
        OUT.println("== The memory ==");
        Path heap = KafkaSettings.heapFile;
        Path rc = Path.of(KafkaSettings.rcFile);
        FakeExchange none = act("get_memory_config");
        check("no record (Kafka installed by FreeBSD Web Panel, which wrote none): 200, not set, the installation's heaps on this"
                + " machine of 4096 MB offered, the most said (until 20/12/2026 a 404 saying Kafka was not installed by the panel;"
                + " until 06/12/2026 1024 MB each, as if they were the ones in use) (" + said(none) + ")",
                none.status == 200 && clean(none) && json(none).optBoolean("success") && json(none).has("set") && !json(none).getBoolean("set")
                        && json(none).optLong("connectHeapMb") == 512 && json(none).optLong("brokerHeapMb") == 512
                        && json(none).optLong("maxTotalMb") == 3072 && !json(none).has("inUse"));
        long[][] rule = { { 2048, 512 }, { 4096, 512 }, { 8192, 1024 }, { 12000, 1500 }, { 16384, 2048 }, { 65536, 2048 } };
        StringBuilder offered = new StringBuilder();
        boolean ruleKept = true;
        for (long[] r : rule) {
            KafkaSettings.physicalMb = () -> r[0];
            JSONObject o = json(act("get_memory_config"));
            offered.append(' ').append(r[0]).append("->").append(o.optLong("connectHeapMb")).append('/').append(o.optLong("brokerHeapMb"));
            ruleKept &= o.optLong("connectHeapMb") == r[1] && o.optLong("brokerHeapMb") == r[1] && o.optLong("maxTotalMb") == r[0] * 3 / 4;
        }
        check("  an eighth of the memory each, from 512 MB to 2 GB (" + offered.toString().strip() + ")", ruleKept);
        String install = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
        check("  the installation's own rule (KafkaScript)", install.contains("HEAP_MB=$(( MEM_MB / 8 ))")
                && install.contains("[ \"${HEAP_MB}\" -lt 512 ] && HEAP_MB=512") && install.contains("[ \"${HEAP_MB}\" -gt 2048 ] && HEAP_MB=2048"));
        KafkaSettings.physicalMb = () -> 0;
        JSONObject blind = json(act("get_memory_config"));
        check("  the machine's memory not read: not set, nothing offered, no most (" + blind + ")", blind.optBoolean("success")
                && !blind.optBoolean("set", true) && !blind.has("connectHeapMb") && !blind.has("brokerHeapMb") && !blind.has("maxTotalMb"));
        KafkaSettings.physicalMb = () -> 4096;
        Files.writeString(heap, "connect.heap.mb=768\nbroker.heap.mb=512\n");
        FakeExchange got = act("get_memory_config");
        check("the record: 200 with the two heaps, and the most the two may take on this machine of 4096 MB (" + said(got) + ")",
                got.status == 200 && clean(got) && json(got).optLong("connectHeapMb") == 768 && json(got).optLong("brokerHeapMb") == 512
                        && json(got).optLong("maxTotalMb") == 3072 && json(got).optBoolean("set"));
        check("  no options of the services name them (a record FreeBSD Web Panel wrote, which nothing read): not in use",
                json(got).has("inUse") && !json(got).getBoolean("inUse"));
        Object[][] runs = { { "-Xms512m -Xmx512m", true }, { "  -Xmx512m  -Xms512m -Djava.security.auth.login.config=/x/connect-jaas.conf ", true },
                { "-Xms512M -Xmx512M", true }, { "-Xms524288k -Xmx536870912", true }, { "-Xms1g -Xmx1g -Xms512m -Xmx512m", true },
                { "-Xmx512m", false }, { "-Xms512m", false }, { "-Xms5120m -Xmx5120m", false }, { "-Xms512m -Xmx512m -Xmx1g", false },
                { "-Xms512mb -Xmx512mb", false }, { "-Xms0.5g -Xmx0.5g", false }, { "-Xms512m-Xmx512m", false }, { "-Xms524289k -Xmx512m", false },
                { "-Xms99999999999999t -Xmx512m", false }, { "-Xms17592186044928m -Xmx512m", false }, { "", false }, { null, false } };
        StringBuilder wrong = new StringBuilder();
        for (Object[] r : runs) if (KafkaSettings.runsWith((String) r[0], 512) != (Boolean) r[1]) wrong.append(" [").append(r[0]).append(']');
        check("  in use only when the last -Xms and the last -Xmx are its heap, in Java's units, each a word of its own" + wrong, wrong.isEmpty());
        KafkaSettings.physicalMb = () -> 0;
        got = act("get_memory_config");
        check("  the machine's memory not read: the two heaps, the most not said (" + said(got) + ")", got.status == 200
                && json(got).optLong("connectHeapMb") == 768 && !json(got).has("maxTotalMb"));
        KafkaSettings.physicalMb = () -> 4096;
        Files.writeString(heap, "connect.heap.mb=lots\nbroker.heap.mb=512\n");
        check("  a heap that is not a number: 500", refused(act("get_memory_config"), 500, tr("server.kafka.mem.badFile")));
        Files.writeString(heap, "broker.heap.mb=512\n");
        check("  one missing: 500", refused(act("get_memory_config"), 500, tr("server.kafka.mem.badFile")));

        Files.writeString(heap, "connect.heap.mb=512\nbroker.heap.mb=512\n");
        KafkaSettings.setRc("kafka_java_opts", "-Xms512m -Xmx512m");
        KafkaSettings.setRc("kafka_connect_java_opts", org.daemoxcp.web.system.KafkaAuth.connectJavaOpts("-Xms512m -Xmx512m",
                org.daemoxcp.web.system.KafkaAuth.on()));
        String heapBefore = hash(heap), rcBefore = hash(rc);
        FakeExchange used = act("get_memory_config");
        check("the record and both services' options with its heaps: in use (" + said(used) + ")",
                used.status == 200 && json(used).optBoolean("set") && json(used).optBoolean("inUse"));
        KafkaSettings.setRc("kafka_java_opts", "-Xms512m -Xmx1024m");
        check("  one of them with another -Xmx: not in use", !json(act("get_memory_config")).optBoolean("inUse", true));
        KafkaSettings.setRc("kafka_java_opts", "-Xms512m -Xmx512m");
        check("this run's rc.conf holds the two variables (sysrc -f)", "-Xms512m -Xmx512m".equals(KafkaSettings.rc("kafka_java_opts"))
                && KafkaSettings.rc("kafka_connect_java_opts").startsWith("-Xms512m -Xmx512m"));

        String range = tr("server.kafka.mem.range");
        Object[][] bad = { { 511, 1024 }, { 1024, 511 }, { 32769, 1024 }, { 0, 0 }, { -1024, 1024 }, { "1024 ", 1024 }, { " 1024", 1024 },
                { "1 GB", 1024 }, { new java.math.BigDecimal("1024.5"), 1024 }, { true, 1024 }, { null, 1024 }, { 1024, null }, { "", "" } };
        boolean allRefused = true;
        StringBuilder which = new StringBuilder();
        for (Object[] b : bad) {
            FakeExchange r = act("update_memory_config", "connectHeapMb", b[0], "brokerHeapMb", b[1]);
            if (!refused(r, 400, range)) { allRefused = false; which.append(" [").append(b[0]).append(", ").append(b[1]).append("] ").append(said(r)); }
        }
        check("heaps that are not whole numbers from 512 to 32768 MB (under, over, text, spaces, a fraction, true, missing):"
                + " 400 each (until 06/12/2026 a missing one was taken as 1024 MB)" + which, allRefused);
        FakeExchange much = act("update_memory_config", "connectHeapMb", 2048, "brokerHeapMb", 2048);
        check("together more than three quarters of the machine's 4096 MB: 400, said with both numbers (" + said(much) + ")",
                refused(much, 400, tr("server.kafka.mem.tooMuch", Map.of("total", 4096, "max", 3072))));
        FakeExchange edge = act("update_memory_config", "connectHeapMb", 2048, "brokerHeapMb", 1025);
        check("  one MB over: 400", refused(edge, 400, tr("server.kafka.mem.tooMuch", Map.of("total", 3073, "max", 3072))));
        KafkaSettings.physicalMb = () -> -1;
        check("the machine's memory not read: 500, nothing changed",
                refused(act("update_memory_config", "connectHeapMb", 1024, "brokerHeapMb", 1024), 500, tr("server.kafka.mem.noMemory")));
        KafkaSettings.physicalMb = () -> 4096;
        check("  none of them wrote or restarted anything, no line", hash(heap).equals(heapBefore) && hash(rc).equals(rcBefore)
                && bothRestarts == 0 && FakeExchange.audit("KAFKA_MEMORY_CHANGED").isEmpty());

        FakeExchange same = act("update_memory_config", "connectHeapMb", "512", "brokerHeapMb", 512);
        check("the heaps already there: 200, unchanged, nothing written, nothing restarted (" + said(same) + ")", same.status == 200
                && json(same).optBoolean("unchanged") && hash(heap).equals(heapBefore) && hash(rc).equals(rcBefore) && bothRestarts == 0);

        Files.writeString(heap.resolveSibling("kafka-env.sh"), "# nothing read this\n");
        bothAnswers.clear();
        bothAnswers.add("");
        FakeExchange done = act("update_memory_config", "connectHeapMb", 1024, "brokerHeapMb", 768);
        java.util.Properties written = new java.util.Properties();
        written.load(new java.io.StringReader(Files.readString(heap)));
        check("new heaps: 200, the services restarted once (" + said(done) + ")", done.status == 200 && json(done).optBoolean("success")
                && tr("server.kafka.mem.updated").equals(json(done).optString("message")) && bothRestarts == 1);
        check("  the record: the two heaps, readable by all (rw-r--r--), no file left beside it",
                "1024".equals(written.getProperty("connect.heap.mb")) && "768".equals(written.getProperty("broker.heap.mb"))
                        && PosixFilePermissions.toString(Files.getPosixFilePermissions(heap)).equals("rw-r--r--") && leftovers(heap).isEmpty());
        String connectOpts = KafkaSettings.rc("kafka_connect_java_opts");
        check("  the rc.d variables the services read: " + KafkaSettings.rc("kafka_java_opts") + " | " + connectOpts,
                "-Xms768m -Xmx768m".equals(KafkaSettings.rc("kafka_java_opts")) && connectOpts.startsWith("-Xms1024m -Xmx1024m")
                        && connectOpts.contains("connect-jaas.conf") == org.daemoxcp.web.system.KafkaAuth.on());
        check("  the old env file that nothing read: gone", !Files.exists(heap.resolveSibling("kafka-env.sh")));
        check("  its line: " + FakeExchange.audit("KAFKA_MEMORY_CHANGED"), FakeExchange.audit("KAFKA_MEMORY_CHANGED")
                .equals(List.of("Admin|connect=1024 broker=768|" + FakeExchange.IP)));

        heapBefore = hash(heap);
        rcBefore = hash(rc);
        bothRestarts = 0;
        bothAnswers.clear();
        bothAnswers.add("Connect");
        bothAnswers.add("");
        FakeExchange back = act("update_memory_config", "connectHeapMb", 2048, "brokerHeapMb", 1024);
        check("Connect not starting with them: 500 naming it, the record and the variables of before back, started again, no line ("
                + said(back) + ")", refused(back, 500, tr("server.kafka.mem.notRestartedRestored", Map.of("list", "Connect")))
                && hash(heap).equals(heapBefore) && "-Xms768m -Xmx768m".equals(KafkaSettings.rc("kafka_java_opts"))
                && KafkaSettings.rc("kafka_connect_java_opts").startsWith("-Xms1024m -Xmx1024m") && bothRestarts == 2
                && FakeExchange.audit("KAFKA_MEMORY_CHANGED").size() == 1);
        bothRestarts = 0;
        bothAnswers.clear();
        bothAnswers.add("Kafka Connect");
        FakeExchange down = act("update_memory_config", "connectHeapMb", 2048, "brokerHeapMb", 1024);
        check("  not with the ones of before either: 500 naming them, the values of before back (" + said(down) + ")",
                refused(down, 500, tr("server.kafka.mem.notRestarted", Map.of("list", "Kafka Connect"))) && hash(heap).equals(heapBefore)
                        && "-Xms768m -Xmx768m".equals(KafkaSettings.rc("kafka_java_opts")) && bothRestarts == 2);

        // From nothing (Kafka installed by hand): no record, no variables; a failure takes them all away again.
        Files.delete(heap);
        KafkaSettings.setRc("kafka_java_opts", null);
        KafkaSettings.setRc("kafka_connect_java_opts", null);
        bothRestarts = 0;
        bothAnswers.clear();
        bothAnswers.add("Kafka");
        bothAnswers.add("");
        FakeExchange fresh = act("update_memory_config", "connectHeapMb", 1024, "brokerHeapMb", 1024);
        check("from no record and no variables, the services not starting: 500, no record and no variables again (" + said(fresh) + ")",
                refused(fresh, 500, tr("server.kafka.mem.notRestartedRestored", Map.of("list", "Kafka"))) && !Files.exists(heap)
                        && KafkaSettings.rc("kafka_java_opts") == null && KafkaSettings.rc("kafka_connect_java_opts") == null && leftovers(heap).isEmpty());
    }

    /** Files left beside the record by its writing (a temporary one not moved). */
    static List<Path> leftovers(Path heap) throws Exception {
        try (var all = Files.list(heap.getParent())) {
            return all.filter(p -> p.getFileName().toString().startsWith(".heap-config")).toList();
        }
    }

    static void sources() throws Exception {
        OUT.println("== The sources ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/KafkaSettings.java");
        if (!Files.exists(src)) {
            OUT.println("  (no sources here: skipped)");
            return;
        }
        String s = Files.readString(src);
        check("no shell in the settings (until 06/12/2026 cat, sed and echo through sh -c), never a fixed name in /tmp",
                !s.contains("executeCommand") && !s.contains("\"sh\"") && !s.contains("\"-c\"") && !s.contains("\"/tmp/"));
        check("no exception's words in an answer", !s.contains("e.getMessage()"));
    }
}
