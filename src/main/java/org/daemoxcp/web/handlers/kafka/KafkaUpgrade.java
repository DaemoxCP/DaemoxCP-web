package org.daemoxcp.web.handlers.kafka;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.PackageQueue;
import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

/**
 * The upgrade to Kafka 4 with the Debezium that matches it, in a job, behind the same gates as the move to KRaft.
 *
 * <p>Split out of {@link KafkaMaintenance} (CLASS-SPLIT.md, stage 4); in the pages' shape (PAGES-SHAPE.md section 7,
 * 06/12/2026): every command of root's run without a shell, its arguments apart (until then pkg, grep, sed, ls and cut
 * went through sh -c, and pkg upgrade too); the word refused when it is not the one, never guessed; the same gates as
 * the move (a backup holding every connector Connect has now); the job's end said in a sentence of the panel's, never
 * an exception's kind; an audit line when it starts.
 */
final class KafkaUpgrade {

    private KafkaUpgrade() {}

    /** Where the installation script puts Debezium's MySQL connector, its version in the jar's name. */
    static final String DEBEZIUM_MYSQL = "/usr/local/share/kafka/plugins/debezium/debezium-connector-mysql";
    /** The packages the upgrade changes, locked again after it when they were before. */
    static final List<String> PACKAGES = List.of("kafka", "librdkafka");

    // Seam for the tests (KafkaUpgradeTest): the package's upgrade, its output in the job's log.
    static volatile List<String> upgrade = List.of(KafkaServices.PKG, "upgrade", "-y", "kafka", "librdkafka");

    /** The action "kafka_upgrade_4x" {confirm: "UPGRADE-KAFKA"}: the upgrade in a job, behind the move's gates. */
    static JSONObject actionKafkaUpgrade4x(KafkaCall call) {
        JSONObject response = call.response();
        String[] turn = call.turn();
        if (!"UPGRADE-KAFKA".equals(call.request().opt("confirm"))) return KafkaApi.refuse(response, 400, I18n.tr("server.common.confirmMissing"));
        if (KafkaMigration.refusedBeforeWipe(response, "server.kafka.noBackupOp") != null) return response;
        String upId = "kafka-upgrade-" + System.currentTimeMillis();
        String busy = PackageQueue.take(upId, I18n.tr("server.w.turn.kafka4"));
        if (busy != null) return KafkaApi.refuse(response, 409, busy);
        KafkaJob upJob = new KafkaJob(upId, "kafka_upgrade", "Kafka 4.x + Debezium");
        KafkaJobRegistry.kafkaJobs.put(upId, upJob);
        KafkaApi.audit(call, "KAFKA_UPGRADE_STARTED", KafkaMaintenance.latestMigrationBackup());
        PackageQueue.start(upId, "kafka-upgrade",
                org.daemoxcp.web.system.KafkaOperation.releasing(turn[0], I18n.withCurrent(() -> runKafkaUpgradeJob(upJob))));
        turn[0] = null;
        return response.put("success", true).put("jobId", upId).put("async", true);
    }

    /** A step of the job that did not end well, said in a sentence of the panel's. */
    private static final class Stop extends Exception {
        Stop(String said) { super(said, null, false, false); }
    }

