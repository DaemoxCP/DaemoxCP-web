package org.daemoxcp.web.handlers.kafka;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The checks around the move to KRaft: before it (what blocks it, the disk the new snapshot needs) and after it.
 *
 * <p>Split out of {@link KafkaMaintenance} (CLASS-SPLIT.md, stage 4). In the pages' shape (PAGES-SHAPE.md, 06/12/2026):
 * no shell (until then df, pkg, grep, sysrc and sysctl went through sh -c), the files read in Java and kafka's
 * meta.properties without following a link; a size that cannot be measured is a refusal with its status and its reason,
 * never the database's own words (rule r19).
 */
final class KafkaMigrationChecks {

    private KafkaMigrationChecks() {}

    /** Free space required under /var/db before attempting the re-snapshot. */
    private static final long MIGRATION_MIN_FREE_MB = 10L * 1024L;

    /** How a database's size is measured: the bytes of its tables, null when it has none. */
    interface Measure {
        java.math.BigDecimal bytes(String password, String database) throws SQLException;
    }

    // Seams for the tests (KafkaMigrationChecksTest): MySQL's root password, the measure, the free space under /var/db.
    static volatile Supplier<String> password = org.daemoxcp.web.security.PanelSecrets::mysqlRootPassword;
    static volatile Measure measure = KafkaMigrationChecks::measureInMysql;
    static volatile LongSupplier freeMb = KafkaMigrationChecks::freeUnderVarDb;

    /** The action "migration_preflight": read-only, it touches nothing. */
    static JSONObject actionMigrationPreflight(KafkaCall call) {
        return call.response().put("success", true).put("checks", runMigrationPreflight())
                .put("backupDir", KafkaMaintenance.latestMigrationBackup());
    }

    /** The action "migration_sizing": the measure, or its reason when it cannot be made. */
    static JSONObject actionMigrationSizing(KafkaCall call) {
        JSONObject sizing = runMigrationSizing();
        if (sizing.opt("status") instanceof Integer status) return KafkaApi.refuse(call.response(), status, sizing.optString("error"));
        return sizing;
    }

    /** The action "migration_verify": the checks after the move, independent of the script's output. */
    static JSONObject actionMigrationVerify(KafkaCall call) {
        return call.response().put("success", true).put("checks", runMigrationVerify());
    }

    /** Megabytes from bytes, rounded up: any data is at least 1 MB; none (null) is 0. */
    static long sizeMb(java.math.BigDecimal bytes) {
        if (bytes == null || bytes.signum() <= 0) return 0;
        return bytes.divide(java.math.BigDecimal.valueOf(1024L * 1024L), 0, java.math.RoundingMode.CEILING).longValue();
    }

