package org.daemoxcp.web.system;

import org.daemoxcp.web.security.PanelSecrets;
import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

import java.io.IOException;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * Only the panel and Kafka Connect talk to Kafka (26/11/2026, the owner's choice).
 *
 * <p>Kafka (9092, 9093) and Kafka Connect (8083) listened on the loopback without authentication: every program of
 * the server, the sites' PHP included, could read the topics (the rows of the captured databases), create or delete
 * connectors, and read their configurations, MySQL passwords included. Now:
 * <ul>
 *   <li>the broker's listener is SASL_PLAINTEXT with PLAIN, and two users exist: {@code panel} (the panel's commands,
 *       and the broker itself) and {@code connect} (Kafka Connect and Debezium's schema history); the KRaft
 *       controller's listener asks for a password too;</li>
 *   <li>Kafka Connect's REST API asks for a password (BasicAuthSecurityRestExtension, part of the package), that only
 *       the panel has;</li>
 *   <li>a connector's MySQL password and Kafka password are not in its configuration: it names a file
 *       ({@code ${file:...}}) that only root and the kafka user read.</li>
 * </ul>
 * PLAIN and not SCRAM, measured on 26/11/2026 with Kafka 4.3.1 (one KRaft node): the SCRAM users created with
 * kafka-configs were in the metadata log, but after a restart of the broker it no longer knew them, and every client
 * was refused. With PLAIN the users are in server.properties (root and kafka only), so a restart, the full reset and
 * the move to a new cluster keep them. PLAIN sends the password as it is, here only over the loopback, which a user
 * without root cannot read.
 *
 * <p>The passwords are made by the panel and kept in its secrets file ({@link PanelSecrets#generated}); the files under
 * {@link #DIR} are written from them. The commands carry them through a file ({@code --command-config}), never on the
 * command line, which every user of the machine can read (ps).
 *
 * <p>The switch on an installation without authentication (at startup, and right after an installation): the
 * configuration gets the authentication, Kafka and Kafka Connect restart, the panel checks that it gets in with its
 * password and that nobody gets in without; the connectors move their passwords to files. If a step fails, the
 * configuration goes back as it was and the services restart without authentication; the log says why. A Kafka the
 * administrator stopped stays stopped: it starts with the authentication when they start it.
 */
public final class KafkaAuth {

    private static final Logger LOGGER = Logger.getLogger(KafkaAuth.class.getName());

    /** Where the authentication files live: root:kafka 0750. */
    public static final String DIR = "/usr/local/etc/kafka/auth";
    static final String ETC = "/usr/local/etc/kafka";
    static final String BIN = "/usr/local/share/java/kafka/bin";
    public static final String BOOTSTRAP = "127.0.0.1:9092";

    /** The first line of every piece this class adds: how a configuration with the authentication is recognised. */
    public static final String MARKER = "# Authentication (" + Product.NAME + ", KafkaAuth): only the panel and Kafka Connect.";

    // Variables only so that the tests can work in a folder of their own.
    static Path dir = Path.of(DIR);
    static Path etc = Path.of(ETC);
    /** The group Kafka reads its files through (the package's); another one in the tests, on a system without Kafka. */
    static String group = "kafka";

    static final String PLAIN = "org.apache.kafka.common.security.plain.PlainLoginModule";

    private KafkaAuth() {}

    // ===================== The files, from the passwords (pure) =====================

    static String jaas(String module, String user, String password) {
        return module + " required username=\"" + user + "\" password=\"" + password + "\";";
    }

    /** Added at the end of server.properties: the later lines win over the PLAINTEXT ones above them. */
    static String serverPiece(String panel, String connect, String controller) {
        return MARKER + "\n"
                + "listeners=SASL_PLAINTEXT://" + BOOTSTRAP + ",CONTROLLER://127.0.0.1:9093\n"
                + "advertised.listeners=SASL_PLAINTEXT://" + BOOTSTRAP + "\n"
                + "listener.security.protocol.map=SASL_PLAINTEXT:SASL_PLAINTEXT,CONTROLLER:SASL_PLAINTEXT\n"
                + "inter.broker.listener.name=SASL_PLAINTEXT\n"
                + "sasl.enabled.mechanisms=PLAIN\n"
                + "sasl.mechanism.inter.broker.protocol=PLAIN\n"
                + "listener.name.sasl_plaintext.plain.sasl.jaas.config=" + PLAIN + " required username=\"panel\" password=\""
                + panel + "\" user_panel=\"" + panel + "\" user_connect=\"" + connect + "\";\n"
                + "sasl.mechanism.controller.protocol=PLAIN\n"
                + "listener.name.controller.sasl.enabled.mechanisms=PLAIN\n"
                + "listener.name.controller.plain.sasl.jaas.config=" + PLAIN + " required username=\"controller\" password=\""
                + controller + "\" user_controller=\"" + controller + "\";\n";
    }

    /** Added at the end of connect-distributed.properties. */
    static String connectPiece(String connect) {
        StringBuilder b = new StringBuilder(MARKER).append('\n');
        for (String prefix : List.of("", "producer.", "consumer.", "admin.")) {
            b.append(prefix).append("security.protocol=SASL_PLAINTEXT\n")
             .append(prefix).append("sasl.mechanism=PLAIN\n")
             .append(prefix).append("sasl.jaas.config=").append(jaas(PLAIN, "connect", connect)).append('\n');
        }
        b.append("config.providers=file\n")
         .append("config.providers.file.class=org.apache.kafka.common.config.provider.FileConfigProvider\n")
         .append("config.providers.file.param.allowed.paths=").append(DIR).append('\n')
         .append("rest.extension.classes=org.apache.kafka.connect.rest.basic.auth.extension.BasicAuthSecurityRestExtension\n");
        return b.toString();
    }

    /** The panel's commands: with the password, or without when the authentication is not on yet. */
    static String panelClient(String panel, boolean on) {
        if (!on) return "security.protocol=PLAINTEXT\n";
        return "security.protocol=SASL_PLAINTEXT\nsasl.mechanism=PLAIN\nsasl.jaas.config=" + jaas(PLAIN, "panel", panel) + "\n";
    }

    /** Read by Kafka Connect through ${file:...}: Debezium's schema history logs in as connect. */
    static String connectClient(String connect) {
        return "sasl.jaas.config=" + jaas(PLAIN, "connect", connect) + "\n";
    }

    static String restPasswords(String rest) { return "panel: " + rest + "\n"; }

    static String connectJaas() {
        return "KafkaConnect {\n  org.apache.kafka.connect.rest.basic.auth.extension.PropertyFileLoginModule required\n  file=\""
                + DIR + "/connect-rest.passwords\";\n};\n";
    }

    /** A command's output for the log, without any password (Kafka repeats the configuration it refuses). Pure. */
    static String redact(String output) {
        if (output == null) return "";
        return output.replaceAll("(?i)(password\\s*=\\s*)\"[^\"]*\"", "$1\"<hidden>\"")
                .replaceAll("(?i)(password\\s*=\\s*)[^,\\]\\s\"]+", "$1<hidden>")
                .replaceAll("(?i)(user_[a-z0-9_]+\\s*=\\s*)\"[^\"]*\"", "$1\"<hidden>\"");
    }

    /** The text without the piece this class added (from its MARKER to the end). Pure. */
    static String withoutPiece(String text) {
        int at = text.indexOf(MARKER);
        if (at < 0) return text;
        String before = text.substring(0, at);
        return before.endsWith("\n\n") ? before.substring(0, before.length() - 1) : before;
    }

    /** The name a line gives a value to; "" for a comment or an empty line. */
    private static String name(String line) {
        String l = line.strip();
        return l.startsWith("#") || l.startsWith("!") || l.indexOf('=') < 1 ? "" : l.substring(0, l.indexOf('=')).strip();
    }

    private static final java.util.regex.Pattern LOGIN = java.util.regex.Pattern.compile("(password|user_[A-Za-z0-9_-]+)=\"([^\"]*)\"");

    /** The passwords of a line, by the name each has there; none for a line that logs nobody in. Pure. */
    private static Map<String, String> logins(String line) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        if (!name(line).endsWith("sasl.jaas.config")) return out;
        var m = LOGIN.matcher(line);
        while (m.find()) out.put(m.group(1), m.group(2));
        return out;
    }

    /** The lines from the MARKER on that give a value to something the panel's piece names, their passwords not shown; "" without a MARKER. Pure. */
    static String lines(String text, String piece) {
        int at = text.indexOf(MARKER);
        if (at < 0) return "";
        List<String> names = piece.lines().map(KafkaAuth::name).toList();
        return MARKER + "\n" + text.substring(at).lines().map(String::strip).filter(l -> !name(l).isEmpty() && names.contains(name(l)))
                .map(l -> logins(l).isEmpty() ? l : LOGIN.matcher(l).replaceAll("$1=\"\u2026\"")).collect(java.util.stream.Collectors.joining("\n"));
    }

    /** The configuration with the panel's piece, whole: in the place of the one it has, or at its end. The lines somebody added after it stay after it. Pure. */
    static String withPiece(String text, String piece) {
        int at = text.indexOf(MARKER);
        List<String> names = piece.lines().map(KafkaAuth::name).toList();
        String after = at < 0 ? "" : text.substring(at).lines().filter(l -> !l.strip().equals(MARKER) && (name(l).isEmpty() || !names.contains(name(l))))
                .map(l -> l + "\n").collect(java.util.stream.Collectors.joining());
        return withoutPiece(text) + "\n" + piece + after;
    }

    /** The same configuration with the passwords of this piece in place of others: no other word of it changes. Pure. */
    static String withPasswords(String text, String piece) {
        int at = text.indexOf(MARKER);
        if (at < 0) return text;
        Map<String, Map<String, String>> ours = new java.util.HashMap<>();
        piece.lines().filter(l -> !logins(l).isEmpty()).forEach(l -> ours.put(name(l), logins(l)));
        return text.substring(0, at) + java.util.Arrays.stream(text.substring(at).split("\n", -1)).map(l -> {
            Map<String, String> give = ours.get(name(l));
            return give == null ? l : LOGIN.matcher(l).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(
                    m.group(1) + "=\"" + give.getOrDefault(m.group(1), m.group(2)) + "\""));
        }).collect(java.util.stream.Collectors.joining("\n"));
    }

    /**
     * Whether a configuration runs with the passwords of this piece: the lines from its MARKER on that log somebody in
     * give each of them (what else is in the piece may have been changed by hand, and a user added). Pure. False with other passwords: measured on 20/12/2026, an update's
     * way back put the panel's secrets of before back while Kafka kept the passwords given at the first start, and the
     * next start made new ones and wrote them only into the files of this folder; Kafka, Kafka Connect and the panel no
     * longer understood each other, and the start's Kafka work waited ten minutes for Connect.
     */
    static boolean runsWith(String text, String piece) {
        return text.contains(MARKER) && withPasswords(text, piece).equals(text);
    }

    /** kafka_connect_java_opts: the heap the administrator chose, plus the REST password's JAAS when it is on. Pure. */
    public static String connectJavaOpts(String heap, boolean on) {
        String h = heap == null ? "" : heap.replaceAll("\\s*-Djava\\.security\\.auth\\.login\\.config=\\S*", "").trim();
        return on ? (h + " -Djava.security.auth.login.config=" + DIR + "/connect-jaas.conf").trim() : h;
    }

    // ===================== What the rest of the panel uses =====================

    /** True when the broker's configuration has the authentication. */
    public static boolean on() {
        // The work part cannot read the broker's configuration: its client file, the copy root keeps of the panel's
        // (WorkPart.mirrorKafkaClient), logs in with a password exactly when the authentication is on.
        if (Shell.inWorkPart()) return workPartClientUsesPassword();
        try {
            return text(etc.resolve("server.properties")).contains(MARKER);
        } catch (IOException e) {
            return false;
        }
    }

    /** The same as separate arguments, for a command started without a shell (KafkaTopics, ROOT-REDUCTION.md stage 4). */
    public static java.util.List<String> cliArgList() {
        return java.util.List.of("--bootstrap-server", BOOTSTRAP, "--command-config", clientFile());
    }

    /** The panel's client file, read by root to give the work part its copy at start (WorkPart). */
    static String panelClientText() {
        try {
            Path f = dir.resolve("panel-client.properties");
            return Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS) ? Files.readString(f, StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** The same as separate arguments, for the consumer started without a shell (ROOT-REDUCTION.md stage 4b). */
    public static java.util.List<String> consumerArgList() {
        return java.util.List.of("--bootstrap-server", BOOTSTRAP, "--consumer.config", clientFile());
    }

    /** True when the work part's client file logs in with a password (SASL). */
    static boolean workPartClientUsesPassword() {
        try {
            Path f = WorkPart.kafkaClientFile();
            return Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS) && clientUsesPassword(Files.readString(f, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return false;
        }
    }

    /** True for a client file that logs in with a password: security.protocol=SASL_PLAINTEXT. Pure. */
    static boolean clientUsesPassword(String text) {
        if (text == null) return false;
        for (String line : text.split("\n"))
            if (line.strip().equals("security.protocol=SASL_PLAINTEXT")) return true;
        return false;
    }

    /**
     * The file of the panel's commands, written if missing (PLAINTEXT until the authentication is on), and only where
     * Kafka is installed: without its folder nothing is created, the commands fail as they would anyway.
     */
    static synchronized String clientFile() {
        // The work part reads the copy root keeps for it in work-config/ (WorkPart.mirrorKafkaClient): never root's file.
        if (Shell.inWorkPart()) return WorkPart.kafkaClientFile().toString();
        Path f = dir.resolve("panel-client.properties");
        // Until 18/12/2026 also on a server without Kafka: the first command built made /usr/local/etc/kafka/auth there
        // (seen by the suite on a clean install, through a test that builds the commands with a fake tool).
        if (!Files.isRegularFile(f) && Files.isDirectory(etc)) {
            try {
                ensureDir();
                write(f, panelClient(PanelSecrets.generated(PanelSecrets.KAFKA_PANEL_PASSWORD), on()), "rw-------", false);
            } catch (IOException e) {
                LOGGER.warning("[KafkaAuth] " + f + " not written: " + e.getClass().getSimpleName());
            }
        }
        return f.toString();
    }

    /**
     * The Authorization header for Kafka Connect's REST API (harmless while the API has no password). The password is
     * read, never made here: it is made with the authentication (writeFiles). Until 28/11/2026 a read of the Kafka page
     * with Kafka not installed wrote one into the panel's secrets, for a service that was not there.
     */
    public static String restAuthorization() {
        String p = PanelSecrets.get(PanelSecrets.KAFKA_REST_PASSWORD);
        return "Basic " + Base64.getEncoder().encodeToString(("panel:" + p).getBytes(StandardCharsets.UTF_8));
    }

    /** What a Debezium connector needs to write its schema history to a Kafka with authentication; empty without. */
    public static JSONObject schemaHistory() {
        JSONObject c = new JSONObject();
        if (!on()) return c;
        String ref = "${file:" + DIR + "/connect-client.properties:sasl.jaas.config}";
        for (String who : List.of("producer", "consumer")) {
            c.put("schema.history.internal." + who + ".security.protocol", "SASL_PLAINTEXT");
            c.put("schema.history.internal." + who + ".sasl.mechanism", "PLAIN");
            c.put("schema.history.internal." + who + ".sasl.jaas.config", ref);
        }
        return c;
    }

    /** The file that keeps a connector's MySQL password. */
    static Path secretFile(String connector) {
        return dir.resolve("connector-" + connector + ".properties");
    }

    /**
     * The value for database.password: a ${file:...} reference to a file only root and kafka read (FileConfigProvider,
     * configured with the authentication). Never the password itself (security review 01/12/2026, F45): until then, with
     * the authentication off, the password went into Connect's configuration in clear, and a site's user that kept
     * Kafka's port while the panel turned the authentication on made it fall back to off. Now, without the
     * authentication, or with the file not written, IllegalStateException: the connector is not created.
     */
    public static String connectorPassword(String connector, String password) {
        // The work part (stage 4b): root writes the file, in its folder, and says what goes into the configuration. A
        // refusal stops the creation: the password never goes into the configuration because root said no.
        if (Shell.inWorkPart()) {
            if (password == null || password.isEmpty()) return password;
            try {
                return WorkOps.call("kafka_connector_secret", new JSONObject().put("connector", connector).put("password", password))
                        .getString("value");
            } catch (IOException | org.json.JSONException e) {
                throw new IllegalStateException("the file of the connector's MySQL password was not written: " + e.getMessage(), e);
            }
        }
        if (password == null || password.isEmpty()) return password;
        if (!KafkaConnect.validName(connector)) throw new IllegalStateException("not a connector's name: " + connector);
        if (!on())
            throw new IllegalStateException(org.daemoxcp.web.i18n.I18n.tr("server.kafka.auth.offNoConnector"));
        try {
            Properties p = new Properties();
            p.setProperty("password", password);
            StringWriter w = new StringWriter();
            p.store(w, null);
            write(secretFile(connector), w.toString(), "rw-r-----", true);
            return "${file:" + secretFile(connector) + ":password}";
        } catch (IOException e) {
            LOGGER.warning("[KafkaAuth] the password file of " + connector + " not written: " + e.getClass().getSimpleName());
            throw new IllegalStateException(org.daemoxcp.web.i18n.I18n.tr("server.kafka.auth.secretNotWritten"), e);
        }
    }

    /** The connector's password file goes with it. */
    public static void removeConnectorSecret(String connector) {
        if (!KafkaConnect.validName(connector)) return;
        if (Shell.inWorkPart()) {
            try {
                WorkOps.call("kafka_connector_secret_remove", new JSONObject().put("connector", connector));
            } catch (IOException e) {
                LOGGER.warning("[KafkaAuth] the password file of " + connector + " not removed: " + e.getMessage());
            }
            return;
        }
        try { Files.deleteIfExists(secretFile(connector)); } catch (IOException ignored) { }
    }

    // ===================== Turning it on =====================

    private static void ensureDir() throws IOException {
        if (!Files.isDirectory(dir)) Files.createDirectories(dir);
        chown(dir, "root:kafka");
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-x---"));
    }

    /** Writes a file with its permissions set before the content goes in. */
    static void write(Path f, String content, String perms, boolean kafkaGroup) throws IOException {
        // AtomicReplace: a new file 0600 of a name nobody can guess, its group set before the move, synced. Until
        // 18/12/2026 the fixed name f.tmp, and chown run as a command whose failure nobody read: the file then went
        // in place root:wheel 0640, which Kafka cannot read.
        AtomicReplace.textIfOther(f, content, perms, kafkaGroup ? group : null);
        AtomicReplace.removeOldCopy(f.resolveSibling(f.getFileName() + ".tmp"));
        // The panel's client file has a copy for the work part, in its configuration folder (ROOT-REDUCTION.md stage 4).
        if (f.getFileName().toString().equals("panel-client.properties")) WorkPart.mirrorKafkaClient(content);
    }

    private static void chown(Path p, String owner) {
        Shell.run(Duration.ofSeconds(10), "/usr/sbin/chown", owner, p.toString());
    }

    /** The files of the authentication, from the panel's secrets. */
    static void writeFiles(boolean on) throws IOException {
        ensureDir();
        String panel = PanelSecrets.generated(PanelSecrets.KAFKA_PANEL_PASSWORD);
        String connect = PanelSecrets.generated(PanelSecrets.KAFKA_CONNECT_PASSWORD);
        String controller = PanelSecrets.generated(PanelSecrets.KAFKA_CONTROLLER_PASSWORD);
        String rest = PanelSecrets.generated(PanelSecrets.KAFKA_REST_PASSWORD);
        write(dir.resolve("server-auth.properties"), serverPiece(panel, connect, controller), "rw-r-----", true);
        write(dir.resolve("connect-auth.properties"), connectPiece(connect), "rw-r-----", true);
        write(dir.resolve("connect-client.properties"), connectClient(connect), "rw-r-----", true);
        write(dir.resolve("connect-rest.passwords"), restPasswords(rest), "rw-r-----", true);
        write(dir.resolve("connect-jaas.conf"), connectJaas(), "rw-r-----", true);
        write(dir.resolve("panel-client.properties"), panelClient(panel, on), "rw-------", false);
    }

    /** Counted down when the start's Kafka work is over ({@link #startAtBoot}): {@link #awaitStart}. */
    private static final java.util.concurrent.CountDownLatch startOver = new java.util.concurrent.CountDownLatch(1);
    private static volatile boolean startScheduled;

    /**
     * At startup, in a thread of its own: Kafka may take minutes to answer after a reboot. Then, in the same thread and
     * with the same turn, {@code connectorsOfBefore}: the changes to the connectors of before (their keystore, their
     * schema history's password, their own MySQL user), one after the other. Until 19/12/2026 the keystore's move ran in a thread of its own, with no turn, and
     * could write a connector's configuration over the one written here (its password moved into a file).
     */
    public static void startAtBoot(Runnable connectorsOfBefore) {
        startScheduled = true;
        StartWork.start("kafka-auth", () -> {
            // Turning it on restarts Kafka: with the Kafka turn (KafkaOperation), waiting up to ten minutes for it.
            String turn = "kafka-auth-" + System.nanoTime();
            boolean taken = false;
            try {
                for (int i = 0; i < 40 && !(taken = KafkaOperation.take(turn, org.daemoxcp.web.i18n.I18n.tr("server.kafka.turn.auth")) == null); i++)
                    Thread.sleep(15_000);
                if (!taken) {
                    LOGGER.warning("[KafkaAuth] not checked at this start: another Kafka operation kept the turn");
                    return;
                }
                try {
                    tend();
                } catch (Throwable e) {
                    LOGGER.warning("[KafkaAuth] not checked at this start: " + e.getClass().getSimpleName());
                }
                if (connectorsOfBefore != null) connectorsOfBefore.run();
            } catch (Throwable e) {
                LOGGER.warning("[KafkaAuth] the connectors of before not looked at this start: " + e.getClass().getSimpleName());
            } finally {
                if (taken) KafkaOperation.release(turn);
                startOver.countDown();
            }
        });
    }

    /**
     * Waits, at most {@code most}, for the start's Kafka work ({@link #startAtBoot}): SiteUserGrants reads the users the
     * connectors log in with after a connector of before got its own. True when it is over, or was never started (the
     * terminal menu).
     */
    public static boolean awaitStart(Duration most) throws InterruptedException {
        return !startScheduled || startOver.await(most.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * Kafka with its authentication: the files when it is on; the switch when it is not on yet. True when Kafka has
     * its authentication at the end.
     */
    public static synchronized boolean ensure() throws InterruptedException { return ensured(false); }

    /** Kafka asks for a password, in its two files: what somebody changed there, or took away, stays so. */
    static HandEdits.Place place() {
        Path conf = etc.resolve("server.properties"), connect = etc.resolve("connect-distributed.properties");
        return HandEdits.Place.part("kafka-password", conf, () -> !Files.isRegularFile(conf) ? null : there(),
                () -> org.daemoxcp.web.Main.dbManager != null && org.daemoxcp.web.Main.dbManager.isServiceInstalled("kafka") && Files.isRegularFile(conf) ? drawn() : null, () -> {
            try {
                ensured(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }).in(conf + ", " + connect, conf, connect).since(Redrawn.BEFORE);
    }

    /** The panel's part of the two files as it is, and as the panel writes it, without the passwords. */
    private static String there() throws IOException {
        Path connect = etc.resolve("connect-distributed.properties");
        return lines(text(etc.resolve("server.properties")), serverPiece("", "", "")) + (Files.isRegularFile(connect) ? "\n" + lines(text(connect), connectPiece("")) : "");
    }

    private static String drawn() {
        String server = serverPiece("x", "x", "x"), connect = connectPiece("x");
        return lines(server, server) + (Files.isRegularFile(etc.resolve("connect-distributed.properties")) ? "\n" + lines(connect, connect) : "");
    }

    /** One of the two files, byte for byte, whatever a hand wrote in it: Java reads such files in ISO 8859-1. */
    private static String text(Path file) throws IOException { return Files.readString(file, java.nio.charset.StandardCharsets.ISO_8859_1); }

    private static void put(Path file, String text) throws IOException {
        // Whole or not at all, root:kafka 0640 from the first byte: until 18/12/2026 written in place, then given
        // their group, so a stop half way left a server.properties Kafka could not start with.
        AtomicReplace.bytes(org.daemoxcp.web.util.LinkTarget.of(file), text.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), "rw-r-----", group);
    }

    /** At the start: the panel's part as this version writes it, unless somebody changed it; then only its passwords, when they are not the panel's. */
    static void tend() throws InterruptedException {
        if (!HandEdits.tend(place()) && on()) ensured(false);
    }

    private static synchronized boolean ensured(boolean whole) throws InterruptedException {
        boolean on = turnedOn(whole);
        HandEdits.settle(java.util.List.of(place()));
        return on;
    }

    private static boolean turnedOn(boolean whole) throws InterruptedException {
        if (org.daemoxcp.web.Main.dbManager == null || !org.daemoxcp.web.Main.dbManager.isServiceInstalled("kafka")) return false;
        if (!Files.isRegularFile(etc.resolve("server.properties"))) return false;
        // pf's rule for Kafka's ports, with Kafka's user, before any restart (PfPolicy.KAFKA_OWNER, F27, F40): an
        // installation made its user just now. Nothing changes when the rule is there.
        org.daemoxcp.web.security.PfPolicy.ensure();
        try {
            if (on()) {
                writeFiles(true);      // the files from the secrets, in case one went missing
                boolean same = samePasswords();
                if (same && (!whole || there().equals(drawn()))) return true;
                // Kafka asks for passwords the panel no longer has (runsWith): they are given again, as at the switch.
                if (!same) LOGGER.info("[KafkaAuth] Kafka and Kafka Connect run with passwords that are not the panel's (its secrets were put back"
                        + " from a copy, as an update's way back does): they get the panel's again");
                return turnOn(whole);
            }
        } catch (IOException e) {
            LOGGER.warning("[KafkaAuth] the files not written: " + e.getClass().getSimpleName());
            return on();
        }
        LOGGER.info("[KafkaAuth] Kafka has no authentication yet: turning it on (only the panel and Kafka Connect)");
        return turnOn(true);
    }

    /**
     * Whether Kafka, and Kafka Connect when it is installed, run with the panel's passwords: their configurations hold the
     * pieces its secrets give (runsWith).
     */
    static boolean samePasswords() throws IOException {
        String panel = PanelSecrets.generated(PanelSecrets.KAFKA_PANEL_PASSWORD);
        String connect = PanelSecrets.generated(PanelSecrets.KAFKA_CONNECT_PASSWORD);
        String controller = PanelSecrets.generated(PanelSecrets.KAFKA_CONTROLLER_PASSWORD);
        if (!runsWith(text(etc.resolve("server.properties")), serverPiece(panel, connect, controller))) return false;
        Path c = etc.resolve("connect-distributed.properties");
        return !Files.isRegularFile(c) || runsWith(text(c), connectPiece(connect));
    }

    /** True when the rc.d service runs. */
    static boolean running(String service) {
        return Shell.run(Duration.ofSeconds(20), "/usr/sbin/service", service, "status").success();
    }

    /** kafka_connect_java_opts as it is, "" when it is not set (sysrc's error message is not a value). */
    static String connectOptsNow() {
        String v = Shell.run(Duration.ofSeconds(10), "sh", "-c", "/usr/sbin/sysrc -n kafka_connect_java_opts 2>/dev/null").outputTrim();
        return v.startsWith("sysrc:") ? "" : v;
    }

    static void setConnectOpts(String opts) {
        if (opts == null || opts.isBlank()) Shell.run(Duration.ofSeconds(10), "sh", "-c", "sysrc -x kafka_connect_java_opts 2>/dev/null");
        else Shell.run(Duration.ofSeconds(10), "/usr/sbin/sysrc", "kafka_connect_java_opts=" + opts);
    }

    /**
     * The switch, step by step, with the way back. The same steps give Kafka the panel's passwords again when it runs with
     * others (ensure): {@code whole}, the panel's piece takes the place of the one of before; otherwise only its passwords change.
     */
    static boolean turnOn(boolean whole) throws InterruptedException {
        Path server = etc.resolve("server.properties"), connect = etc.resolve("connect-distributed.properties");
        String serverBefore, connectBefore;
        try {
            writeFiles(false);
            serverBefore = text(server);
            connectBefore = Files.isRegularFile(connect) ? text(connect) : null;
        } catch (IOException e) {
            LOGGER.warning("[KafkaAuth] not turned on: " + e.getClass().getSimpleName());
            return false;
        }
        String optsBefore = connectOptsNow();
        boolean kafkaWasRunning = running("kafka"), connectWasRunning = running("kafka_connect");
        try {
            String piece = Files.readString(dir.resolve("server-auth.properties")), connectPiece = Files.readString(dir.resolve("connect-auth.properties"));
            put(server, whole ? withPiece(serverBefore, piece) : withPasswords(serverBefore, piece));
            if (connectBefore != null) put(connect, whole || !connectBefore.contains(MARKER) ? withPiece(connectBefore, connectPiece) : withPasswords(connectBefore, connectPiece));
            write(dir.resolve("panel-client.properties"), panelClient(PanelSecrets.generated(PanelSecrets.KAFKA_PANEL_PASSWORD), true), "rw-------", false);
        } catch (IOException e) {
            putBack(server, serverBefore, connect, connectBefore, optsBefore, kafkaWasRunning, connectWasRunning,
                    "the configuration not written: " + e.getClass().getSimpleName());
            return false;
        }
        setConnectOpts(connectJavaOpts(optsBefore, true));
        if (!kafkaWasRunning) {
            LOGGER.info("[KafkaAuth] DONE: Kafka is stopped; it starts with the authentication when it is started");
            return true;
        }
        // Stopped for sure (KafkaConnectStop): a Connect left half stopped kept its JVM and no longer answered.
        if (!KafkaConnectStop.stop()) {
            putBack(server, serverBefore, connect, connectBefore, optsBefore, true, connectWasRunning, "Kafka Connect does not stop");
            return false;
        }
        Shell.run(Duration.ofSeconds(120), "/usr/sbin/service", "kafka", "restart");
        if (!kafkaAnswers(true)) {
            putBack(server, serverBefore, connect, connectBefore, optsBefore, true, connectWasRunning, "Kafka does not answer with the password");
            return false;
        }
        if (connectWasRunning && connectBefore != null) {
            Shell.run(Duration.ofSeconds(120), "/usr/sbin/service", "kafka_connect", "start");
            if (!connectAnswers()) {
                putBack(server, serverBefore, connect, connectBefore, optsBefore, true, true, "Kafka Connect does not answer with the password");
                return false;
            }
        }
        // Nobody without the password.
        boolean refused = !run(topicsList(false)).success();
        int restWithout = connectWasRunning ? KafkaConnect.callWithout("GET", "/connectors").status() : 0;
        LOGGER.info("[KafkaAuth] DONE: Kafka and Kafka Connect ask for a password; without it Kafka "
                + (refused ? "refuses" : "STILL ANSWERS") + (connectWasRunning ? ", Kafka Connect answers " + restWithout : ""));
        // The connectors of before get the password at the start, after their keystore's move (RootPartStart,
        // moveConnectors): not here, where Connect could not yet open the keystore they name.
        return true;
    }

    /** Kafka answers the panel (with its password, or without), within two minutes. */
    static boolean kafkaAnswers(boolean withPassword) throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            Thread.sleep(3000);
            if (listening(9092) && run(topicsList(withPassword)).success()) return true;
        }
        return false;
    }

    /** Kafka listens on this port of the loopback within two minutes (it may ask for passwords the panel does not have). */
    static boolean listensWithin(int port) throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            Thread.sleep(3000);
            if (listening(port)) return true;
        }
        return false;
    }

    /** Kafka Connect's REST API answers the panel, within two minutes. */
    static boolean connectAnswers() throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            Thread.sleep(3000);
            if (KafkaConnect.up()) return true;
        }
        return false;
    }

    /**
     * The connectors created before: schema history with the password, MySQL password in a file. At every start, after
     * the keystore's move (DebeziumTls.migrateTls) and before their own MySQL user (ConnectorOwnUsers), with the Kafka turn:
     * Kafka Connect tries a configuration's MySQL login before it takes it, and a connector of FreeBSD Web Panel names a
     * keystore in MySQL's certificate folder, which Connect can no longer open after the first start. Until 19/12/2026 this
     * ran once, right after Kafka's password was turned on, before the keystore's move: Connect refused the configuration
     * (500), nobody said so, and the connector's task, its schema history without the password, failed for good (the
     * rehearsal of the real server's update, try 3). A connector Connect refuses is now said in the log.
     */
    public static void moveConnectors() {
        if (!on()) return;
        List<String> names = KafkaConnect.connectors();
        if (names == null) return;
        int moved = 0;
        for (String n : names) {
            JSONObject c = KafkaConnect.config(n);
            if (!c.optString("connector.class").contains("MySqlConnector")) continue;
            boolean changed = false;
            JSONObject history = schemaHistory();
            for (String k : history.keySet()) {
                if (!history.getString(k).equals(c.optString(k))) { c.put(k, history.getString(k)); changed = true; }
            }
            String pw = c.optString("database.password", "");
            if (!pw.isEmpty() && !pw.startsWith("${file:")) {
                try {
                    String ref = connectorPassword(n, pw);
                    if (!ref.equals(pw)) { c.put("database.password", ref); changed = true; }
                } catch (IllegalStateException e) {
                    LOGGER.warning("[KafkaAuth] " + n + ": its MySQL password stays in its configuration (" + e.getMessage() + ")");
                }
            }
            if (!changed) continue;
            KafkaConnect.Reply r = KafkaConnect.putJson(KafkaConnect.connectorPath(n, "/config"), c.toString());
            if (r.ok()) moved++;
            else LOGGER.warning("[KafkaAuth] the connector " + n + " does not write its schema history with the password: Kafka Connect"
                    + " refused its configuration (" + r.status() + (refusal(r.body(), pw).isEmpty() ? "" : ": " + refusal(r.body(), pw)) + ")");
        }
        if (moved > 0) LOGGER.info("[KafkaAuth] DONE: " + moved + " connectors write their schema history with the password, and their MySQL password is in a file");
    }

    /** Kafka Connect's message for a refused configuration, on one line, at most 200 characters, without the password. */
    static String refusal(String body, String password) {
        String m;
        try {
            m = new JSONObject(body == null ? "" : body).optString("message", "");
        } catch (RuntimeException e) {
            m = "";
        }
        if (password != null && !password.isEmpty()) m = m.replace(password, "<password>");
        m = m.replaceAll("[\\r\\n\\t]+", " ").replaceAll("[^\\x20-\\x7E]", "?").trim();
        return m.length() > 200 ? m.substring(0, 200) + "..." : m;
    }

    private static void putBack(Path server, String serverBefore, Path connect, String connectBefore, String optsBefore,
                                boolean kafkaWasRunning, boolean connectWasRunning, String why) throws InterruptedException {
        // Kafka had passwords before (the panel's given again, ensure): they stay as they were, and the panel's client keeps
        // its own; nobody without a password gets in meanwhile.
        boolean hadPasswords = serverBefore.contains(MARKER);
        try {
            put(server, serverBefore);
            if (connectBefore != null) put(connect, connectBefore);
            write(dir.resolve("panel-client.properties"), hadPasswords ? panelClient(PanelSecrets.generated(PanelSecrets.KAFKA_PANEL_PASSWORD), true)
                    : panelClient("", false), "rw-------", false);
        } catch (IOException e) {
            LOGGER.severe("[KafkaAuth] the configuration NOT put back: " + e.getClass().getSimpleName());
        }
        setConnectOpts(optsBefore);
        if (kafkaWasRunning) {
            KafkaConnectStop.stop();
            Shell.run(Duration.ofSeconds(120), "/usr/sbin/service", "kafka", "restart");
            boolean kafka = hadPasswords ? listensWithin(9092) : kafkaAnswers(false);
            if (connectWasRunning && connectBefore != null) {
                Shell.run(Duration.ofSeconds(120), "/usr/sbin/service", "kafka_connect", "start");
                if (!connectAnswers()) LOGGER.severe("[KafkaAuth] Kafka Connect does not answer after the way back: look at service kafka_connect status");
            }
            if (!kafka) LOGGER.severe("[KafkaAuth] Kafka does not answer after the way back: look at service kafka status");
        }
        if (hadPasswords) LOGGER.warning("[KafkaAuth] the panel's passwords not given to Kafka (" + why + "): Kafka is as it was, with"
                + " passwords the panel does not have; the next start tries again");
        else LOGGER.warning("[KafkaAuth] not turned on (" + why + "): Kafka is as it was, without a password");
    }

    // ===================== Helpers =====================

    /**
     * kafka-topics.sh --list as words, with the password (the panel's file) or without (a file saying PLAINTEXT). Until
     * 18/12/2026 one line of text for sh, the file's path pasted in (MAIL-PARITY.md stage 5).
     */
    static String[] topicsList(boolean withPassword) {
        Path f = dir.resolve(withPassword ? "panel-client.properties" : "plaintext-client.properties");
        if (!withPassword) {
            try {
                ensureDir();
                write(f, "security.protocol=PLAINTEXT\n", "rw-------", false);
            } catch (IOException e) {
                LOGGER.warning("[KafkaAuth] " + f + " not written: " + e.getClass().getSimpleName());
            }
        }
        return new String[]{BIN + "/kafka-topics.sh", "--bootstrap-server", BOOTSTRAP, "--command-config", f.toString(), "--list"};
    }

    /** A Kafka command given as words, a minute at most, its output with its errors (the words as "$@", not text). */
    static Shell.Result run(String... command) {
        return Shell.runShellWith(Duration.ofSeconds(60), "timeout -f 55 \"$@\" 2>&1", command);
    }

    static boolean listening(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** The last line of an output, for the log: without passwords ({@link #redact}). */
    private static String lastLine(String output) {
        if (output == null || output.isBlank()) return "";
        String[] l = output.strip().split("\n");
        return redact(l[l.length - 1]);
    }
}
