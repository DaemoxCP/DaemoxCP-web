package org.daemoxcp.web.handlers.kafka;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The Kafka and Kafka Connect services: their state, starting and stopping them together (Kafka first and Connect
 * after it; Connect stopped first), the diagnostics, the health check and its repair, the logs.
 *
 * <p>Actions of {@link KafkaApi}, answered from its table (CLASS-SPLIT.md, stage 3), in the pages' shape
 * (PAGES-SHAPE.md, 06/12/2026): every command of root's run without a shell, its arguments apart (until then
 * "service kafka start", sysrc, pkg, grep and echo went through sh -c), the files read in Java; a service asked for that
 * is not one refused (400); a start, a stop or a repair after which the services are not as asked answers 500 with its
 * reason, and with the steps' output; the three take the Kafka turn (KafkaOperation) and write an audit line, and so
 * does the emptying of the logs.
 */
final class KafkaServices {

    private KafkaServices() {}

    private static final String KAFKA_STORAGE = "/usr/local/share/java/kafka/bin/kafka-storage.sh";
    static final String SERVICE = "/usr/sbin/service", SYSRC = "/usr/sbin/sysrc", PKG = "/usr/sbin/pkg";

    /** The services whose state is asked for, by the port each one answers on (KafkaApi.checkServiceStatus). */
    static final List<String> SERVICES = List.of("controller", "kafka", "connect");

    // Seams for the tests (KafkaServicesTest): the commands run (never through a shell), whether a service answers on
    // its port, the folder the system's files are read under, the logs shown and their emptying, and how many looks,
    // how far apart, while a service starts or stops.
    static volatile Function<List<String>, Shell.Result> run = c -> Shell.run(Duration.ofMinutes(2), c.toArray(String[]::new));
    static volatile Predicate<String> answers = KafkaApi::checkServiceStatus;
    static volatile Path root = Path.of("/");
    static volatile Supplier<String> logs = KafkaServices::collectKafkaLogs;
    static volatile Supplier<int[]> clear = KafkaServices::clearKafkaLogs;
    static volatile int looks = 40;
    static volatile long lookEveryMs = 3000;

    /** The action "status" {service}: whether one of {@link #SERVICES} answers on its port. */
    static JSONObject actionStatus(KafkaCall call) {
        JSONObject response = call.response();
        if (!(call.request().opt("service") instanceof String service) || !SERVICES.contains(service))
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.svc.notOne"));
        return response.put("success", true).put("running", answers.test(service));
    }

    /** The action "start_all": Kafka, then Kafka Connect once Kafka answers; 500 when one of them does not come up. */
    static JSONObject actionStartAll(KafkaCall call) {
        JSONObject response = call.response();
        StringBuilder out = new StringBuilder();
        boolean up = startBoth(out);
        KafkaApi.audit(call, "KAFKA_STARTED", states());
        response.put("output", out.toString());
        if (!up) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.svc.notStarted"));
        return response.put("success", true);
    }

    /** The action "stop_all": Kafka Connect, then Kafka; 500 when one of them still answers. */
    static JSONObject actionStopAll(KafkaCall call) {
        JSONObject response = call.response();
        StringBuilder out = new StringBuilder();
        out.append(step(I18n.tr("server.kafka.svc.stopConnect"), SERVICE, "kafka_connect", "stop"));
        boolean connectDown = within("connect", false);
        out.append(step(I18n.tr("server.kafka.svc.stopKafka"), SERVICE, "kafka", "stop"));
        boolean kafkaDown = within("kafka", false) && within("controller", false);
        KafkaApi.audit(call, "KAFKA_STOPPED", states());
        response.put("output", out.toString());
        if (!(connectDown && kafkaDown)) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.svc.notStopped"));
        return response.put("success", true);
    }

    /** The action "diagnostics": the end of Kafka's and Connect's logs. */
    static JSONObject actionDiagnostics(KafkaCall call) {
        return call.response().put("success", true).put("output", logs.get());
    }

    /** The action "health_check": every check, each ok, warn or fail with what was found. */
    static JSONObject actionHealthCheck(KafkaCall call) {
        return call.response().put("success", true).put("checks", runHealthChecks());
    }