    /**
     * PHASE 1 of the migration: Kafka 3.9.x -> 4.x together with Debezium.
     *
     * The two are inseparable: Debezium 2.5 does not run on Connect 4.x and the 3.x ones do not
     * run on Connect 3.9. The installation script picks the right Debezium by itself
     * by reading the package version, so here it is enough to upgrade the package and then
     * relaunch it.
     *
     * The re-lock is in a finally and the list is saved to disk BEFORE unlocking:
     * if the panel dies halfway, the restore at startup puts it right.
     */
    private static void runKafkaUpgradeJob(KafkaJob job) {
        job.status = "running";
        List<String> toRelock = new ArrayList<>();
        // The file is deleted only if this run wrote it: exiting earlier (Kafka already
        // at 4.x, list not written) deleted it anyway, even if it belonged to another job.
        boolean stateWritten = false;
        try {
            job.setProgress(1, 5);
            job.appendLog(I18n.tr("server.kafka.up.title"));
            job.appendLog("");
            String before = KafkaServices.said(KafkaServices.PKG, "query", "%v", "kafka");
            if (before.isEmpty()) throw new Stop(I18n.tr("server.kafka.up.noPkg"));
            job.appendLog(I18n.tr("server.kafka.up.current", Map.of("version", before)));
            if (fourOrLater(before)) {
                job.status = "error";
                job.errorMessage = I18n.tr("server.kafka.up.already", Map.of("version", before));
                job.appendLog(job.errorMessage);
                return;
            }
            String available = remoteVersion(KafkaServices.said(KafkaServices.PKG, "version", "-vRL="));
            job.appendLog(I18n.tr("server.kafka.up.available", Map.of("version", available.isEmpty() ? I18n.tr("server.kafka.up.notDetected") : available)));

            job.setProgress(2, 5);
            job.appendLog("");
            job.appendLog(I18n.tr("server.kafka.up.unlock"));
            List<String> locked = KafkaServices.said(KafkaServices.PKG, "lock", "-l").lines().toList();
            for (String n : PACKAGES) {
                if (locked.stream().anyMatch(l -> l.matches(Pattern.quote(n) + "-[0-9].*"))) toRelock.add(n);
            }
            // Before unlocking, the list on disk. If it is not written (or the list of an
            // interrupted job is already there) nothing is unlocked.
            if (!toRelock.isEmpty()) {
                String stateError = PackageQueue.writeState(toRelock);
                if (stateError != null) {
                    toRelock.clear();   // nothing was unlocked: nothing to re-protect
                    throw new Stop(I18n.tr("server.kafka.up.stateNotSaved", Map.of("error", stateError)));
                }
                stateWritten = true;
                job.appendLog(I18n.tr("server.kafka.up.stateSaved", Map.of("file", PackageQueue.STATE_FILE)));
            }
            for (String n : toRelock) job.appendLog("      " + KafkaServices.step("pkg unlock " + n, KafkaServices.PKG, "unlock", "-y", n).strip());

            job.setProgress(3, 5);
            job.appendLog("");
            job.appendLog(I18n.tr("server.kafka.up.upgrading"));
            int upgraded = poured(job, upgrade, Map.of(), "      ");
            if (upgraded != 0) throw new Stop(I18n.tr("server.kafka.up.pkgFailed", Map.of("code", upgraded)));
            String after = KafkaServices.said(KafkaServices.PKG, "query", "%v", "kafka");
            job.appendLog(I18n.tr("server.kafka.up.after", Map.of("version", after)));
            if (!fourOrLater(after)) throw new Stop(I18n.tr("server.kafka.up.stillOld", Map.of("version", after)));

            job.setProgress(4, 5);
            job.appendLog("");
            job.appendLog(I18n.tr("server.kafka.up.reinstall"));
            job.appendLog(I18n.tr("server.kafka.up.dataWiped"));
            // The upgrade from 3 to 4 needs a new cluster: the script empties /var/db/kafka only when told so.
            int installed = poured(job, KafkaMigration.install, Map.of("KAFKA_RESET_DATA", "1"), "");
            if (installed != 0) throw new Stop(I18n.tr("server.kafka.up.scriptExit", Map.of("code", installed)));
            job.appendLog(I18n.tr(KafkaMigration.authOn.on() ? "server.kafka.auth.on" : "server.kafka.auth.notOn"));
            job.status = "completed";
        } catch (Stop s) {
            job.status = "error";
            job.errorMessage = s.getMessage();
            job.appendLog(s.getMessage());
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "Kafka job " + job.id + " failed", e);
            job.failed(e);
        } finally {
            job.setProgress(5, 5);
            job.appendLog("");
            job.appendLog(I18n.tr("server.kafka.up.relock"));
            int ok = 0;
            for (String n : toRelock) {
                if (KafkaServices.ran(KafkaServices.PKG, "info", "-e", n) && KafkaServices.ran(KafkaServices.PKG, "lock", "-y", n)) ok++;
                else job.appendLog(I18n.tr("server.kafka.up.relockFailed", Map.of("name", n)));
            }
            job.appendLog("      " + I18n.tr("server.w.mt.relocked", Map.of("ok", String.valueOf(ok), "total", String.valueOf(toRelock.size()))));
            if (ok == toRelock.size()) {
                if (stateWritten) PackageQueue.clearState();
            } else {
                job.appendLog(I18n.tr("server.kafka.up.stateKept", Map.of("file", PackageQueue.STATE_FILE)));
            }
            job.appendLog("");
            job.appendLog(I18n.tr("server.w.runKafkaUpgradeJob.1"));
            job.appendLog("  Kafka:         " + KafkaServices.said(KafkaServices.PKG, "query", "%v", "kafka"));
            job.appendLog("  Debezium:      " + debeziumVersion());
            String meta = KafkaServices.metaValue("version");
            job.appendLog("  meta.properties: version=" + (meta == null ? "" : meta));
            job.appendLog("  Broker 9092:   " + upOrDown("kafka"));
            job.appendLog("  Controller 9093: " + upOrDown("controller"));
            job.appendLog("  Connect 8083:  " + upOrDown("connect"));
            job.appendLog("");
            job.appendLog(I18n.tr("server.kafka.up.recreate"));
            job.endTime = System.currentTimeMillis();
        }
    }

    /** Whether a version is Kafka 4 or later (4.x, 5.x): the move to KRaft is behind it. */
    static boolean fourOrLater(String version) {
        return version.startsWith("4.") || version.startsWith("5.");
    }

    /** The version the catalog has for Kafka, from "pkg version -vRL=" ("kafka-3.9.0 < needs updating (remote has 4.1.0)"), or "". */
    static String remoteVersion(String versions) {
        Pattern has = Pattern.compile("kafka-[0-9][^ ]*\\s.*\\(remote has ([^)]+)\\)");
        for (String l : versions.split("\n")) {
            Matcher m = has.matcher(l.strip());
            if (m.matches()) return m.group(1).strip();
        }
        return "";
    }

    /** The version of Debezium's MySQL connector, from its jar's name; "" when there is none. */
    static String debeziumVersion() {
        Pattern jar = Pattern.compile("debezium-connector-mysql-(.+)\\.jar");
        try (var files = Files.list(KafkaServices.file(DEBEZIUM_MYSQL))) {
            for (String name : files.map(f -> f.getFileName().toString()).sorted().toList()) {
                Matcher m = jar.matcher(name);
                if (m.matches()) return m.group(1);
            }
        } catch (java.io.IOException | RuntimeException e) {
            return "";
        }
        return "";
    }

    private static String upOrDown(String service) {
        return I18n.tr(KafkaServices.answers.test(service) ? "server.w.kafka.up" : "server.w.kafka.down");
    }

    /** How long pkg's upgrade, and then the install script, may run: the package jobs' hour (PackageUpdates). */
    static volatile java.time.Duration pouredLimit = java.time.Duration.ofHours(1);

    /**
     * A command run with its output poured into the job's log, line by line, as it comes; its exit code. Stopped, with
     * what it started, after {@link #pouredLimit}, which the log then says (Shell.pour).
     */
    private static int poured(KafkaJob job, List<String> command, Map<String, String> environment, String indent) {
        Shell.Result r = Shell.pour(pouredLimit, command, environment, l -> job.appendLog(indent + l));
        if (r.timedOut()) job.appendLog(I18n.tr("server.w.runInLog.1", Map.of("seconds", String.valueOf(pouredLimit.toSeconds()))));
        return r.exitCode();
    }
}
