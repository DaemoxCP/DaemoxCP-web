package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Kafka and Debezium taken away from the server, from the Kafka page (26/11/2026): the way back of the installation,
 * guided, with a log, as a person would do it by hand. Measured on the VM over several installs and removals before
 * it was written (the inventory of packages, files, users and settings the same as before the installation).
 *
 * <p>What goes, in this order:
 * <ol>
 *   <li>every connector, with the MySQL user of its own (DebeziumUser), and the cdc_ users left by connectors that are
 *       gone (except those a saved backup still names);</li>
 *   <li>the services, stopped, and what is left of the kafka user's processes (by PID, KafkaProcesses);</li>
 *   <li>their rc.conf settings;</li>
 *   <li>the kafka package (unlocked first: the panel protects it), and bash only when it came as a dependency and
 *       nothing else needs it;</li>
 *   <li>the folders the installation made (data, logs, settings with the passwords, the Debezium plugin, the kafka
 *       user's home, the log-rotation cron file);</li>
 *   <li>the /etc/hosts lines the installation added, the ones it noted, and no other;</li>
 *   <li>the kafka user and group, which pkg leaves;</li>
 *   <li>the passwords in the panel's secrets file, and the panel's note that Kafka is installed.</li>
 * </ol>
 * What stays, said on the page: the saved backups of the connectors (/root/kafka-migration-backup), the presets, the
 * librdkafka library (PHP's rdkafka extension may use it), MySQL as it is.
 *
 * <p>A package that does not go away stops everything after it: files are not removed from under a Kafka that is
 * still installed.
 */
public final class KafkaUninstall {

    private static final Logger LOGGER = Logger.getLogger(KafkaUninstall.class.getName());

    /** The /etc/hosts lines the installation added (KafkaScript writes them here). */
    public static final String HOSTS_RECORD = "/var/db/" + Product.SLUG + "/kafka-hosts-added";

    /**
     * The folders and files the installation made, removed whole. The pid files and the JVM's folder too: Kafka runs as
     * kafka and cannot remove its pid files from /var/run, so they stayed after the uninstall, owned by a user that no
     * longer exists (found on the VM, 28/11/2026).
     */
    static final List<String> PATHS = List.of("/var/db/kafka", "/var/log/kafka", "/var/run/kafka", "/usr/local/kafka",
            "/usr/local/etc/kafka", "/usr/local/share/kafka/plugins/debezium", "/usr/local/etc/cron.d/kafka-logs",
            "/var/log/panel-kafka-health.log", "/var/run/kafka.pid", "/var/run/kafka_connect.pid", "/tmp/hsperfdata_kafka");
    /** Folders removed only when they are left empty (another program may have put something there). */
    static final List<String> IF_EMPTY = List.of("/usr/local/share/kafka/plugins", "/usr/local/share/kafka", "/usr/local/etc/cron.d");
    /** The rc.conf settings the installation and the panel write. */
    static final List<String> RC_SETTINGS = List.of("kafka_enable", "kafka_connect_enable", "kafka_connect_config",
            "kafka_connect_standalone", "kafka_connect_java_opts", "kafka_java_opts");
    /** The secrets that belong to Kafka. */
    static final List<String> SECRETS = List.of(org.daemoxcp.web.security.PanelSecrets.KAFKA_PANEL_PASSWORD,
            org.daemoxcp.web.security.PanelSecrets.KAFKA_CONNECT_PASSWORD, org.daemoxcp.web.security.PanelSecrets.KAFKA_CONTROLLER_PASSWORD,
            org.daemoxcp.web.security.PanelSecrets.KAFKA_REST_PASSWORD, org.daemoxcp.web.security.PanelSecrets.DEBEZIUM_TLS_PASSWORD);

    /** Runs a command: Shell.run, or a fake one in the tests. */
    interface Runner { Shell.Result run(Duration timeout, String... cmd); }
    static Runner runner = Shell::run;
    /** Where the paths are: the root, or a folder in the tests. */
    static Path root = Path.of("/");

    /**
     * What the uninstall reaches besides files and commands: Kafka Connect's REST API, MySQL and the kafka user's
     * processes. A test answers for them. Until 29/11/2026 the uninstall's test reached the real ones: on the VM, where
     * Kafka runs, the suite ended the real Kafka and Kafka Connect (KafkaProcesses.endLeftovers: "4 processes of the
     * kafka user still there after the services stopped ... asked to end", and Kafka down until started by hand), and it
     * asked the real Connect for its connectors to delete and MySQL for the connectors' users to drop, refused only
     * because the test's folder has neither the REST password nor root's MySQL access.
     */
    interface Live {
        /** The connectors' names, or null when Kafka Connect does not answer. */
        List<String> connectors();
        boolean deleteWithItsUser(String connector);
        /** The cdc_ users left by connectors that are gone, dropped: how many, -1 when MySQL did not say. */
        int dropConnectorUsers();
        /** What is left of the kafka user's processes, ended: how many there were. */
        int endLeftovers();
    }

    static Live live = new Live() {
        @Override public List<String> connectors() { return KafkaConnect.connectors(); }
        @Override public boolean deleteWithItsUser(String connector) { return KafkaConnect.deleteWithItsUser(connector); }
        @Override public int dropConnectorUsers() { return DebeziumUser.dropAllOwn(); }
        @Override public int endLeftovers() { return KafkaProcesses.endLeftovers(); }
    };

    private KafkaUninstall() {}

    /** What the uninstall would take away and what it keeps, without changing anything. */
    public static JSONObject preview() {
        List<String> connectors = KafkaConnect.connectors();
        JSONArray paths = new JSONArray();
        for (String p : PATHS) if (Files.exists(at(p))) paths.put(p);
        return new JSONObject().put("success", true)
                .put("connectors", connectors == null ? JSONObject.NULL : new JSONArray(connectors))
                .put("packages", new JSONArray(packagesToRemove()))
                .put("paths", paths)
                .put("hostsLines", new JSONArray(hostsAdded()))
                .put("backups", Files.isDirectory(at(DebeziumUser.BACKUP_ROOT)));
    }

    /** The packages that go: kafka, and bash only when it came with it and nothing else needs it. */
    static List<String> packagesToRemove() {
        List<String> out = new ArrayList<>();
        if (run(15, "pkg", "info", "-e", "kafka").success()) out.add("kafka");
        if (run(15, "pkg", "info", "-e", "bash").success()
                && onlyKafkaNeedsIt(run(15, "pkg", "query", "%a", "bash").outputTrim(), run(15, "pkg", "query", "%rn", "bash").outputTrim()))
            out.add("bash");
        return out;
    }

    /**
     * A dependency that goes with kafka: installed automatically (pkg's %a is 1), and needed by nothing else than kafka
     * (pkg query %rn lists who needs it). Pure.
     */
    static boolean onlyKafkaNeedsIt(String automatic, String requiredBy) {
        if (!"1".equals(automatic == null ? "" : automatic.strip())) return false;
        for (String r : (requiredBy == null ? "" : requiredBy).split("\n"))
            if (!r.isBlank() && !r.strip().equals("kafka")) return false;
        return true;
    }

    /** The /etc/hosts lines the installation noted it added. */
    static List<String> hostsAdded() {
        try {
            Path r = at(HOSTS_RECORD);
            if (!Files.isRegularFile(r)) return List.of();
            List<String> out = new ArrayList<>();
            for (String l : Files.readAllLines(r, StandardCharsets.UTF_8))
                if (l.matches("(127\\.0\\.0\\.1|::1) [A-Za-z0-9.-]{1,253}")) out.add(l);
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** /etc/hosts without the lines the installation added, one occurrence each, the rest exactly as it is. Pure. */
    static String withoutLines(String hosts, List<String> added) {
        List<String> left = new ArrayList<>(added);
        List<String> kept = new ArrayList<>();
        for (String line : hosts.split("\n", -1)) if (!left.remove(line)) kept.add(line);
        return String.join("\n", kept);
    }

    /** The uninstall, step by step, each line to {@code log}. True when everything went. */
    public static boolean run(Consumer<String> log) {
        try {
            // 1. The connectors, with their own MySQL users
            List<String> connectors = live.connectors();
            if (connectors == null) log.accept("1. Kafka Connect does not answer: no connector to delete through it");
            else {
                log.accept("1. " + connectors.size() + " connectors to delete, each with its own MySQL user");
                for (String c : connectors) log.accept("   " + c + ": " + (live.deleteWithItsUser(c) ? "deleted" : "NOT deleted"));
            }
            // Users MySQL did not say: the uninstall goes on, and does not end as if everything went.
            int users = live.dropConnectorUsers();
            log.accept(users < 0 ? "   the connectors' MySQL users left over: NOT checked (MySQL did not answer): drop the cdc_ users by hand"
                    : "   the connectors' MySQL users left over: " + users + " dropped");

            // 2. The services, and what is left of their processes
            log.accept("2. Kafka Connect and Kafka stopped");
            step(log, run(90, "service", "kafka_connect", "onestop"));
            step(log, run(90, "service", "kafka", "onestop"));
            int left = live.endLeftovers();
            if (left > 0) log.accept("   " + left + " processes of the kafka user ended");

            // 3. Their settings in rc.conf
            log.accept("3. The rc.conf settings");
            for (String v : RC_SETTINGS) run(15, "sysrc", "-x", v);

            // 4. The packages: a package that does not go stops everything after it
            List<String> packages = packagesToRemove();
            log.accept("4. Packages to remove: " + (packages.isEmpty() ? "none" : String.join(", ", packages)));
            if (packages.contains("kafka")) step(log, run(30, "pkg", "unlock", "-y", "kafka"));
            if (!packages.isEmpty()) {
                List<String> cmd = new ArrayList<>(List.of("pkg", "delete", "-y"));
                cmd.addAll(packages);
                if (!step(log, run(600, cmd.toArray(String[]::new))) || run(15, "pkg", "info", "-e", "kafka").success()) {
                    log.accept("   the kafka package is still installed: nothing more is removed. Try again, or look at pkg's message above.");
                    return false;
                }
            }

            // 5. The folders the installation made
            log.accept("5. The folders and files of the installation");
            for (String p : PATHS) {
                if (!Files.exists(at(p))) continue;
                step(log, run(120, "rm", "-rf", at(p).toString()));
            }
            for (String p : IF_EMPTY) if (Files.isDirectory(at(p))) run(15, "rmdir", at(p).toString());

            // 6. The /etc/hosts lines the installation added
            List<String> added = hostsAdded();
            log.accept("6. /etc/hosts: " + (added.isEmpty() ? "no line noted by the installation, left as it is" : added.size() + " lines the installation added"));
            if (!added.isEmpty()) {
                Path hosts = at("/etc/hosts");
                String before = Files.readString(hosts, StandardCharsets.UTF_8);
                String after = withoutLines(before, added);
                if (!after.equals(before)) {
                    Path tmp = hosts.resolveSibling("hosts.daemoxcp-new");
                    Files.writeString(tmp, after, StandardCharsets.UTF_8);
                    Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(hosts));
                    Files.move(tmp, hosts, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                }
                Files.deleteIfExists(at(HOSTS_RECORD));
            }

            // 7. The kafka user and group, which pkg leaves
            log.accept("7. The kafka user and group");
            if (run(15, "id", "kafka").success()) step(log, run(30, "pw", "userdel", "kafka"));
            if (run(15, "pw", "groupshow", "kafka").success()) step(log, run(30, "pw", "groupdel", "kafka"));

            // 8. Kafka's passwords, and the panel's note
            log.accept("8. Kafka's passwords in the panel's secrets file, and the panel's note that Kafka is installed");
            for (String k : SECRETS) org.daemoxcp.web.security.PanelSecrets.set(k, "");
            if (org.daemoxcp.web.Main.dbManager != null) org.daemoxcp.web.Main.dbManager.setServiceInstalled("kafka", false);
            if (users < 0) {
                LOGGER.warning("[KafkaUninstall] Kafka and Debezium removed, the connectors' MySQL users NOT checked");
                return false;
            }
            LOGGER.info("[KafkaUninstall] DONE: Kafka and Debezium removed");
            return true;
        } catch (Exception e) {
            log.accept("Stopped: " + e.getClass().getSimpleName() + " " + e.getMessage());
            LOGGER.warning("[KafkaUninstall] stopped: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean step(Consumer<String> log, Shell.Result r) {
        log.accept("   $ " + String.join(" ", r.command()) + " -> " + (r.success() ? "ok" : "exit " + r.exitCode())
                + (r.outputTrim().isEmpty() ? "" : ": " + r.outputTrim().replace('\n', ' ')));
        return r.success();
    }

    private static Shell.Result run(int seconds, String... cmd) {
        return runner.run(Duration.ofSeconds(seconds), cmd);
    }

    static Path at(String absolute) {
        return root.resolve(absolute.substring(1));
    }
}