    /**
     * The action "repair": the rc.conf values the services need, then both started in order. Never formats the KRaft
     * storage (that would destroy its data): it only says when formatting is needed. A missing package is said, never
     * installed here (slow, and it needs the network): 409, nothing changed.
     */
    static JSONObject actionRepair(KafkaCall call) {
        JSONObject response = call.response();
        if (!ran(PKG, "info", "-e", "kafka")) return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.repair.noPackage"));
        StringBuilder out = new StringBuilder();
        String metaVer = metaValue("version");
        if (!"1".equals(metaVer)) {
            out.append(I18n.tr("server.kafka.repair.storageTitle")).append("\n");
            out.append(metaVer == null
                    ? I18n.tr("server.kafka.repair.metaMissing")
                    : I18n.tr("server.kafka.repair.metaVersion", Map.of("version", metaVer))).append("\n");
            out.append(I18n.tr("server.kafka.repair.mustFormat")).append("\n");
            out.append("    " + KAFKA_STORAGE + " format --standalone -t $(" + KAFKA_STORAGE
                    + " random-uuid) -c /usr/local/etc/kafka/server.properties\n\n");
            out.append(I18n.tr("server.kafka.repair.formatWarning")).append("\n\n");
        }
        out.append(step(I18n.tr("server.kafka.repair.enableBoot"), SYSRC, "kafka_enable=YES", "kafka_connect_enable=YES"));
        out.append(step(I18n.tr("server.kafka.repair.distributed"), SYSRC,
                "kafka_connect_config=/usr/local/etc/kafka/connect-distributed.properties", "kafka_connect_standalone=NO"));
        boolean up = startBoth(out);
        if (up) out.append("\n").append(I18n.tr("server.kafka.repair.allUp")).append("\n");
        KafkaApi.audit(call, "KAFKA_REPAIRED", states());
        response.put("output", out.toString());
        if (!up) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.repair.notUp"));
        return response.put("success", true);
    }

