package org.daemoxcp.web.handlers.kafka;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.KafkaConnect;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The move to KRaft: the connectors' backup, Kafka's packages locked, Kafka Connect's compression, the storage made
 * again in a job, the connectors put back from a backup.
 *
 * <p>Split out of {@link KafkaMaintenance} (CLASS-SPLIT.md, stage 4); in the pages' shape (PAGES-SHAPE.md section 7,
 * 06/12/2026): every command of root's run without a shell, its arguments apart (until then date, install, tar, cp,
 * sysrc, pkg, ls, rm, printf and sed went through sh -c), the files read and written in Java without following a link;
 * a value that is not one refused (400), never guessed; a backup made whole or not at all (until then a Connect that did
 * not answer, a configuration that could not be read or a step that failed still made a backup "done", the latest, the
 * one the move relies on); the move refused when the latest backup lacks a connector Connect has now; every action that
 * changes something writes an audit line.
 */
final class KafkaMigration {

    private KafkaMigration() {}

    /** File in which the panel persists the chosen compression, read back by install_kafka.sh. */
    static final String COMPRESSION_FILE = "/usr/local/etc/kafka/panel-compression";
    /** Kafka Connect's own configuration, where the compression is written too. */
    static final String CONNECT_FILE = "/usr/local/etc/kafka/connect-distributed.properties";
    static final String COMPRESSION_KEY = "producer.compression.type";
    /** The compressions Connect's producers may use. */
    static final Set<String> COMPRESSIONS = Set.of("lz4", "snappy", "gzip", "zstd");
    /** A backup's name: the machine's time when it was made (as date(1) wrote it until 06/12/2026). */
    static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    static final String STAMP_NAME = "[0-9]{8}-[0-9]{6}";

    private static final FileAttribute<Set<PosixFilePermission>> ROOT_ONLY_FOLDER =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
    private static final FileAttribute<Set<PosixFilePermission>> ROOT_ONLY_FILE =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

    // Seams for the tests (KafkaMigrationTest): the time a backup is named by, the installation script the move runs,
    // the password of Kafka's turned on after it (KafkaAuth.ensure changes the machine's Kafka).
    static volatile Supplier<LocalDateTime> now = () -> LocalDateTime.now(ZoneId.systemDefault());
    static volatile List<String> install = List.of("/bin/sh", KafkaMaintenance.INSTALL_SCRIPT);
    static volatile AuthOn authOn = org.daemoxcp.web.system.KafkaAuth::ensure;

    /** Kafka's password turned on (KafkaAuth.ensure): true when it is. */
    interface AuthOn { boolean on() throws InterruptedException; }