    /**
     * The bytes of a database's tables (data and indexes), or of all the users' databases when {@code database} is
     * empty; null when there is no table. Via JDBC, with the database name as a parameter: before, the root password
     * went on the mysql command line (visible with ps) and the name into the text of the query.
     */
    static java.math.BigDecimal measureInMysql(String password, String database) throws SQLException {
        String q = "SELECT SUM(data_length+index_length) FROM information_schema.tables WHERE "
                + (database.isEmpty() ? "table_schema NOT IN ('information_schema','performance_schema','mysql','sys')" : "table_schema = ?");
        try (Connection c = Main.dbManager.newMysqlRootConnection(password);
             java.sql.PreparedStatement ps = c.prepareStatement(q)) {
            if (!database.isEmpty()) ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getBigDecimal(1) : null; }
        }
    }

    /** The space free under /var/db for a user that is not root (as df's "Avail"), in MB; -1 when it cannot be read. */
    static long freeUnderVarDb() {
        try {
            return java.nio.file.Files.getFileStore(java.nio.file.Path.of("/var/db")).getUsableSpace() / (1024L * 1024L);
        } catch (java.io.IOException | RuntimeException e) {
            return -1;
        }
    }

    /**
     * Measures how much the re-snapshot will really weigh, instead of relying on a fixed threshold.
     * The JSON converter with schemas.enable=true repeats the schema in EVERY message, so
     * the space used on the topics is a multiple of the source. When it cannot be measured: success false, the reason
     * in "error" and its status in "status" (500: no password, MySQL failing; 404: no table to measure).
     */
    static JSONObject runMigrationSizing() {
        JSONObject r = new JSONObject();
        String pw = password.get();
        if (pw == null || pw.isEmpty()) return r.put("success", false).put("status", 500).put("error", I18n.tr("server.kafka.sizing.noPassword"));

        // Database actually captured by the active connector, if there is one.
        String captured = "";
        java.util.List<String> conns = org.daemoxcp.web.system.KafkaConnect.connectors();
        if (conns != null && !conns.isEmpty()) {
            String cfg = org.daemoxcp.web.system.KafkaConnect.get(org.daemoxcp.web.system.KafkaConnect.connectorPath(conns.get(0), "/config")).body();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"database\\.include\\.list\"\\s*:\\s*\"([^\"]+)\"").matcher(cfg);
            if (m.find()) captured = m.group(1).split(",")[0].trim();
        }

        // In bytes: rounded to megabytes in the query, a database under half a megabyte read as 0 and "could not be
        // measured" (28/11/2026). No tables at all (NULL) is the one case without a measure.
        long dbMb;
        try {
            dbMb = sizeMb(measure.bytes(pw, captured));
        } catch (SQLException | RuntimeException e) {
            KafkaApi.LOGGER.log(Level.WARNING, "[Kafka] the database's size was not measured", e);
            return r.put("success", false).put("status", 500).put("error", I18n.tr("server.kafka.sizing.failed"));
        }
        String database = captured.isEmpty() ? I18n.tr("server.kafka.sizing.allDatabases") : captured;
        if (dbMb <= 0) return r.put("success", false).put("status", 404).put("error", I18n.tr("server.kafka.sizing.noTables", Map.of("database", database)));

        long free = freeMb.getAsLong();
        String comp = KafkaMigration.currentConnectCompression();

        // Expansion factors, CALIBRATED on a real measurement (30/08/2026, one database):
        // database 2.0 GB (data+indexes) -> ~2.4 GB on the topics, i.e. about 1.2x.
        // The initial estimate was 4-8x and turned out pessimistic by about five times:
        // the database size includes the indexes, which Debezium does NOT replicate,
        // so the real source of the messages is much smaller than the measured total.
        // We still keep a margin above the observed value: repeated JSON schema and
        // tables with many columns and short values can push the ratio up.
        long lowMb = dbMb, highMb = dbMb * 3;
        if (!comp.isEmpty()) { lowMb = dbMb / 2; highMb = dbMb; }

        String verdict;
        if (free >= highMb + 5120) verdict = "ok";
        else if (free >= highMb) verdict = "tight";
        else verdict = "insufficient";

        r.put("success", true);
        r.put("database", database);
        r.put("dbMb", dbMb);
        r.put("freeMb", free);
        r.put("estLowMb", lowMb);
        r.put("estHighMb", highMb);
        r.put("compression", comp);
        r.put("verdict", verdict);
        return r;
    }

    /**
     * Read-only preflight: touches nothing, only says whether it can start.
     * A single "fail" and the migration stays blocked on the server side.
     */
    static JSONArray runMigrationPreflight() {
        JSONArray c = new JSONArray();

        String metaVer = KafkaServices.metaValue("version");
        if (metaVer == null) metaVer = "";
        KafkaApi.addCheck(c, I18n.tr("server.kafka.mig.mode"), "1".equals(metaVer) ? "warn" : "ok",
                metaVer.isEmpty() ? I18n.tr("server.kafka.mig.metaMissing")
                        : ("1".equals(metaVer) ? I18n.tr("server.kafka.mig.alreadyKraft")
                                               : I18n.tr("server.kafka.mig.badFormat", Map.of("version", metaVer))));

        String ver = KafkaServices.said(KafkaServices.PKG, "query", "%v", "kafka");
        String major = ver.contains(".") ? ver.substring(0, ver.indexOf('.')) : "";
        KafkaApi.addCheck(c, I18n.tr("server.kafka.mig.version"), ver.isEmpty() ? "fail" : "ok",
                ver.isEmpty() ? I18n.tr("server.kafka.mig.noPkg")
                        : ver + ("3".equals(major) ? I18n.tr("server.kafka.mig.kraftSupported") : I18n.tr("server.kafka.mig.kraftOnly")));

        boolean locked = KafkaMigration.kafkaLocked();
        KafkaApi.addCheck(c, I18n.tr("server.kafka.mig.locked"), locked ? "ok" : "warn",
                I18n.tr(locked ? "server.kafka.mig.lockedYes" : "server.kafka.mig.lockedNo"));

        // Space: measured on the real database, not on an invented threshold.
        JSONObject sz = runMigrationSizing();
        long free = freeMb.getAsLong();
        if (sz.optBoolean("success", false)) {
            String v = sz.getString("verdict");
            String comp = sz.getString("compression");
            KafkaApi.addCheck(c, I18n.tr("server.kafka.mig.space"),
                    "ok".equals(v) ? "ok" : ("tight".equals(v) ? "warn" : "fail"),
                    I18n.tr("server.kafka.mig.spaceDetail", Map.of(
                            "db", sz.getString("database"), "dbMb", sz.getLong("dbMb"),
                            "low", sz.getLong("estLowMb"), "high", sz.getLong("estHighMb"),
                            "comp", comp.isEmpty() ? I18n.tr("server.kafka.mig.noCompression") : I18n.tr("server.kafka.mig.compression", Map.of("type", comp)),
                            "free", sz.getLong("freeMb"),
                            "verdict", "insufficient".equals(v) ? I18n.tr("server.kafka.mig.notEnough") : ("tight".equals(v) ? I18n.tr("server.kafka.mig.tight") : ""))));
        } else {
            KafkaApi.addCheck(c, I18n.tr("server.kafka.mig.freeSpace"), free >= MIGRATION_MIN_FREE_MB ? "warn" : "fail",
                    (free < 0 ? I18n.tr("server.kafka.check.unknown") : I18n.tr("server.kafka.mig.freeMb", Map.of("n", free)))
                            + I18n.tr("server.kafka.mig.measureFailed", Map.of("error", sz.optString("error", "?"), "min", MIGRATION_MIN_FREE_MB)));
        }
        String comp = KafkaMigration.currentConnectCompression();
        boolean plentyOfSpace = sz.optBoolean("success", false) && "ok".equals(sz.optString("verdict", ""));
        KafkaApi.addCheck(c, I18n.tr("server.kafka.mig.topicCompression"),
                (!comp.isEmpty() || plentyOfSpace) ? "ok" : "warn",
                !comp.isEmpty() ? I18n.tr("server.kafka.mig.compressionOn", Map.of("type", comp))
                        : I18n.tr(plentyOfSpace ? "server.kafka.mig.compressionNotNeeded" : "server.kafka.mig.compressionAdvised"));

        boolean scriptOk = KafkaServices.linesOf(java.nio.file.Path.of(KafkaMaintenance.INSTALL_SCRIPT)).stream()
                .anyMatch(l -> l.startsWith("process.roles="));
        KafkaApi.addCheck(c, I18n.tr("server.kafka.mig.script"), scriptOk ? "ok" : "fail",
                I18n.tr(scriptOk ? "server.kafka.mig.scriptOk" : "server.kafka.mig.scriptOld", Map.of("script", KafkaMaintenance.INSTALL_SCRIPT)));

        // Connect not answering is no connector: its connectors could be neither saved nor counted (until 06/12/2026 it
        // said "no active connector", and the move went on to lose them).
        java.util.List<String> connList = KafkaMigration.connectorNames();
        KafkaApi.addCheck(c, I18n.tr("server.kafka.mig.connectors"), connList == null ? "fail" : "ok",
                connList == null ? I18n.tr("server.kafka.mig.connectDown")
                        : connList.isEmpty() ? I18n.tr("server.kafka.mig.noConnectors")
                        : I18n.tr("server.kafka.mig.someConnectors", Map.of("n", connList.size())));

        String bk = KafkaMaintenance.latestMigrationBackup();
        KafkaApi.addCheck(c, I18n.tr("server.kafka.mig.backup"), bk.isEmpty() ? "warn" : "ok",
                bk.isEmpty() ? I18n.tr("server.kafka.mig.noBackup") : bk);

        // Kafka Connect heap. A re-snapshot sends the whole database through the
        // producer: if the heap is not set, the JVM uses its own default (a quarter
        // of the RAM) and with high max.request.size and buffer.memory you get OutOfMemoryError
        // once the snapshot has started. It happened on 30/08/2026 during the move to Kafka 4.3.
        String cjo = KafkaServices.said(KafkaServices.SYSRC, "-n", "kafka_connect_java_opts");
        long xmx = 0;
        java.util.regex.Matcher mx = java.util.regex.Pattern.compile("-Xmx(\\d+)([mMgG])").matcher(cjo);
        if (mx.find()) {
            xmx = Long.parseLong(mx.group(1));
            if (mx.group(2).equalsIgnoreCase("g")) xmx *= 1024;
        }
        long ramMb = KafkaSettings.physicalMb.getAsLong();
        long defaultJvmMb = ramMb > 0 ? ramMb / 4 : 0;
        // Threshold: the producer must be able to keep several max.request.size batches in flight.
        long minimumMb = 1024;
        KafkaApi.addCheck(c, I18n.tr("server.kafka.mig.heap"),
                xmx >= minimumMb ? "ok" : "fail",
                xmx > 0
                    ? I18n.tr("server.kafka.mig.heapSet", Map.of("mb", xmx))
                      + (xmx < minimumMb ? I18n.tr("server.kafka.mig.heapLow", Map.of("min", minimumMb)) : "")
                    : I18n.tr("server.kafka.mig.heapUnset")
                      + (defaultJvmMb > 0 ? I18n.tr("server.kafka.mig.heapDefault", Map.of("mb", defaultJvmMb, "ram", ramMb)) : "")
                      + I18n.tr("server.kafka.mig.heapAdvice"));

        return c;
    }

    /** Phase 4: check independent of the script's output. */
    static JSONArray runMigrationVerify() {
        JSONArray c = new JSONArray();

        String metaVer = KafkaServices.metaValue("version");
        if (metaVer == null) metaVer = "";
        String clusterId = KafkaServices.metaValue("cluster.id");
        KafkaApi.addCheck(c, I18n.tr("server.kafka.verify.storage"), "1".equals(metaVer) ? "ok" : "fail",
                "1".equals(metaVer)
                        ? "version=1, cluster.id " + (clusterId == null ? "" : clusterId)
                        : I18n.tr("server.kafka.verify.expected", Map.of("version", metaVer.isEmpty() ? I18n.tr("server.kafka.verify.absent") : metaVer)));

        boolean kUp = KafkaServices.answers.test("kafka"), ctlUp = KafkaServices.answers.test("controller"), cUp = KafkaServices.answers.test("connect");
        KafkaApi.addCheck(c, I18n.tr("server.kafka.verify.broker"), kUp ? "ok" : "fail", I18n.tr(kUp ? "server.kafka.svc.up" : "server.kafka.svc.down"));
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.controllerPort"), ctlUp ? "ok" : "fail", I18n.tr(ctlUp ? "server.kafka.svc.up" : "server.kafka.svc.down"));
        KafkaApi.addCheck(c, I18n.tr("server.kafka.check.connectPort"), cUp ? "ok" : "fail", I18n.tr(cUp ? "server.kafka.svc.up" : "server.kafka.svc.down"));

        if (kUp) {
            String q = KafkaServices.quorum();
            KafkaApi.addCheck(c, "Quorum KRaft", q.contains("LeaderId") ? "ok" : "warn",
                    q.isEmpty() ? I18n.tr("server.kafka.check.noAnswer") : q.replace("\n", "  "));
        }
        return c;
    }
}