    /** The action "clear_logs": Kafka's logs emptied, the rotated ones removed; 500 when that could not be done. */
    static JSONObject actionClearLogs(KafkaCall call) {
        JSONObject response = call.response();
        int[] counts = clear.get();
        if (counts == null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.logs.clearFailed"));
        KafkaApi.audit(call, "KAFKA_LOGS_CLEARED", "current=" + counts[0] + " rotated=" + counts[1]);
        return response.put("success", true)
                .put("output", I18n.tr("server.kafka.logs.cleared", Map.of("current", counts[0], "rotated", counts[1])));
    }

    /**
     * Kafka started, then Kafka Connect once Kafka answers (Connect without its broker cannot start): each awaited on its
     * port, up to two minutes (Kafka Connect takes 20 to 30 seconds, and a state read at once said "not up" of a Connect
     * that was starting, measured on the VM 28/11/2026). The steps, the final state and, when one is not up, the end of
     * the logs, written in {@code out}. True when both answer.
     */
    static boolean startBoth(StringBuilder out) {
        pidFolder();
        // KRaft: the broker carries its own controller, so there is no separate metadata service to start before it.
        out.append(step(I18n.tr("server.kafka.svc.startKafka"), SERVICE, "kafka", "start"));
        boolean kafkaUp = within("kafka", true);
        boolean connectUp = false;
        if (kafkaUp) {
            out.append(step(I18n.tr("server.kafka.svc.startConnect"), SERVICE, "kafka_connect", "start"));
            connectUp = within("connect", true);
        } else {
            out.append(I18n.tr("server.kafka.svc.connectSkipped")).append("\n\n");
        }
        out.append(I18n.tr("server.kafka.svc.finalState")).append("\n");
        out.append("Kafka:         ").append(I18n.tr(kafkaUp ? "server.kafka.svc.up" : "server.kafka.svc.notUp")).append("\n");
        out.append("Kafka Connect: ").append(I18n.tr(connectUp ? "server.kafka.svc.up" : "server.kafka.svc.notUp")).append("\n");
        if (!(kafkaUp && connectUp)) out.append("\n").append(I18n.tr("server.kafka.repair.somethingDown")).append("\n").append(logs.get());
        return kafkaUp && connectUp;
    }

    /**
     * The pid files' folder, kafka's, made again before a start: /var/run is emptied at every boot (/var/run is root's,
     * so nobody else can have put anything in its place).
     */
    static void pidFolder() {
        run.apply(List.of("/usr/bin/install", "-d", "-o", "kafka", "-g", "kafka", "-m", "755", "/var/run/kafka"));
    }

    /** Whether the service answers (or, with {@code up} false, no longer answers) on its port within the looks allowed. */
    static boolean within(String service, boolean up) {
        for (int i = 0; i < looks; i++) {
            if (answers.test(service) == up) return true;
            try { Thread.sleep(lookEveryMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return answers.test(service) == up;
    }

    /** The three services' states, for the audit line: "controller=up kafka=up connect=down". */
    private static String states() {
        List<String> said = new ArrayList<>();
        for (String s : SERVICES) said.add(s + "=" + (answers.test(s) ? "up" : "down"));
        return String.join(" ", said);
    }

    /** One step for the page: its title, the command as it was run, and what the command wrote. */
    static String step(String label, String... command) {
        Shell.Result r = run.apply(List.of(command));
        String said = r.outputTrim();
        return "### " + label + "\n$ " + String.join(" ", command) + "\n"
                + (said.isEmpty() ? I18n.tr("server.kafka.svc.noOutput") : said) + "\n\n";
    }

    /** Whether a command ends well. */
    static boolean ran(String... command) {
        return run.apply(List.of(command)).success();
    }

    /** What a command writes when it ends well; empty when it does not (an rc.conf value not set, a package missing). */
    static String said(String... command) {
        Shell.Result r = run.apply(List.of(command));
        return r.success() ? r.outputTrim() : "";
    }

    /** KRaft's quorum as kafka-metadata-quorum.sh describes it, with the panel's client file; "" when it does not answer. */
    static String quorum() {
        List<String> command = new ArrayList<>(List.of("/usr/bin/timeout", String.valueOf(KafkaTopics.TOOL_SECONDS), "/usr/local/share/java/kafka/bin/kafka-metadata-quorum.sh"));
        command.addAll(org.daemoxcp.web.system.KafkaAuth.cliArgList());
        command.addAll(List.of("describe", "--status"));
        Shell.Result q = run.apply(command);
        return q.success() ? q.outputTrim() : "";
    }

    /** A system file under {@link #root}. */
    static Path file(String absolute) {
        return root.resolve(absolute.substring(1));
    }

    /** At most this many bytes of a log are read, whatever its lines: a file without line ends is not read whole. */
    static final int LOG_TAIL_BYTES = 32 * 1024;

    /**
     * The last lines of Kafka's five newest logs, read as kafka; $1 the bytes read of each. Written whole here, the
     * bytes as a value (MAIL-PARITY.md stage 5): until 18/12/2026 a text built in the method, the number pasted in.
     */
    private static final String KAFKA_LOG_TAILS =
            "for f in $(ls -1t /var/db/kafka/*.log /var/db/kafka/*.out /var/log/kafka/*.log /var/log/kafka/*.out 2>/dev/null | head -5); do\n" +
            "  if [ -f \"$f\" ]; then echo; echo \"----- $f -----\"; tail -c \"$1\" \"$f\" | tail -n 40; fi\n" +
            "done\n" +
            "exit 0";

    /** Kafka's logs emptied and its old copies removed, as kafka: it prints how many of each. */
    private static final String EMPTY_KAFKA_LOGS =
            "N=0\n" +
            "for f in /var/log/kafka/*.log /var/log/kafka/*.out; do\n" +
            "  if [ -f \"$f\" ]; then : > \"$f\" && N=$((N+1)); fi\n" +
            "done\n" +
            "R=$(ls /var/log/kafka/*.log.* /var/log/kafka/*.out.* 2>/dev/null | wc -l | tr -d ' ')\n" +
            "rm -f /var/log/kafka/*.log.* /var/log/kafka/*.out.* 2>/dev/null\n" +
            "echo \"$N $R\"\n" +
            "exit 0";

    /**
     * Tails the known Kafka/Connect log files so the real error is visible from the panel.
     *
     * <p>/var/db/kafka and /var/log/kafka are kafka's: their logs are read as kafka (RunAs), never as root (security
     * review 01/12/2026, F18). Until then root ran {@code tail -n 40} on every *.log and *.out there, and a link the kafka
     * user made in them ({@code a.log -> /root/.ssh/id_ed25519}) put the end of any file of root's in the answer, which
     * the viewer role reads. Kafka Connect's own log is in /var/log, where only root writes: root reads it, never through
     * a link. Each at most {@link #LOG_TAIL_BYTES}.
     */
    static String collectKafkaLogs() {
        // The texts for the reader are put in by Java (in the language of the request); the script prints only
        // placeholders where they are needed.
        StringBuilder o = new StringBuilder();
        String connect = rootLogTail(CONNECT_LOG, 40);
        if (connect != null) o.append("\n----- ").append(CONNECT_LOG).append(" -----\n").append(connect).append('\n');
        String own = org.daemoxcp.web.system.RunAs.run(java.time.Duration.ofSeconds(30), "kafka", "kafka", "/bin/sh", "-c", KAFKA_LOG_TAILS,
                "sh", String.valueOf(LOG_TAIL_BYTES)).outputTrim();
        if (!own.isEmpty()) o.append(own).append('\n');
        if (o.length() == 0) o.append(I18n.tr("server.kafka.logs.none")).append('\n');
        // Since the restore of the port's rc.d, Kafka Connect writes to syslog and not to a file: its lines at the end of
        // /var/log/messages (a folder only root writes), read in Java (until 06/12/2026 grep and tail through sh -c).
        String syslog = rootLogLines(MESSAGES, SYSLOG_TAIL_BYTES, l -> l.toLowerCase(java.util.Locale.ROOT).contains("kafka_connect"), 80);
        o.append("\n===== Kafka Connect (syslog) =====\n").append(syslog == null || syslog.isEmpty() ? I18n.tr("server.kafka.logs.noSyslog") : syslog);
        return I18n.tr("server.kafka.logs.header") + "\n" + o;
    }

    /** The system's log, where Kafka Connect writes since the port's rc.d; at most its last MiB is read. */
    static final Path MESSAGES = Path.of("/var/log/messages");
    static final int SYSLOG_TAIL_BYTES = 1 << 20;

    /**
     * The last {@code lines} lines of a log in a folder only root writes, read by root without following a link, at most
     * {@link #LOG_TAIL_BYTES}; null if it is not a regular file.
     */
    static String rootLogTail(java.nio.file.Path log, int lines) {
        return rootLogLines(log, LOG_TAIL_BYTES, l -> true, lines);
    }

    /**
     * The last {@code lines} lines that {@code keep} takes among the last {@code bytes} bytes of a log in a folder only
     * root writes, read by root without following a link; null if it is not a regular file.
     */
    static String rootLogLines(java.nio.file.Path log, int bytes, Predicate<String> keep, int lines) {
        if (!java.nio.file.Files.isRegularFile(log, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
        try (java.nio.channels.SeekableByteChannel c = java.nio.file.Files.newByteChannel(log, java.nio.file.StandardOpenOption.READ,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            long size = c.size();
            c.position(Math.max(0, size - bytes));
            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate((int) Math.min(size, bytes));
            while (b.hasRemaining() && c.read(b) > 0) { }
            String text = new String(b.array(), 0, b.position(), java.nio.charset.StandardCharsets.UTF_8);
            String[] all = text.split("\n", -1);
            int end = all.length > 0 && all[all.length - 1].isEmpty() ? all.length - 1 : all.length;
            List<String> kept = new ArrayList<>();
            for (int i = 0; i < end; i++) if (keep.test(all[i])) kept.add(all[i]);
            return String.join("\n", kept.subList(Math.max(0, kept.size() - lines), kept.size()));
        } catch (java.io.IOException e) {
            return null;
        }
    }

    /**
     * Cleans up Kafka/Connect logs: truncates the current log files (safe - the services
     * keep writing to the same file) and deletes old ROTATED log files to free disk space.
     * Does NOT touch data in /var/db/kafka.
     *
     * <p>/var/log/kafka is kafka's: it is emptied as kafka (RunAs), never as root. Until 28/11/2026 root ran
     * {@code : > "$f"} there, and a link the kafka user made in the folder emptied a file of root's (measured on the VM).
     * Kafka Connect's own log, if there is one, is in /var/log, where only root writes: root empties it, never through
     * a link.
     *
     * @return the current logs emptied and the rotated ones removed, or null when kafka's could not be (the reason in
     *         the panel's log, never in the answer)
     */
    static int[] clearKafkaLogs() {
        int current = 0, rotated = 0;
        if (java.nio.file.Files.isDirectory(KAFKA_LOGS, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.system.RunAs.run(java.time.Duration.ofSeconds(60), "kafka", "kafka",
                    "/bin/sh", "-c", EMPTY_KAFKA_LOGS);
            String[] n = r.outputTrim().split("\\s+");
            if (!r.success() || n.length != 2 || !n[0].matches("[0-9]{1,6}") || !n[1].matches("[0-9]{1,6}")) {
                KafkaApi.LOGGER.warning("[Kafka] the logs were not emptied as kafka: " + r);
                return null;
            }
            current = Integer.parseInt(n[0]);
            rotated = Integer.parseInt(n[1]);
        }
        if (emptyRootLog(CONNECT_LOG)) current++;
        return new int[] { current, rotated };
    }

    /** Kafka's own logs, kafka's folder. */
    static final java.nio.file.Path KAFKA_LOGS = java.nio.file.Path.of("/var/log/kafka");
    /** Kafka Connect's log in /var/log, when its rc script writes one there. */
    static final java.nio.file.Path CONNECT_LOG = java.nio.file.Path.of("/var/log/kafka-connect.log");

    /** A log in a folder only root writes, emptied by root without following a link: true if emptied. */
    static boolean emptyRootLog(java.nio.file.Path log) {
        if (!java.nio.file.Files.isRegularFile(log, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
        try (java.nio.channels.FileChannel c = java.nio.channels.FileChannel.open(log, java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return true;
        } catch (java.io.IOException e) {
            KafkaApi.LOGGER.warning("Could not empty " + log + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Full health check of the Kafka stack: packages, rc.d scripts, launcher, sysrc flags, config files, listening
     * ports, KRaft metadata state, Connect REST + Debezium. Read-only, apart from one line of summary appended to
     * /var/log/panel-kafka-health.log for its history. No shell (until 06/12/2026 test, grep, ls and echo through sh -c):
     * the files read in Java, kafka's meta.properties without following a link (the folder is kafka's).
     */
    static JSONArray runHealthChecks() {
        JSONArray c = new JSONArray();

        // --- Packages ---
        boolean kafkaPkg = ran(PKG, "info", "-e", "kafka");
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.pkg"), kafkaPkg ? "ok" : "fail",
                I18n.tr(kafkaPkg ? "server.kafka.check.pkgOk" : "server.kafka.check.pkgMissing"));
        String kafkaVer = said(PKG, "query", "%v", "kafka");
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.version"), kafkaVer.isEmpty() ? "warn" : "ok",
                kafkaVer.isEmpty() ? I18n.tr("server.kafka.check.unknown") : kafkaVer);
        // Kafka 4.x requires Java 17+. We do not pin the version: the port hooks onto the JDK
        // it was compiled with, which changes with FreeBSD's java_default.
        String jdk = jdks();
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.jdk"), jdk.isEmpty() ? "warn" : "ok",
                jdk.isEmpty() ? I18n.tr("server.kafka.check.noJdk") : jdk);

        // --- rc.d scripts + launcher ---
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.rcKafka"), executable("/usr/local/etc/rc.d/kafka") ? "ok" : "fail",
                "/usr/local/etc/rc.d/kafka");
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.rcConnect"), executable("/usr/local/etc/rc.d/kafka_connect") ? "ok" : "fail",
                "/usr/local/etc/rc.d/kafka_connect");
        KafkaApi.addCheck(c, "Launcher connect-distributed.sh", executable("/usr/local/share/java/kafka/bin/connect-distributed.sh") ? "ok" : "warn",
                "/usr/local/share/java/kafka/bin/connect-distributed.sh");

        // --- sysrc (boot enable + Connect mode) ---
        String kEn = said(SYSRC, "-n", "kafka_enable");
        KafkaApi.addCheck(c, "sysrc kafka_enable", "YES".equalsIgnoreCase(kEn) ? "ok" : "warn", "= " + (kEn.isEmpty() ? I18n.tr("server.kafka.check.notSet") : kEn));
        String cEn = said(SYSRC, "-n", "kafka_connect_enable");
        KafkaApi.addCheck(c, "sysrc kafka_connect_enable", "YES".equalsIgnoreCase(cEn) ? "ok" : "warn", "= " + (cEn.isEmpty() ? I18n.tr("server.kafka.check.notSet") : cEn));
        String cCfg = said(SYSRC, "-n", "kafka_connect_config");
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.connectConfig"), cCfg.contains("connect-distributed") ? "ok" : "warn",
                "= " + (cCfg.isEmpty() ? "(default: connect.properties standalone)" : cCfg));
        String cStand = said(SYSRC, "-n", "kafka_connect_standalone");
        KafkaApi.addCheck(c, "sysrc kafka_connect_standalone", "NO".equalsIgnoreCase(cStand) ? "ok" : "warn",
                "= " + (cStand.isEmpty() ? "(default YES = standalone)" : cStand));

        // --- Config files ---
        Path server = file("/usr/local/etc/kafka/server.properties");
        KafkaApi.addCheck(c, "server.properties", Files.isRegularFile(server) ? "ok" : "fail", I18n.tr("server.kafka.check.brokerConfig"));
        boolean kraftCfg = linesOf(server).stream().anyMatch(l -> l.startsWith("process.roles="));
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.kraftConfig"), kraftCfg ? "ok" : "fail",
                I18n.tr(kraftCfg ? "server.kafka.check.rolesOk" : "server.kafka.check.rolesMissing"));
        String metaVer = metaValue("version");
        String clusterId = metaValue("cluster.id");
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.storage"), "1".equals(metaVer) ? "ok" : "fail",
                "1".equals(metaVer)
                        ? "version=1, cluster.id " + (clusterId == null ? "" : clusterId)
                        : (metaVer == null || metaVer.isEmpty() ? I18n.tr("server.kafka.check.metaMissing", Map.of("tool", KAFKA_STORAGE))
                                                                : I18n.tr("server.kafka.check.metaBad", Map.of("version", metaVer))));
        KafkaApi.addCheck(c, "connect-distributed.properties", Files.isRegularFile(file("/usr/local/etc/kafka/connect-distributed.properties")) ? "ok" : "fail",
                I18n.tr("server.kafka.check.connectFile"));
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.dataDir"), Files.isDirectory(file("/var/db/kafka"), LinkOption.NOFOLLOW_LINKS) ? "ok" : "fail",
                I18n.tr("server.kafka.check.dataDirDetail"));

        // --- Ports (the truth about what is running) ---
        boolean zkUp = answers.test("controller");
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.controllerPort"), zkUp ? "ok" : "fail", I18n.tr(zkUp ? "server.kafka.svc.up" : "server.kafka.svc.down"));
        boolean kUp = answers.test("kafka");
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.kafkaPort"), kUp ? "ok" : "fail", I18n.tr(kUp ? "server.kafka.svc.up" : "server.kafka.svc.down"));
        boolean cUp = answers.test("connect");
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.connectPort"), cUp ? "ok" : "fail", I18n.tr(cUp ? "server.kafka.svc.up" : "server.kafka.svc.down"));

        // --- KRaft quorum: in combined mode the leader is the node itself ---
        if (kUp) {
            String quorum = quorum();
            KafkaApi.addCheck(c, "Quorum KRaft", quorum.contains("LeaderId") ? "ok" : "warn",
                    quorum.isEmpty() ? I18n.tr("server.kafka.check.quorumNone") : quorum.replace("\n", "  "));
        }

        // --- Connect REST + Debezium ---
        if (cUp) {
            // Only the panel and Kafka Connect (KafkaAuth): on, and whoever has no password really refused.
            boolean authOn = org.daemoxcp.web.system.KafkaAuth.on();
            int without = org.daemoxcp.web.system.KafkaConnect.callWithout("GET", "/connectors").status();
            KafkaApi.addCheck(c, I18n.tr("server.kafka.check.auth"), authOn && without == 401 ? "ok" : "warn",
                    I18n.tr(!authOn ? "server.kafka.check.authOff" : without == 401 ? "server.kafka.check.authOn" : "server.kafka.check.authOpen"));
            String rest = org.daemoxcp.web.system.KafkaConnect.get("/").body();
            KafkaApi.addCheck(c, "Connect REST API (8083)", rest.contains("version") ? "ok" : "warn", I18n.tr(rest.isEmpty() ? "server.kafka.check.noAnswer" : "server.kafka.check.answers"));
            String plugins = org.daemoxcp.web.system.KafkaConnect.get("/connector-plugins").body();
            KafkaApi.addCheck(c, I18n.tr("server.kafka.check.debezium"), plugins.toLowerCase(java.util.Locale.ROOT).contains("mysql") ? "ok" : "warn",
                    I18n.tr(plugins.toLowerCase(java.util.Locale.ROOT).contains("mysql") ? "server.kafka.check.loaded" : "server.kafka.check.notLoaded"));
            List<String> conns = org.daemoxcp.web.system.KafkaConnect.connectors();
            // No connector yet is not a problem (a new installation, after a reset): only Connect not answering is.
            KafkaApi.addCheck(c, I18n.tr("server.kafka.check.connectors"), conns == null ? "warn" : "ok",
                    conns == null ? I18n.tr("server.kafka.check.noAnswer")
                                  : conns.isEmpty() ? I18n.tr("server.kafka.check.noConnectors") : String.join(", ", conns));
        }

        // --- History log (this is how you find out WHEN something changes) ---
        int ok = 0, warn = 0, fail = 0;
        for (int i = 0; i < c.length(); i++) {
            String s = c.getJSONObject(i).getString("status");
            if ("ok".equals(s)) ok++; else if ("warn".equals(s)) warn++; else fail++;
        }
        history("health: " + ok + " ok, " + warn + " warn, " + fail + " fail | pkg kafka=" + (kafkaPkg ? 1 : 0)
                + " | ports controller=" + (zkUp ? 1 : 0) + " kafka=" + (kUp ? 1 : 0) + " connect=" + (cUp ? 1 : 0));
        return c;
    }

    /** The health check's history, in /var/log (a folder only root writes). */
    static final String HEALTH_LOG = "/var/log/panel-kafka-health.log";

    /** One line at the end of the health check's history, with the machine's time as the other lines of the file. */
    private static void history(String line) {
        String when = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        try {
            Files.writeString(file(HEALTH_LOG), when + " " + line + "\n", java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
        } catch (java.io.IOException | RuntimeException e) {
            KafkaApi.LOGGER.warning("[Kafka] the health check's line was not written: " + e.getClass().getSimpleName());
        }
    }

    /** The JDKs installed (/usr/local/openjdk*), two spaces between them; empty when none. */
    private static String jdks() {
        List<String> found = new ArrayList<>();
        try (var dirs = Files.newDirectoryStream(file("/usr/local"), "openjdk*")) {
            for (Path d : dirs) if (Files.isDirectory(d)) found.add("/usr/local/" + d.getFileName());
        } catch (java.io.IOException e) {
            return "";
        }
        java.util.Collections.sort(found);
        return String.join("  ", found);
    }

    private static boolean executable(String absolute) {
        Path p = file(absolute);
        return Files.isRegularFile(p) && Files.isExecutable(p);
    }

    /** A file's lines, none when it cannot be read. */
    static List<String> linesOf(Path p) {
        try {
            return Files.readAllLines(p);
        } catch (java.io.IOException | RuntimeException e) {
            return List.of();
        }
    }

    /**
     * A value of the KRaft storage's meta.properties, read without following a link (/var/db/kafka is kafka's, and
     * root reads it); null when the file or the value is not there.
     */
    static String metaValue(String key) {
        Path meta = file("/var/db/kafka/meta.properties");
        if (!Files.isRegularFile(meta, LinkOption.NOFOLLOW_LINKS)) return null;
        try (var in = Files.newInputStream(meta, LinkOption.NOFOLLOW_LINKS)) {
            java.util.Properties p = new java.util.Properties();
            p.load(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
            String v = p.getProperty(key);
            return v == null ? null : v.strip();
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }
}
