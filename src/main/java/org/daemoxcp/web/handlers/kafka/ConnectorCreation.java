package org.daemoxcp.web.handlers.kafka;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.DebeziumUser;
import org.daemoxcp.web.system.KafkaConnect;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A Debezium connector created step by step over the stream: from the page's fields or a preset, the checks, the
 * connector in Connect, the snapshot followed to its end.
 *
 * <p>Split out of {@link KafkaEventStream} (CLASS-SPLIT.md, stage 3). In the pages' shape since PAGES-SHAPE.md section 7
 * (06/12/2026): the form's fields and a preset's are the same fields, checked by the same rule
 * ({@link KafkaPresets#connectorError}) and refused never cleaned (until then a port that was not one became 3306 and a
 * table list was trimmed); a prefix another connector writes under is refused; tables that could not be read are said,
 * not taken for "no table with a primary key"; a requested table that cannot be captured is named; the configuration
 * the connector needs is never guessed (whether this server's MySQL asks for client certificates, Debezium's
 * keystore); a connector deleted, or Connect gone, while the snapshot runs ends the stream with its reason; no
 * exception's text reaches the page (rule r19); the creation is in the audit log.
 */
final class ConnectorCreation {

    private ConnectorCreation() {}

    /** The MySQL a connector reads, as the creation looks at it before anything is made. */
    record Target(String host, int port, String user, String password, String database, String sslMode) {}

    /** Makes the connector in Connect: null when Connect has it, otherwise why not (nothing of it left). */
    interface Maker {
        String make(String name, Target target, String prefix, List<String> tables);
    }

    // Seams for the tests (ConnectorCreationTest): the longest the stream follows a snapshot (then the page is told, and
    // the connector goes on), the pauses between the looks at it (doubled up to the longest), what the MySQL says of its
    // requirements (null: met) and of its tables with a primary key (null: not read), the connector made in Connect.
    static volatile long maxWaitMs = 15 * 60 * 1000;
    static volatile long firstLookMs = 5000;
    static volatile long longestLookMs = 30000;
    static volatile java.util.function.Function<Target, String> requirements = t ->
            ConnectorMysql.checkMysqlRequirements(t.host(), t.port(), t.user(), t.password(), t.database(), t.sslMode());
    static volatile java.util.function.Function<Target, List<String>> tablesWithKey = t ->
            ConnectorMysql.getTablesWithPrimaryKey(t.host(), t.port(), t.user(), t.password(), t.database(), t.sslMode());
    static volatile Maker maker = (name, t, prefix, tables) ->
            inConnect(name, t.host(), t.port(), t.user(), t.password(), t.database(), prefix, t.sslMode(), tables);

    /** A connector from a preset saved in the panel (its password included, server side): the same creation. */
    static void createFromPreset(Object presetName, OutputStream os, String turnId) throws IOException {
        if (!(presetName instanceof String name) || !KafkaPresets.validName(name)) {
            error(os, I18n.tr("server.kafka.sse.noPreset"));
            return;
        }
        JSONObject preset = Main.dbManager.getKafkaPreset(name);
        if (preset == null) {
            error(os, I18n.tr("server.kafka.sse.presetNotFound", Map.of("name", name)));
            return;
        }
        create(preset, os, turnId);
    }

    /** A connector from the fields of the page's form or of a preset: progress, then "complete" or "error_event". */
    static void create(JSONObject fields, OutputStream os, String turnId) throws IOException {
        String why;
        try {
            why = steps(fields, os, turnId, System.currentTimeMillis());
        } catch (IOException e) {
            throw e; // the page went away: nothing more to send
        } catch (Exception e) {
            KafkaEventStream.LOGGER.log(Level.SEVERE, "Error creating a connector", e);
            why = I18n.tr("server.kafka.sse.failed");
        }
        if (why != null) error(os, why);
    }

    /** The creation's steps: null when "complete" was sent, otherwise why it stopped (sent as "error_event"). */
    private static String steps(JSONObject fields, OutputStream os, String turnId, long start) throws Exception {
        progress(os, "init", I18n.tr("server.kafka.sse.start"), 0);
        if (!KafkaConnect.up()) return I18n.tr("server.kafka.connectDown");

        progress(os, "config", I18n.tr("server.kafka.sse.config"), 5);
        String bad = KafkaPresets.connectorError(fields);
        if (bad != null) return I18n.tr(bad);
        String host = fields.getString("dbHost");
        int port = Integer.parseInt(fields.getString("dbPort"));
        String user = fields.getString("dbUser");
        String password = fields.optString("dbPassword", "");
        String database = fields.getString("dbName");
        String sslMode = fields.getString("sslMode");
        String description = fields.optString("description", "");
        String prefix = KafkaPresets.topicPrefix(fields);
        boolean local = DebeziumUser.isLocal(host);
        // Another machine's MySQL is read with the form's user: without its password there is nothing to read with.
        if (!local && password.isEmpty()) return I18n.tr("server.kafka.param.password");
        List<String> include = entries(fields.optString("tableIncludeList", ""));
        List<String> exclude = entries(fields.optString("tableExcludeList", ""));
        List<String> elsewhere = otherDatabases(include, exclude, database);
        if (!elsewhere.isEmpty())
            return I18n.tr("server.kafka.sse.otherDatabase", Map.of("database", database, "list", String.join(", ", elsewhere)));
        String taken = ConnectorTopics.prefixTaken(prefix);
        if (taken != null) return taken;
        String name = KafkaPresets.baseName(fields) + "-" + System.currentTimeMillis();

        // The MySQL the connector will read, checked before anything is made: the connection (another machine's over TLS
        // with the form's user), the binlog on and in ROW format, a server_id, REPLICATION, the database.
        progress(os, "analyze", I18n.tr("server.kafka.sse.analyze"), 10);
        Target target = new Target(host, port, user, password, database, sslMode);
        String preflight = requirements.apply(target);
        if (preflight != null) return preflight;
        List<String> withKey = tablesWithKey.apply(target);
        if (withKey == null) return I18n.tr("server.kafka.sse.tablesUnread", Map.of("name", database));
        Chosen chosen = chosen(withKey, include, exclude);
        if (chosen.tables().isEmpty())
            return include.isEmpty() ? I18n.tr("server.kafka.sse.noPk") : I18n.tr("server.kafka.sse.noneWithPk", Map.of("n", include.size()));
        String found = exclude.isEmpty() ? I18n.tr("server.kafka.sse.foundPk", Map.of("total", chosen.before()))
                : I18n.tr("server.kafka.sse.foundExcluded", Map.of("total", chosen.before(), "excluded", chosen.excluded(),
                        "sync", chosen.tables().size()));
        if (!chosen.missing().isEmpty())
            found += " " + I18n.tr("server.kafka.sse.notCapturable", Map.of("n", chosen.missing().size(), "list", String.join(", ", chosen.missing())));
        progress(os, "analyze", found, 15);

        progress(os, "create", I18n.tr("server.kafka.sse.sending"), 20);
        String refused = maker.make(name, target, prefix, chosen.tables());
        if (refused != null) return refused;
        org.daemoxcp.web.security.AuthStore.audit(null, "KAFKA_CONNECTOR_CREATED",
                "connector=" + name + " database=" + database + " host=" + (local ? "local" : host), null);

        // The panel's row of the connector: its database, its prefix and its description, which the list shows and the
        // description's update changes.
        String created = I18n.tr("server.kafka.sse.created", Map.of("name", name));
        if (!Main.dbManager.insertKafkaConnector(name, description, prefix, database)) {
            KafkaEventStream.LOGGER.warning("The panel's row of connector " + name + " was not written");
            created += " " + I18n.tr("server.kafka.sse.rowNotWritten");
        }
        progress(os, "create", created, 25);

        // Connect has the connector: the Kafka turn goes back (KafkaOperation), the snapshot is Connect's work. Before the
        // next event: in the work part, root lets the other pages go on as soon as an event follows the release
        // (ROOT-REDUCTION.md stage 4b), and the snapshot's first look can take seconds.
        org.daemoxcp.web.system.KafkaOperation.release(turnId);

        progress(os, "snapshot", I18n.tr("server.kafka.sse.snapshot"), 30);
        // Without the handlers' lock: the other pages keep answering while the snapshot runs (outsideTheLock).
        int expected = chosen.tables().size();
        return SSLWebServer.outsideTheLock(() -> followSnapshot(name, expected, prefix, database, os, start));
    }

    /** The tables chosen: those to capture, the requested ones that cannot be, how many before and how many excluded. */
    record Chosen(List<String> tables, List<String> missing, int before, int excluded) {}

    /**
     * The tables a connector captures, of those with a primary key: the requested ones when a list was given (a table
     * without a primary key Debezium cannot capture: named in {@code missing}), less the excluded ones (an excluded table
     * that is not there is excluded anyway). Names compared as Debezium compares them, case ignored. Pure.
     */
    static Chosen chosen(List<String> withKey, List<String> include, List<String> exclude) {
        List<String> tables = new ArrayList<>(withKey);
        List<String> missing = new ArrayList<>();
        if (!include.isEmpty()) {
            Set<String> have = lower(withKey);
            Set<String> wanted = new HashSet<>();
            for (String e : include) {
                String t = tableOf(e);
                wanted.add(t.toLowerCase(Locale.ROOT));
                if (!have.contains(t.toLowerCase(Locale.ROOT)) && !missing.contains(t)) missing.add(t);
            }
            tables.removeIf(t -> !wanted.contains(t.toLowerCase(Locale.ROOT)));
        }
        int before = tables.size();
        Set<String> out = new HashSet<>();
        for (String e : exclude) out.add(tableOf(e).toLowerCase(Locale.ROOT));
        tables.removeIf(t -> out.contains(t.toLowerCase(Locale.ROOT)));
        return new Chosen(tables, missing, before, before - tables.size());
    }

    private static Set<String> lower(List<String> names) {
        Set<String> out = new HashSet<>();
        for (String n : names) out.add(n.toLowerCase(Locale.ROOT));
        return out;
    }

    /** A table list's entries as {@link KafkaPresets#connectorError} accepted it (single commas, no spaces). */
    static List<String> entries(String list) {
        return list.isEmpty() ? List.of() : List.of(list.split(","));
    }

    /** An entry's table: "table", or the table of "database.table". */
    private static String tableOf(String entry) {
        return entry.substring(entry.indexOf('.') + 1);
    }

    /** The entries of the lists that name another database than the connector's, which it never reads. Pure. */
    static List<String> otherDatabases(List<String> include, List<String> exclude, String database) {
        List<String> out = new ArrayList<>();
        for (List<String> list : List.of(include, exclude))
            for (String e : list) if (e.indexOf('.') > 0 && !e.substring(0, e.indexOf('.')).equals(database)) out.add(e);
        return out;
    }

    /**
     * A table.include.list entry for a database's table: each name as it is, the characters a pattern reads otherwise
     * escaped (Debezium reads each entry as a pattern over the whole name: "order$items" never matched itself, and the
     * table was not captured), the dot between the two as a pattern reads it. Pure.
     */
    static String includeEntry(String database, String table) {
        return escaped(database) + "." + escaped(table);
    }

    private static String escaped(String name) {
        StringBuilder b = new StringBuilder();
        for (char c : name.toCharArray()) {
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_')) b.append('\\');
            b.append(c);
        }
        return b.toString();
    }

    /**
     * Follows the snapshot until the connector streams the binlog: null once "complete" was sent (at the end, or when
     * the stream stops following after {@link #maxWaitMs} and the connector goes on), otherwise why it stopped. Each
     * look starts Kafka's tools (a JVM each): 5, 10, 20, then every 30 seconds.
     */
    static String followSnapshot(String name, int expected, String prefix, String database, OutputStream os, long start) throws IOException {
        long wait = firstLookMs;
        while (true) {
            long elapsed = (System.currentTimeMillis() - start) / 1000;
            if (System.currentTimeMillis() - start > maxWaitMs) {
                KafkaEventStream.sendSSE(os, "complete", new JSONObject().put("success", true).put("timeout", true).put("connectorName", name)
                        .put("message", I18n.tr("server.kafka.sse.pollingStopped", Map.of("name", name))));
                KafkaEventStream.LOGGER.info("Connector " + name + ": the stream stopped following its snapshot, which goes on");
                return null;
            }
            KafkaConnect.Reply reply = KafkaConnect.get(KafkaConnect.connectorPath(name, "/status"));
            // A status not found is a connector gone only when Connect no longer has the connector either: right after
            // its creation, or while Connect's workers share the work out again, the status may not be written yet
            // and Connect answers 404 for a connector it has (measured on the VM on 06/12/2026: the stream said
            // "deleted" for a connector Connect kept). Any other answer about the connector: the next look.
            if (reply.status() == 404 && KafkaConnect.get(KafkaConnect.connectorPath(name, null)).status() == 404)
                return I18n.tr("server.kafka.sse.connectorGone", Map.of("name", name));
            JSONObject status = null;
            try {
                if (reply.ok()) status = reply.json();
            } catch (RuntimeException e) {
                status = null;
            }
            // Connect not answering (restarting) or saying something else: the next look.
            if (status != null) {
                JSONObject connector = status.optJSONObject("connector");
                JSONArray tasks = status.optJSONArray("tasks");
                JSONObject task = tasks != null && tasks.length() > 0 ? tasks.optJSONObject(0) : null;
                String connectorState = connector == null ? "UNKNOWN" : connector.optString("state", "UNKNOWN");
                String taskState = task == null ? "UNKNOWN" : task.optString("state", "UNKNOWN");
                if ("FAILED".equals(connectorState) || "FAILED".equals(taskState)) {
                    String trace = task != null && "FAILED".equals(taskState) ? task.optString("trace", "")
                            : connector == null ? "" : connector.optString("trace", "");
                    // The whole Java trace in the log, where Connect's own log has it too; the page gets its cause (until
                    // 06/12/2026 the whole trace, class names and lines, in one sentence: rule r19).
                    KafkaEventStream.LOGGER.warning("Connector " + name + " FAILED: " + trace);
                    String reason = reasonOf(trace);
                    return reason.isEmpty() ? I18n.tr("server.kafka.sse.connectorFailedNoReason")
                            : I18n.tr("server.kafka.sse.connectorFailed", Map.of("reason", reason));
                }
                int topics = KafkaTopics.countStartingWith(prefix + "." + database + ".");
                boolean streaming = "streaming".equals(KafkaSnapshots.phaseOf(KafkaSnapshots.lastOffset.apply(name), name));
                if (streaming) {
                    KafkaEventStream.sendSSE(os, "progress", new JSONObject().put("phase", "streaming").put("percent", 100)
                            .put("topicsCreated", topics).put("expectedTables", topics).put("elapsed", elapsed)
                            .put("message", I18n.tr("server.kafka.sse.cdcActive", Map.of("n", topics, "s", elapsed))));
                    KafkaEventStream.sendSSE(os, "complete", new JSONObject().put("success", true).put("connectorName", name)
                            .put("topicsCreated", topics).put("tablesAnalyzed", expected).put("elapsedSeconds", elapsed)
                            .put("message", I18n.tr("server.kafka.sse.success", Map.of("n", topics, "s", elapsed))));
                    return null;
                }
                int percent = Math.min(95, 30 + (int) (topics * 65.0 / Math.max(expected, 1)));
                KafkaEventStream.sendSSE(os, "progress", new JSONObject().put("phase", "snapshot").put("percent", percent)
                        .put("topicsCreated", topics).put("expectedTables", expected).put("elapsed", elapsed)
                        .put("message", I18n.tr("server.kafka.sse.snapshotProgress", Map.of("n", topics, "total", expected, "s", elapsed))));
            }
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return I18n.tr("server.kafka.sse.stopped", Map.of("name", name));
            }
            wait = Math.min(wait * 2, longestLookMs);
        }
    }

    /**
     * What a trace of Connect's says went wrong: its last "Caused by:" line without those words (the first cause, the
     * one that started it), otherwise its first line; at most 300 characters, "" when there is none. Pure.
     */
    static String reasonOf(String trace) {
        String reason = "";
        for (String line : (trace == null ? "" : trace).split("\n")) {
            String l = line.strip();
            if (reason.isEmpty() && !l.isEmpty()) reason = l;
            if (l.startsWith("Caused by: ") && l.length() > 11) reason = l.substring(11);
        }
        return reason.length() > 300 ? reason.substring(0, 300) + "..." : reason;
    }

    /**
     * The connector made in Connect: null when Connect has it, otherwise why not. When it was not made, nothing of it is
     * left: its MySQL user and the file of its password go (KafkaConnect.dropUserIfNoConnector).
     */
    static String inConnect(String name, String host, int port, String user, String password, String database,
                                     String prefix, String sslMode, List<String> tables) {
        String[] made = new String[1]; // the MySQL user made for it
        String refused = inConnectSteps(name, host, port, user, password, database, prefix, sslMode, tables, made);
        // Also when no user was made: the file with the MySQL password is written under its name for a remote MySQL too,
        // and it stayed after a failed creation (26/11/2026, seen on the VM).
        if (refused != null) KafkaConnect.dropUserIfNoConnector(name, made[0] == null ? "" : made[0]);
        return refused;
    }

    private static String inConnectSteps(String name, String host, int port, String user, String password, String database,
                                         String prefix, String sslMode, List<String> tables, String[] made) {
        boolean local = DebeziumUser.isLocal(host);
        // This machine's MySQL: the connector logs in with a user of its own, never a site's (DebeziumUser), and only with
        // Debezium's certificate (MYSQL-ACCOUNT-CERTS.md stage 4): its keystore and truststore first, made by root
        // (DebeziumTls.keystore), whose answer names the CA the user requires. Never for another machine's: the panel's
        // CA is not its CA (security review 01/12/2026, F11).
        JSONObject ks = null;
        if (local) {
            ks = DebeziumTls.keystore();
            if (ks == null) return I18n.tr("server.kafka.sse.noKeystore");
            JSONObject own = DebeziumUser.create(name, database, ks.optString("issuer", ""));
            if (!own.optBoolean("success")) return I18n.tr("server.kafka.cdcUser.failed", Map.of("error", own.optString("error")));
            user = own.getString("user");
            password = own.getString("password");
            made[0] = user;
        }

        JSONObject config = new JSONObject();
        config.put("connector.class", "io.debezium.connector.mysql.MySqlConnector");
        config.put("tasks.max", "1");
        // This machine as 127.0.0.1, never "localhost": the connector's own user exists only @'127.0.0.1', and localhost
        // may resolve to ::1 first. An IPv6 address in brackets, as Debezium puts it into its JDBC URL.
        config.put("database.hostname", DebeziumUser.hostFor(host));
        config.put("database.port", String.valueOf(port));
        config.put("database.user", user);
        // In a file only root and kafka read, once Kafka has its authentication (KafkaAuth): never in the configuration.
        try {
            config.put("database.password", org.daemoxcp.web.system.KafkaAuth.connectorPassword(name, password));
        } catch (IllegalStateException e) {
            KafkaEventStream.LOGGER.warning("Connector " + name + ": its MySQL password not put in its file: " + e.getMessage());
            return I18n.tr("server.kafka.sse.secretRefused");
        }
        config.put("database.server.id", String.valueOf(KafkaConnect.freeServerId()));
        config.put("database.server.name", prefix);
        config.put("topic.prefix", prefix);
        config.put("database.include.list", database);
        List<String> entries = new ArrayList<>();
        for (String t : tables) entries.add(includeEntry(database, t));
        config.put("table.include.list", String.join(",", entries));
        config.put("include.schema.changes", "false");
        config.put("schema.history.internal.kafka.bootstrap.servers", KafkaEventStream.KAFKA_BOOTSTRAP);
        // The schema history logs in to Kafka as connect, its password in a file (KafkaAuth); nothing without.
        JSONObject historyAuth = org.daemoxcp.web.system.KafkaAuth.schemaHistory();
        for (String k : historyAuth.keySet()) config.put(k, historyAuth.getString(k));
        config.put("schema.history.internal.kafka.topic", ConnectorTopics.HISTORY_PREFIX + prefix);
        config.put("snapshot.mode", "initial");
        // Its place in MySQL's binary log saved even when nobody writes its tables (ConnectorHeartbeat says why).
        config.put(org.daemoxcp.web.system.ConnectorHeartbeat.KEY, org.daemoxcp.web.system.ConnectorHeartbeat.MILLIS);
        config.put("database.ssl.mode", sslMode);
        // The server's time zone, where MySQL runs (it was Europe/Rome for every server).
        config.put("database.connectionTimeZone", KafkaConnect.timeZone());
        config.put("decimal.handling.mode", "string");
        config.put("time.precision.mode", "connect");
        // max.request.size must match the broker's message.max.bytes (20 MB, written by the panel in server.properties):
        // a higher value is useless, because the broker would reject the message anyway. And with compression.type=lz4
        // that number becomes the size of the compression buffer: at 2147483647 the producer asks for 2 GB, more than the
        // whole Connect heap, and goes into OutOfMemoryError as soon as the snapshot starts.
        config.put("producer.override.max.request.size", "20971520");  // 20 MB
        config.put("producer.override.buffer.memory", "41943040");     // 40 MB
        config.put("producer.override.batch.size", "32768");           // 32 KB
        config.put("producer.override.compression.type", "lz4");

        // This machine's MySQL: Debezium's certificate given, MySQL's checked with the panel's CA (verify_ca), whatever
        // the form said: its user requires that certificate. Until 19/12/2026 only when the MySQL page's switch asked
        // for client certificates, and the user required nothing of its own.
        if (local) config = DebeziumTls.withKeystore(config, ks);

        // Connect's own check first: an error in the configuration comes back in words (field: reason). The same error on
        // the POST is a NullPointerException of Connect's (measured with Kafka 4.3.1, Debezium 3.6.1).
        List<String> invalid = KafkaConnect.validate("io.debezium.connector.mysql.MySqlConnector", new JSONObject(config.toString()).put("name", name));
        if (!invalid.isEmpty()) return I18n.tr("server.kafka.sse.invalidConfig", Map.of("list", String.join("; ", invalid)));

        // Two minutes: Debezium checks MySQL before it answers.
        KafkaConnect.Reply resp = KafkaConnect.call("POST", "/connectors", new JSONObject().put("name", name).put("config", config).toString(),
                java.time.Duration.ofMinutes(2));
        if (resp.ok()) return null;
        // 409: a connector of that name (never: the name ends with the time), or Connect rebalancing its workers.
        if (resp.status() == 409) return I18n.tr("server.kafka.sse.conflict");
        if (!resp.answered()) return KafkaConnect.up() ? I18n.tr("server.kafka.connect.timeout") : I18n.tr("server.kafka.connect.portDown");
        return I18n.tr("server.kafka.sse.createError", Map.of("code", resp.status(), "body", KafkaConnect.redacted(resp.body())));
    }

    private static void progress(OutputStream os, String phase, String message, int percent) throws IOException {
        KafkaEventStream.sendSSE(os, "progress", new JSONObject().put("phase", phase).put("message", message).put("percent", percent));
    }

    private static void error(OutputStream os, String why) throws IOException {
        KafkaEventStream.sendSSE(os, "error_event", new JSONObject().put("success", false).put("error", why));
    }
}