    /**
     * The action "migration_backup": everything the move destroys saved in a folder of its own, only root's (0700,
     * files 0600: it holds the connectors' passwords). Made in a hidden folder and given its name only when whole, so
     * that a backup cut halfway is never the latest one, the one the move and the restore read.
     */
    static JSONObject actionMigrationBackup(KafkaCall call) {
        JSONObject response = call.response();
        List<String> names = connectorNames();
        if (names == null) return KafkaApi.refuse(response, 503, I18n.tr("server.kafka.backup.connectDown"));
        if (names.stream().anyMatch(n -> !KafkaConnect.validName(n)))
            return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.backup.oddName"));
        String dir = KafkaMaintenance.MIGRATION_BACKUP_ROOT + "/" + now.get().format(STAMP);
        Path folder = KafkaServices.file(dir), backups = folder.getParent();
        if (Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.backup.exists"));
        Path work;
        try {
            if (!Files.isDirectory(backups, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(backups, ROOT_ONLY_FOLDER);
            // The work folders of backups stopped before their end (a kill, a power cut), with the connectors' settings.
            org.daemoxcp.web.system.AtomicReplace.removeLeftoverFolders(backups,
                    java.util.regex.Pattern.compile("\\.[0-9]{8}-[0-9]{6}\\.[0-9]{1,20}"), java.time.Instant.now());
            work = Files.createTempDirectory(backups, "." + folder.getFileName() + ".", ROOT_ONLY_FOLDER);
        } catch (IOException e) {
            KafkaApi.LOGGER.log(Level.WARNING, "[Kafka] the backup's folder not made: " + dir, e);
            return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.backup.cannotCreate", Map.of("dir", dir)));
        }
        StringBuilder log = new StringBuilder(I18n.tr("server.kafka.backup.folder", Map.of("dir", dir))).append("\n\n");
        try {
            String refusal = fillBackup(work, names, log);
            if (refusal != null) return KafkaApi.refuse(response, 500, refusal);
            Files.move(work, folder, StandardCopyOption.ATOMIC_MOVE);
            work = null;
        } catch (FileAlreadyExistsException e) {
            return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.backup.exists"));
        } catch (IOException e) {
            KafkaApi.LOGGER.log(Level.WARNING, "[Kafka] the backup not written: " + dir, e);
            return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.backup.notWritten"));
        } finally {
            if (work != null) removeTree(work);
        }
        log.append("\n").append(I18n.tr("server.w.kafka.backupContent")).append("\n").append(listing(folder));
        KafkaApi.audit(call, "KAFKA_BACKUP_MADE", dir + " connectors=" + names.size());
        return response.put("success", true).put("dir", dir).put("connectorsSaved", names.size()).put("output", log.toString());
    }

    /**
     * The backup's files written in {@code work}: each connector's configuration as Kafka Connect gives it, Kafka's
     * configuration folder, meta.properties, the rc.conf values of Kafka's and the package's description. Null when
     * all are there, else the reason none is.
     */
    private static String fillBackup(Path work, List<String> names, StringBuilder log) throws IOException {
        if (names.isEmpty()) log.append(I18n.tr("server.kafka.backup.none")).append("\n");
        for (String name : names) {
            KafkaConnect.Reply config = KafkaConnect.get(KafkaConnect.connectorPath(name, "/config"));
            if (!config.ok() || config.json().isEmpty()) return I18n.tr("server.kafka.backup.connectorNotRead", Map.of("name", name));
            byte[] bytes = config.body().getBytes(StandardCharsets.UTF_8);
            put(work, "connector-" + name + ".json", bytes);
            log.append(I18n.tr("server.kafka.backup.saved", Map.of("name", name, "size", bytes.length))).append("\n");
        }
        // Kafka's configuration as tar keeps it (owners, modes, links as links): member names as before, usr/local/etc/kafka.
        Path archive = work.resolve("etc-kafka.tgz");
        if (!KafkaServices.ran("/usr/bin/tar", "-czf", archive.toString(), "-C", "/", "usr/local/etc/kafka"))
            return I18n.tr("server.kafka.backup.stepFailed", Map.of("what", "tar"));
        Files.setPosixFilePermissions(archive, PosixFilePermissions.fromString("rw-------"));
        // kafka's own folder: read without following a link.
        Path meta = KafkaServices.file("/var/db/kafka/meta.properties");
        if (Files.isRegularFile(meta, LinkOption.NOFOLLOW_LINKS)) {
            try (var in = Files.newInputStream(meta, LinkOption.NOFOLLOW_LINKS)) {
                put(work, "meta.properties.before", in.readAllBytes());
            }
        } else {
            log.append(I18n.tr("server.kafka.backup.noMeta")).append("\n");
        }
        Shell.Result rc = KafkaServices.run.apply(List.of(KafkaServices.SYSRC, "-a"));
        if (!rc.success()) return I18n.tr("server.kafka.backup.stepFailed", Map.of("what", "sysrc -a"));
        StringBuilder kafkaValues = new StringBuilder();
        for (String l : rc.outputTrim().split("\n")) if (l.contains("kafka")) kafkaValues.append(l).append("\n");
        put(work, "sysrc.before", kafkaValues.toString().getBytes(StandardCharsets.UTF_8));
        // What pkg says of Kafka's package, whatever it is (a package not installed says so).
        put(work, "pkg.before", KafkaServices.run.apply(List.of(KafkaServices.PKG, "info", "kafka")).outputTrim().getBytes(StandardCharsets.UTF_8));
        return null;
    }

    /** A new file of the backup, only root's from its creation. */
    private static void put(Path folder, String name, byte[] bytes) throws IOException {
        Files.write(Files.createFile(folder.resolve(name), ROOT_ONLY_FILE), bytes);
    }

    /** The backup's files with their sizes, for the page. */
    private static String listing(Path folder) {
        StringBuilder out = new StringBuilder();
        try (var files = Files.list(folder)) {
            for (Path f : files.sorted().toList()) {
                long size = Files.size(f);
                out.append("  ").append(f.getFileName()).append(" (").append(size).append(" bytes)\n");
            }
        } catch (IOException e) {
            KafkaApi.LOGGER.log(Level.FINE, "[Kafka] the backup's listing not read", e);
        }
        return out.toString();
    }

    /** A folder of the panel's own removed, its links as links. */
    private static void removeTree(Path folder) {
        try (var walk = Files.walk(folder)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException e) {
            KafkaApi.LOGGER.log(Level.WARNING, "[Kafka] a backup cut halfway not removed: " + folder, e);
        }
    }

    /**
     * The connectors' names as Kafka Connect lists them, every one, those the panel does not accept too; null when
     * Connect does not answer, or answers with something that is not its list.
     */
    static List<String> connectorNames() {
        KafkaConnect.Reply r = KafkaConnect.get("/connectors");
        if (!r.ok()) return null;
        try {
            JSONArray a = new JSONArray(r.body().trim());
            List<String> names = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) names.add(a.get(i) instanceof String s ? s : "");
            return names;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The action "migration_lock_packages" {lock: true|false}: Kafka's package locked or unlocked. A pkg upgrade or
     * autoremove done from outside is the only way Kafka can disappear from under the panel: the lock is the defense.
     */
    static JSONObject actionMigrationLockPackages(KafkaCall call) {
        JSONObject response = call.response();
        if (!(call.request().opt("lock") instanceof Boolean lock)) return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.lock.notOne"));
        // Kafka's protections are not changed while another job has removed them and must put them back: this too
        // waits its turn.
        String lockTurn = "kafka-lock-" + System.nanoTime();
        String busy = org.daemoxcp.web.system.PackageQueue.takeForLocks(lockTurn, I18n.tr("server.kafka.turn.protection"));
        if (busy != null) return KafkaApi.refuse(response, 409, busy);
        try {
            if (!KafkaServices.ran(KafkaServices.PKG, "info", "-e", "kafka")) return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.lock.noPackage"));
            String verb = lock ? "lock" : "unlock";
            response.put("output", KafkaServices.step("pkg " + verb + " kafka", KafkaServices.PKG, verb, "-y", "kafka"));
            boolean locked = kafkaLocked();
            if (locked != lock) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.lock.unchanged"));
            KafkaApi.audit(call, lock ? "KAFKA_PACKAGE_LOCKED" : "KAFKA_PACKAGE_UNLOCKED", "kafka");
            return response.put("success", true).put("locked", locked);
        } finally {
            org.daemoxcp.web.system.PackageQueue.release(lockTurn);
        }
    }

    /** Whether Kafka's package is locked: kafka-VERSION among pkg's locked ones (kafkacat or librdkafka are not it). */
    static boolean kafkaLocked() {
        return KafkaServices.said(KafkaServices.PKG, "lock", "-l").lines().anyMatch(l -> l.matches("kafka-[0-9].*"));
    }

    /**
     * The action "migration_set_compression" {type}: the compression of Connect's producers, one of
     * {@link #COMPRESSIONS} or "" for none. The panel's choice survives a reinstallation (install_kafka.sh reads it
     * again); it is written in Connect's file too, read at Connect's next start.
     */
    static JSONObject actionMigrationSetCompression(KafkaCall call) {
        JSONObject response = call.response();
        if (!(call.request().opt("type") instanceof String type) || !(type.isEmpty() || COMPRESSIONS.contains(type)))
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.compression.badType"));
        Path chosen = KafkaServices.file(COMPRESSION_FILE);
        if (!Files.isDirectory(chosen.getParent(), LinkOption.NOFOLLOW_LINKS))
            return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.compression.noKafka"));
        try {
            if (type.isEmpty()) Files.deleteIfExists(chosen);
            else replaceWith(chosen, type + "\n");
            Path live = KafkaServices.file(CONNECT_FILE);
            if (Files.isRegularFile(live, LinkOption.NOFOLLOW_LINKS)) {
                String text;
                try (var in = Files.newInputStream(live, LinkOption.NOFOLLOW_LINKS)) {
                    text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                String after = withoutKey(text, COMPRESSION_KEY) + (type.isEmpty() ? "" : COMPRESSION_KEY + "=" + type + "\n");
                // In place: Connect's file keeps its owner and mode.
                if (!after.equals(text)) Files.writeString(live, after, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            }
        } catch (IOException | RuntimeException e) {
            KafkaApi.LOGGER.log(Level.WARNING, "[Kafka] the compression not written", e);
            return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.compression.notWritten"));
        }
        KafkaApi.audit(call, "KAFKA_COMPRESSION_SET", type.isEmpty() ? "none" : type);
        return response.put("success", true).put("compression", type).put("output", type.isEmpty()
                ? I18n.tr("server.kafka.compression.off")
                : I18n.tr("server.kafka.compression.set", Map.of("type", type)));
    }

    /**
     * A file of root's written to a new file beside it, then moved over it in one step (a link there is replaced, never
     * followed); the copies a stopped write left are removed (AtomicReplace).
     */
    private static void replaceWith(Path target, String text) throws IOException {
        org.daemoxcp.web.system.AtomicReplace.text(target, text, "rw-r--r--");
    }

    /** The text without the lines that set {@code key} ("key=", "key :", "key value", spaces before), the others as they are. */
    static String withoutKey(String text, String key) {
        java.util.regex.Pattern line = java.util.regex.Pattern.compile("[ \\t\\f]*" + java.util.regex.Pattern.quote(key) + "([ \\t\\f]*[=:]|[ \\t\\f]).*");
        StringBuilder out = new StringBuilder();
        for (String l : text.split("\n", -1)) {
            if (line.matcher(l).matches()) continue;
            out.append(l).append("\n");
        }
        // split keeps an empty last piece after the last line end: one line end too many.
        return out.length() > 0 ? out.substring(0, out.length() - 1) : "";
    }

    /**
     * The compression of Connect's producers: the panel's choice, else the one in Connect's file; "" for none, or for a
     * value that is not one of {@link #COMPRESSIONS}. Read in Java (until 06/12/2026 cat and grep through sh -c).
     */
    static String currentConnectCompression() {
        List<String> chosen = KafkaServices.linesOf(KafkaServices.file(COMPRESSION_FILE));
        String v = chosen.isEmpty() ? "" : chosen.get(0).strip();
        if (v.isEmpty()) {
            for (String l : KafkaServices.linesOf(KafkaServices.file(CONNECT_FILE)))
                if (l.startsWith(COMPRESSION_KEY + "=")) { v = l.substring(COMPRESSION_KEY.length() + 1).strip(); break; }
        }
        return COMPRESSIONS.contains(v) ? v : "";
    }

    /**
     * The action "migration_start" {confirm: "MIGRATE"}: the installation script run again in a job, which empties
     * /var/db/kafka. Its gates, all on the server's side: the word, a backup holding every connector Connect has now,
     * no blocking check, the packages' turn.
     */
    static JSONObject actionMigrationStart(KafkaCall call) {
        JSONObject response = call.response();
        String[] turn = call.turn();
        if (!"MIGRATE".equals(call.request().opt("confirm"))) return KafkaApi.refuse(response, 400, I18n.tr("server.common.confirmMissing"));
        if (refusedBeforeWipe(response, "server.kafka.noBackupMigration") != null) return response;
        String bk = KafkaMaintenance.latestMigrationBackup();
        // The installation script reinstalls Kafka: it must not overlap with a package upgrade. It waits its turn like
        // the others.
        String migJobId = "kafka-migration-" + System.currentTimeMillis();
        String busy = org.daemoxcp.web.system.PackageQueue.take(migJobId, I18n.tr("server.kafka.turn.migration"));
        if (busy != null) return KafkaApi.refuse(response, 409, busy);
        KafkaJob migJob = new KafkaJob(migJobId, "migration", I18n.tr("server.w.job.kraft"));
        KafkaJobRegistry.kafkaJobs.put(migJobId, migJob);
        KafkaApi.audit(call, "KAFKA_MIGRATION_STARTED", bk);
        org.daemoxcp.web.system.PackageQueue.start(migJobId, "kafka-migration",
                org.daemoxcp.web.system.KafkaOperation.releasing(turn[0], I18n.withCurrent(() -> runMigrationJob(migJob))));
        turn[0] = null;
        return response.put("success", true).put("jobId", migJobId).put("backupDir", bk).put("async", true);
    }

    /**
     * The gates of what empties /var/db/kafka (the move, the upgrade to Kafka 4), on the server's side: the latest
     * backup there ({@code noBackup} said when it is not), Kafka Connect answering and every connector it has now in
     * that backup (until 06/12/2026 any backup would do, however old), no blocking check. Null when all hold, else
     * {@code response} refused with the reason.
     */
    static JSONObject refusedBeforeWipe(JSONObject response, String noBackup) {
        String bk = KafkaMaintenance.latestMigrationBackup();
        if (bk.isEmpty()) return KafkaApi.refuse(response, 409, I18n.tr(noBackup));
        List<String> names = connectorNames();
        if (names == null) return KafkaApi.refuse(response, 503, I18n.tr("server.kafka.backup.connectDown"));
        List<String> missing = new ArrayList<>();
        for (String name : names) {
            if (!KafkaConnect.validName(name) || !Files.isRegularFile(KafkaServices.file(bk).resolve("connector-" + name + ".json"), LinkOption.NOFOLLOW_LINKS))
                missing.add(KafkaConnect.validName(name) ? name : "?");
        }
        if (!missing.isEmpty())
            return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.mig.backupMissing", Map.of("dir", bk, "list", String.join(", ", missing))));
        // A blocking check stops both paths: otherwise it protects only the one remembered when wiring it.
        JSONArray pre = KafkaMigrationChecks.runMigrationPreflight();
        StringBuilder blocking = new StringBuilder();
        for (int i = 0; i < pre.length(); i++) {
            JSONObject chk = pre.getJSONObject(i);
            if ("fail".equals(chk.getString("status"))) blocking.append("\n  - ").append(chk.getString("name")).append(": ").append(chk.getString("detail"));
        }
        if (blocking.length() > 0) return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.preflightBlocking", Map.of("list", blocking.toString())));
        return null;
    }

    /**
     * Phase 3: runs the installation script, pouring the output into the job's log.
     * Destructive: wipes /var/db/kafka. Protected by backup + server-side preflight.
     */
    private static void runMigrationJob(KafkaJob job) {
        job.status = "running";
        job.setProgress(1, 3);
        job.appendLog("=== " + I18n.tr("server.w.job.kraft") + " ===");
        job.appendLog("Script: " + KafkaMaintenance.INSTALL_SCRIPT);
        job.appendLog("");
        try {
            // The move to KRaft needs a new cluster: the script empties /var/db/kafka only when told so (after the
            // backup of phase 2). Stopped, with what it started, after the package jobs' hour (Shell.pour).
            Shell.Result run = Shell.pour(KafkaUpgrade.pouredLimit, install, Map.of("KAFKA_RESET_DATA", "1"), line -> {
                job.appendLog(line);
                if (line.startsWith("[5/9]")) job.setProgress(2, 3);
            });
            if (run.timedOut())
                job.appendLog(I18n.tr("server.w.runInLog.1", Map.of("seconds", String.valueOf(KafkaUpgrade.pouredLimit.toSeconds()))));
            int code = run.exitCode();
            job.setProgress(3, 3);
            job.appendLog("");
            job.appendLog(I18n.tr("server.kafka.up.scriptEnded", Map.of("code", code)));
            if (code == 0) {
                job.appendLog(I18n.tr(authOn.on() ? "server.kafka.auth.on" : "server.kafka.auth.notOn"));
                job.status = "completed";
            } else {
                job.status = "error";
                job.errorMessage = I18n.tr("server.kafka.up.scriptExit", Map.of("code", code));
            }
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "Kafka job " + job.id + " failed", e);
            job.failed(e);
        } finally {
            job.endTime = System.currentTimeMillis();
        }
    }

    /**
     * The action "migration_restore_connectors" {dir?}: the connectors made again from a backup (the latest when none
     * is named). One already in Kafka Connect is left as it is; 500 with the steps when one could not be made.
     */
    static JSONObject actionMigrationRestoreConnectors(KafkaCall call) {
        JSONObject response = call.response();
        Object asked = call.request().opt("dir");
        String dir;
        if (asked == null) {
            dir = KafkaMaintenance.latestMigrationBackup();
            if (dir.isEmpty()) return KafkaApi.refuse(response, 404, I18n.tr("server.kafka.restore.noBackup"));
        } else if (asked instanceof String s && s.matches(java.util.regex.Pattern.quote(KafkaMaintenance.MIGRATION_BACKUP_ROOT) + "/" + STAMP_NAME)) {
            // Only a folder the panel makes: the backups' folder and a time (until 06/12/2026 the value went into a
            // shell as root, after "starts with the folder and has no ..").
            dir = s;
        } else {
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.restore.badPath"));
        }
        Path folder = KafkaServices.file(dir);
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return KafkaApi.refuse(response, 404, I18n.tr("server.kafka.restore.notThere"));
        if (!KafkaConnect.up()) return KafkaApi.refuse(response, 503, I18n.tr("server.kafka.connect.noAnswer8083"));
        List<Path> files = new ArrayList<>();
        try (var ds = Files.newDirectoryStream(folder, "connector-*.json")) {
            for (Path f : ds) if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) files.add(f);
        } catch (IOException e) {
            KafkaApi.LOGGER.log(Level.WARNING, "[Kafka] the backup not read: " + dir, e);
            return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.restore.notRead"));
        }
        if (files.isEmpty()) return KafkaApi.refuse(response, 404, I18n.tr("server.kafka.restore.noFiles", Map.of("dir", dir)));
        java.util.Collections.sort(files);

        StringBuilder log = new StringBuilder();
        int ok = 0, already = 0, ko = 0;
        for (Path f : files) {
            String fileName = f.getFileName().toString();
            String name = fileName.substring("connector-".length(), fileName.length() - ".json".length());
            JSONObject payload = restorable(f, name, log);
            if (payload == null) { ko++; continue; }
            KafkaConnect.Reply made = KafkaConnect.post("/connectors", payload.toString());
            if (made.ok()) {
                ok++;
                log.append("  ").append(I18n.tr("server.w.kafka.recreated", Map.of("name", name))).append("\n");
            } else if (made.status() == 409) {
                already++;
                log.append("  ").append(I18n.tr("server.kafka.restore.already", Map.of("name", name))).append("\n");
            } else {
                ko++;
                log.append("  ").append(I18n.tr("server.w.kafka.recreateFailed", Map.of("code", String.valueOf(made.status()), "name", name))).append("\n");
            }
        }
        KafkaApi.audit(call, "KAFKA_CONNECTORS_RESTORED", dir + " restored=" + ok + " already=" + already + " failed=" + ko);
        response.put("output", log.toString());
        if (ko > 0) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.restore.someFailed", Map.of("n", ko)));
        return response.put("success", true).put("restored", ok).put("already", already);
    }

    /**
     * What Kafka Connect is sent to make the connector of one backup file again, {"name": ..., "config": {...}}, or null
     * (said in the log) when the file cannot be one: a name the panel does not accept, a file that is not a JSON
     * object, a configuration naming another connector. Built in memory: no file in /tmp (a fixed name there could be a
     * link planted by another user, and it held the password).
     */
    private static JSONObject restorable(Path f, String name, StringBuilder log) {
        if (!KafkaConnect.validName(name)) {
            log.append("  ").append(I18n.tr("server.kafka.restore.skipped")).append("\n");
            return null;
        }
        JSONObject config;
        try (var in = Files.newInputStream(f, LinkOption.NOFOLLOW_LINKS)) {
            config = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            log.append("  ").append(I18n.tr("server.kafka.restore.notJson", Map.of("name", name))).append("\n");
            return null;
        }
        if (config.has("name") && !name.equals(config.opt("name"))) {
            log.append("  ").append(I18n.tr("server.kafka.restore.otherName", Map.of("name", name))).append("\n");
            return null;
        }
        // A backup made by a version of the panel before 30/08/2026 holds producer overrides of 2147483647 bytes (2 GB),
        // more than the whole heap: put back as they are, the connector would end in OutOfMemoryError as soon as its
        // snapshot starts. The values the panel gives a new connector (ConnectorCreation) instead; nothing else changed.
        boolean fixed = false;
        for (Map.Entry<String, String> sane : Map.of("producer.override.max.request.size", "20971520",
                "producer.override.buffer.memory", "41943040").entrySet()) {
            if ("2147483647".equals(config.opt(sane.getKey()))) {
                config.put(sane.getKey(), sane.getValue());
                fixed = true;
            }
        }
        if (fixed) log.append("  ").append(I18n.tr("server.kafka.restore.fixed", Map.of("name", name))).append("\n");
        return new JSONObject().put("name", name).put("config", config);
    }
}
