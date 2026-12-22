package org.daemoxcp.web.handlers.kafka;

import org.daemoxcp.web.handlers.mysql.MysqlHandAccounts;
import org.daemoxcp.web.handlers.mysql.MysqlTlsActions;
import org.daemoxcp.web.handlers.mysql.MysqlTlsClientCert;
import org.daemoxcp.web.handlers.mysql.MysqlTlsDiagnostics;
import org.daemoxcp.web.handlers.mysql.MysqlTlsServerCert;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * POST /kafka_api {action, ...}, the session's CSRF token in the X-CSRF-Token header: the Kafka page's actions and the
 * MySQL SSL page's, each answered by the method of its group (ACTIONS). An action's refusal goes with its status
 * ({@link #refuse}); an action that is not one 400; a change while another holds Kafka's turn 409.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md section 7: until 06/12/2026 another method got an English 405 without
 * Allow, no session an English 401, the body was read with no bound, an action that is not one, a busy turn and an
 * action that failed were answered 200, and the answers had no charset and could be kept by the browser.
 */
public class KafkaApi implements HttpHandler {
    public static final Logger LOGGER = Logger.getLogger(KafkaApi.class.getName());

    /**
     * The longest body: the presets' import (a file of presets) and a certificate chain with its key are the largest,
     * well below. Beyond it 413, never read further.
     */
    static final int MAX_BODY = 2 * 1024 * 1024;

    /** An action's name, as the pages send it: said back only when it is one. */
    private static final java.util.regex.Pattern ACTION = java.util.regex.Pattern.compile("[a-z0-9_]{1,64}");

    /** Where an action's refusal keeps its status, removed before the answer. */
    private static final String STATUS = "\u0000status";

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
            if (request == null) return;
            answer(exchange, sessionId, request);
        }, "POST");
    }

    /**
     * An action's refusal: {"success": false, "error": text} answered with that status. The actions of every group
     * refuse through here, the MySQL SSL page's too.
     */
    public static JSONObject refuse(JSONObject response, int status, String text) {
        return response.put("success", false).put("error", text).put(STATUS, status);
    }

    /** A line in the audit log for an action, with the request's administrator and address (rule r22). */
    public static void audit(KafkaCall call, String action, String detail) {
        org.daemoxcp.web.security.AuthStore.audit(Main.sessionsManager.getUsername(call.sessionId()), action, detail, call.ip());
    }

    /**
     * Each action of handlePostRequest and the method that answers it, in its group (CLASS-SPLIT.md, stage 3);
     * an action that is not here gets the default's answer.
     */
    static final Map<String, KafkaAction> ACTIONS = Map.ofEntries(
            Map.entry("stream_start", KafkaJobs::actionStreamStart),
            Map.entry("status", KafkaServices::actionStatus),
            Map.entry("start_all", KafkaServices::actionStartAll),
            Map.entry("stop_all", KafkaServices::actionStopAll),
            Map.entry("diagnostics", KafkaServices::actionDiagnostics),
            Map.entry("health_check", KafkaServices::actionHealthCheck),
            Map.entry("repair", KafkaServices::actionRepair),
            Map.entry("migration_preflight", KafkaMigrationChecks::actionMigrationPreflight),
            Map.entry("migration_backup", KafkaMigration::actionMigrationBackup),
            Map.entry("migration_sizing", KafkaMigrationChecks::actionMigrationSizing),
            Map.entry("snapshot_progress", KafkaSnapshots::actionSnapshotProgress),
            Map.entry("orphan_topics", KafkaSnapshots::actionOrphanTopics),
            Map.entry("orphan_topics_delete", KafkaSnapshots::actionOrphanTopicsDelete),
            Map.entry("snapshot_phase", KafkaSnapshots::actionSnapshotPhase),
            Map.entry("migration_lock_packages", KafkaMigration::actionMigrationLockPackages),
            Map.entry("migration_set_compression", KafkaMigration::actionMigrationSetCompression),
            Map.entry("kafka_upgrade_4x", KafkaUpgrade::actionKafkaUpgrade4x),
            Map.entry("migration_verify", KafkaMigrationChecks::actionMigrationVerify),
            Map.entry("kafka_uninstall_preview", KafkaRemoval::actionKafkaUninstallPreview),
            Map.entry("kafka_uninstall", KafkaRemoval::actionKafkaUninstall),
            Map.entry("migration_restore_connectors", KafkaMigration::actionMigrationRestoreConnectors),
            Map.entry("migration_start", KafkaMigration::actionMigrationStart),
            Map.entry("clear_logs", KafkaServices::actionClearLogs),
            Map.entry("list_topics", KafkaTopics::actionListTopics),
            Map.entry("create_topic", KafkaTopics::actionCreateTopic),
            Map.entry("delete_topic", KafkaTopics::actionDeleteTopic),
            Map.entry("list_connectors_with_status", KafkaConnectors::actionListConnectorsWithStatus),
            Map.entry("pause_connector", KafkaConnectors::actionPauseConnector),
            Map.entry("resume_connector", KafkaConnectors::actionResumeConnector),
            Map.entry("delete_connector", KafkaConnectors::actionDeleteConnector),
            Map.entry("connector_status", KafkaConnectors::actionConnectorStatus),
            Map.entry("restart_connector", KafkaConnectors::actionRestartConnector),
            Map.entry("copy_connector_again", KafkaConnectors::actionCopyConnectorAgain),
            Map.entry("cleanup_failed_connectors", KafkaConnectors::actionCleanupFailedConnectors),
            Map.entry("get_mysql_users", KafkaConnectors::actionGetMysqlUsers),
            Map.entry("get_mysql_host", KafkaConnectors::actionGetMysqlHost),
            Map.entry("update_connector_description", KafkaConnectors::actionUpdateConnectorDescription),
            Map.entry("save_preset", KafkaPresets::actionSavePreset),
            Map.entry("list_presets", KafkaPresets::actionListPresets),
            Map.entry("delete_preset", KafkaPresets::actionDeletePreset),
            Map.entry("export_presets", KafkaPresets::actionExportPresets),
            Map.entry("import_presets", KafkaPresets::actionImportPresets),
            Map.entry("get_broker_config", KafkaSettings::actionGetBrokerConfig),
            Map.entry("update_broker_config", KafkaSettings::actionUpdateBrokerConfig),
            Map.entry("get_memory_config", KafkaSettings::actionGetMemoryConfig),
            Map.entry("update_memory_config", KafkaSettings::actionUpdateMemoryConfig),
            Map.entry("kafka_job_status", KafkaJobs::actionKafkaJobStatus),
            Map.entry("get_mysql_ssl_config", MysqlTlsActions::actionGetMysqlSslConfig),
            Map.entry("set_mysql_ssl_options", MysqlTlsActions::actionSetMysqlSslOptions),
            Map.entry("mysql_ssl_generate_selfsigned", MysqlTlsServerCert::actionMysqlSslGenerateSelfsigned),
            Map.entry("mysql_ssl_generate_client_cert", MysqlTlsClientCert::actionMysqlSslGenerateClientCert),
            Map.entry("mysql_ssl_diagnostics", MysqlTlsDiagnostics::actionMysqlSslDiagnostics),
            Map.entry("mysql_ssl_client_cert_info", MysqlTlsClientCert::actionMysqlSslClientCertInfo),
            Map.entry("mysql_ssl_revoke_client_cert", MysqlTlsClientCert::actionMysqlSslRevokeClientCert),
            Map.entry("mysql_hand_accounts", MysqlHandAccounts::actionMysqlHandAccounts),
            Map.entry("mysql_bind_account", MysqlHandAccounts::actionMysqlBindAccount),
            Map.entry("mysql_unbind_account", MysqlHandAccounts::actionMysqlUnbindAccount));

    private void answer(HttpExchange exchange, String sessionId, JSONObject request) throws IOException {
        // No site user's password is ever added to a request (security review 01/12/2026, F11): a connector to this
        // machine logs in with a user of its own (DebeziumUser) and its look as root, so it was used by nothing but a
        // preset, which kept it when the host was changed to another machine and sent it there.
        if (!(request.opt("action") instanceof String action) || !ACTIONS.containsKey(action)) {
            Object a = request.opt("action");
            LOGGER.info("[Kafka] an action that is not one: " + (a instanceof String t && ACTION.matcher(t).matches() ? t : "?"));
            ExchangeHelpers.fail(exchange, 400, "server.common.unknownRequest");
            return;
        }
        // The work part serves only its own actions (WorkPart.KAFKA_ACTIONS, and the state of its own jobs): the root part
        // forwards no other.
        if (org.daemoxcp.web.util.Shell.inWorkPart()
                && !org.daemoxcp.web.system.WorkPart.servesAction("/kafka_api", action, request.optString("jobId", null))) {
            ExchangeHelpers.fail(exchange, 404, "server.access.forbidden");
            return;
        }

        // The actions that change Kafka, one at a time (KafkaOperation): the turn is taken here, before any check,
        // and released at the end; a job in its own thread receives it (turn[0] set to null) and releases it itself.
        String[] turn = { null };
        String turnLabel = kafkaTurnLabel(action);
        if (turnLabel != null) {
            turn[0] = "kafka-" + action + "-" + System.nanoTime();
            String busy = org.daemoxcp.web.system.KafkaOperation.take(turn[0], turnLabel);
            if (busy != null) {
                ExchangeHelpers.failText(exchange, 409, busy);
                return;
            }
        }

        JSONObject response;
        try {
            response = ACTIONS.get(action).run(new KafkaCall(sessionId, request, new JSONObject(), turn, RequestOrigin.getRealIpAddress(exchange)));
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error processing Kafka action: " + action, e);
            ExchangeHelpers.fail(exchange, 500, "server.kafka.unavailable");
            return;
        } finally {
            if (turn[0] != null) org.daemoxcp.web.system.KafkaOperation.release(turn[0]);
        }
        Object status = response.remove(STATUS);
        if (status instanceof Integer code) {
            JSONObject refusal = new JSONObject().put("success", false).put("error", response.optString("error"));
            // An action that ran and did not reach its end (a start, a stop, a repair): its steps go with its reason.
            if (response.opt("output") instanceof String output) refusal.put("output", output);
            ExchangeHelpers.json(exchange, code, refusal);
        } else {
            ExchangeHelpers.json(exchange, 200, response);
        }
    }

    /**
     * What an action that changes Kafka is called while it holds the turn (KafkaOperation), in the language of the
     * request; null for an action that only reads, or that changes something else.
     */
    public static String kafkaTurnLabel(String action) {
        return switch (action == null ? "" : action) {
            case "create_topic", "delete_topic", "orphan_topics_delete" -> I18n.tr("server.kafka.turn.topics");
            case "start_all", "stop_all", "repair" -> I18n.tr("server.kafka.turn.services");
            case "pause_connector", "resume_connector", "restart_connector", "copy_connector_again" -> I18n.tr("server.kafka.turn.connector");
            case "delete_connector" -> I18n.tr("server.kafka.turn.delete");
            case "cleanup_failed_connectors" -> I18n.tr("server.kafka.turn.cleanupFailed");
            case "update_broker_config", "update_memory_config", "migration_set_compression" -> I18n.tr("server.kafka.turn.settings");
            case "migration_restore_connectors" -> I18n.tr("server.kafka.turn.restore");
            case "migration_backup" -> I18n.tr("server.kafka.turn.backup");
            case "kafka_upgrade_4x" -> I18n.tr("server.w.turn.kafka4");
            case "migration_start" -> I18n.tr("server.kafka.turn.migration");
            case "kafka_uninstall" -> I18n.tr("server.kafka.turn.uninstall");
            default -> null;
        };
    }

    static boolean checkServiceStatus(String service) {
        // rc.d service names/paths vary between installs (on some boxes there is no "kafka"
        // rc script at all), so we detect "running" by checking whether the service
        // port is actually listening on localhost - this is the reliable source of truth.
        int port;
        switch (service) {
            case "kafka":      port = 9092; break;
            // KRaft: in combined mode this listener lives in the broker process itself,
            // so it answers only when the broker is up.
            case "controller": port = 9093; break;
            case "connect":    port = 8083; break;
            default: return false;
        }
        return isPortOpen(port);
    }

    static boolean isPortOpen(int port) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 1500);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static void addCheck(JSONArray arr, String name, String status, String detail) {
        arr.put(new JSONObject().put("name", name).put("status", status).put("detail", detail == null ? "" : detail));
    }

    static String deriveDbNameFromConnector(String connectorName) {
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("^mysql-(.+)-connector(?:-[0-9]+)?$")
            .matcher(connectorName);
        return m.matches() ? m.group(1) : "";
    }

    /**
     * A description a connector or a preset may have (r4): empty, or SecurityUtils' rule for descriptions (the one of
     * MySQL's, from which the form takes it, spaces at its ends refused there). One rule for the form, the presets and
     * the update (until 28/11/2026 each had its own, and a preset none).
     */
    static boolean validDescription(String description) {
        return org.daemoxcp.web.webserver.SecurityUtils.isValidDescription(description);
    }

    static java.util.Map<String, org.json.JSONObject> loadConnectorMeta() {
        java.util.Map<String, org.json.JSONObject> meta = new java.util.HashMap<>();
        // Here or from the work part (ROOT-REDUCTION.md stage 4): the rows as stored.
        try {
            for (org.json.JSONObject r : Main.dbManager.kafkaRows("kafka_connectors")) {
                org.json.JSONObject m = new org.json.JSONObject();
                // The connector's own description, saved by update_connector_description: until 29/11/2026 it was never
                // read here, and the list showed it empty.
                m.put("description", r.optString("description"));
                m.put("topicPrefix", r.optString("topic_prefix"));
                String connectorName = r.optString("connector_name");
                // The database the connector was made for; derived from its name only for rows without it.
                String dbName = r.optString("database_name");
                if (dbName.isEmpty()) dbName = deriveDbNameFromConnector(connectorName);
                m.put("databaseName", dbName);
                m.put("mysqlDescription", Main.dbManager.getMysqlDescriptionByDatabase(dbName));
                meta.put(connectorName, m);
            }
        } catch (Exception e) { LOGGER.warning("loadConnectorMeta error: " + e.getMessage()); }
        return meta;
    }

    static boolean isValidConnectorName(String name) {
        return name != null && name.matches("^[a-zA-Z0-9_-]+$") && name.length() <= 100;
    }

    /**
     * The connection parameters of a connector, allowlisted. Database name, user and
     * host go into the JDBC URL and into the Debezium configuration: one "?" or "&" too many
     * would add options to the driver (allowLoadLocalInfile, autoDeserialize...).
     * Returns the message key, or null if all is well.
     */
    public static String connectorParamsError(String baseName, String host, int port, String user, String database,
                                       String topicPrefix, String sslMode) {
        if (baseName == null || !baseName.matches("[A-Za-z0-9_-]{1,80}")) return "server.kafka.param.name";
        // A name or an address (HostLiteral): it goes into a JDBC URL, where one "?" too many adds options.
        if (org.daemoxcp.web.util.HostLiteral.field(host) == null) return "server.kafka.param.host";
        // Debezium refuses an IPv6 address in database.hostname, bare or in brackets (measured with Debezium 3.6.1:
        // "only the underscore, hyphen, dot and alphanumeric characters are allowed"), and Connect turned that refusal
        // into a NullPointerException. A name with an AAAA record works, over IPv6 (measured). ::1 is this machine,
        // which the connector reaches as 127.0.0.1.
        if (org.daemoxcp.web.util.HostLiteral.ipv6(host) != null && !org.daemoxcp.web.system.DebeziumUser.isLocal(host))
            return "server.kafka.param.hostIpv6";
        if (port < 1 || port > 65535) return "server.kafka.param.port";
        if (user == null || !user.matches("[A-Za-z0-9_.-]{1,32}")) return "server.kafka.param.user";
        if (!SSLWebServer.validMysqlName(database)) return "server.kafka.param.database";
        if (topicPrefix == null || !topicPrefix.matches("[A-Za-z0-9_.-]{1,100}")) return "server.kafka.param.topicPrefix";
        if (!java.util.Set.of("disabled", "preferred", "required", "verify_ca", "verify_identity").contains(sslMode)) return "server.kafka.param.sslMode";
        // A MySQL on another machine: the connection must be encrypted. "preferred" falls back to clear text when
        // someone in the middle says TLS is not there, and the replication user's password goes with it.
        if (!org.daemoxcp.web.system.DebeziumUser.isLocal(host) && ("disabled".equals(sslMode) || "preferred".equals(sslMode)))
            return "server.kafka.param.sslRemote";
        return null;
    }

    static boolean deleteConnector(String name) {
        if (!isValidConnectorName(name)) return false;
        // Its own MySQL user and its password's file go with it; a site's user or a remote one is never touched.
        return org.daemoxcp.web.system.KafkaConnect.deleteWithItsUser(name);
    }

    /**
     * Get connector status including task state
     */
    static JSONObject getConnectorStatus(String name) {
        JSONObject result = new JSONObject();
        if (!isValidConnectorName(name)) {
            result.put("connectorState", "UNKNOWN");
            result.put("taskState", "UNKNOWN");
            return result;
        }

        try {
            org.daemoxcp.web.system.KafkaConnect.Reply statusReply = org.daemoxcp.web.system.KafkaConnect.get(org.daemoxcp.web.system.KafkaConnect.connectorPath(name, "/status"));
            if (statusReply.ok()) {
                JSONObject status = statusReply.json();
                JSONObject connector = status.optJSONObject("connector");
                if (connector != null) {
                    result.put("connectorState", connector.optString("state", "UNKNOWN"));
                }
                JSONArray tasks = status.optJSONArray("tasks");
                if (tasks != null && tasks.length() > 0) {
                    JSONObject task = tasks.getJSONObject(0);
                    result.put("taskState", task.optString("state", "UNKNOWN"));
                    result.put("trace", task.optString("trace", ""));
                }
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error getting connector status: " + name, e);
        }

        if (!result.has("connectorState")) result.put("connectorState", "UNKNOWN");
        if (!result.has("taskState")) result.put("taskState", "UNKNOWN");
        return result;
    }

    /**
     * Deletes a connector and, when asked, the topics that are its alone, with its offsets. Which topics is decided
     * before it is deleted (06/12/2026), from what every connector says of the topics ({@link ConnectorTopics}): its
     * prefix (its DDL topic, its tables' topics) and its schema history, never a topic another connector carries the
     * prefix of (a longer prefix under its own too: "shop.eu" under "shop"), reads, or keeps its history in. When the
     * panel cannot tell, nothing is deleted, the connector neither, and the reason is said. Until then a Connect that did
     * not answer the list, or another connector's configuration that did not come, let topics another connector shares
     * go, a longer prefix's topics went with the shorter one's connector, and a topic Kafka did not delete was not said.
     *
     * @return success (the connector deleted) with topicsDeleted, topicsNotDeleted, topicsNotListed (Kafka did not list
     *         them after the deletion) and offsetsDeleted; or success false with its error and its status
     */
    static JSONObject deleteConnectorWithTopics(String name, boolean deleteTopics) {
        JSONObject result = new JSONObject();
        if (!isValidConnectorName(name)) return result.put("success", false).put("status", 400).put("error", I18n.tr("server.kafka.badConnector"));
        java.util.function.Predicate<String> itsAlone = null;
        if (deleteTopics) {
            ConnectorTopics.Read read = ConnectorTopics.read();
            if (read.feeds() == null)
                return result.put("success", false).put("status", read.status()).put("error", I18n.tr("server.kafka.job.topicsNotJudged", Map.of("why", read.refusal())));
            ConnectorTopics.Feeds own = null;
            java.util.List<ConnectorTopics.Feeds> others = new java.util.ArrayList<>();
            for (ConnectorTopics.Feeds f : read.feeds()) {
                if (f.name().equals(name)) own = f;
                else others.add(f);
            }
            if (own == null) return result.put("success", false).put("status", 404).put("error", I18n.tr("server.kafka.conn.notFound", Map.of("name", name)));
            ConnectorTopics.Feeds mine = own;
            itsAlone = topic -> itsAlone(mine, others, topic);
        }

        // With its topics, its offsets too (Connect's connect-offsets topic): stopped first, then the offsets.
        boolean offsetsDeleted = deleteTopics && org.daemoxcp.web.system.KafkaConnect.dropOffsets(name);
        if (deleteTopics && !offsetsDeleted) LOGGER.info("[Kafka] the offsets of " + name + " were not removed: Connect did not do it");

        if (!deleteConnector(name)) return result.put("success", false).put("status", 500).put("error", I18n.tr("server.kafka.deleteError"));

        // Wait for connector to be fully removed
        try { Thread.sleep(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }

        // Its topics: the command line without a shell (stage 4b), each name checked where it becomes an argument.
        JSONArray deletedTopics = new JSONArray(), notDeleted = new JSONArray();
        if (itsAlone != null) {
            java.util.List<String> names = KafkaTopics.names();
            if (names == null) result.put("topicsNotListed", true);
            else for (String topic : names) {
                if (!itsAlone.test(topic)) continue;
                if (KafkaTopics.deleteOne(topic)) {
                    deletedTopics.put(topic);
                    LOGGER.info("Deleted topic: " + topic);
                } else {
                    notDeleted.put(topic);
                }
            }
        }
        return result.put("success", true).put("topicsDeleted", deletedTopics).put("topicsNotDeleted", notDeleted).put("offsetsDeleted", offsetsDeleted);
    }

    /**
     * Whether a topic is a connector's alone: under its prefix, its schema history or its heartbeats' topic, and no other
     * connector carries its prefix on it, reads it, keeps its history in it, or has the same prefix. Pure.
     */
    static boolean itsAlone(ConnectorTopics.Feeds own, java.util.List<ConnectorTopics.Feeds> others, String topic) {
        for (ConnectorTopics.Feeds o : others)
            if (o.carries(topic) || o.reads(topic) || topic.equals(o.history()) || topic.equals(heartbeats(o))) return false;
        return own.carries(topic) || !own.history().isEmpty() && topic.equals(own.history()) || topic.equals(heartbeats(own));
    }

    /** The topic of a connector's heartbeats, null when it has no prefix. */
    private static String heartbeats(ConnectorTopics.Feeds f) {
        return f.prefix().isEmpty() ? null : org.daemoxcp.web.system.ConnectorHeartbeat.TOPIC_PREFIX + f.prefix();
    }
}
