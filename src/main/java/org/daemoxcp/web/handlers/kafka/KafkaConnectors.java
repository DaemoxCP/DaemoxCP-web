package org.daemoxcp.web.handlers.kafka;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.logging.Level;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Kafka Connect's connectors: listed with their state, paused, resumed, restarted, deleted (the failed ones at
 * once), their description; and the MySQL databases, users and host a new connector reads.
 *
 * <p>Actions of {@link KafkaApi}, answered from its table (CLASS-SPLIT.md, stage 3).
 */
final class KafkaConnectors {

    private KafkaConnectors() {}

    /** The action "list_connectors_with_status": every connector, its state and its task's; Connect down 503, mute 500. */
    static JSONObject actionListConnectorsWithStatus(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        if (!connectRunning.getAsBoolean()) return KafkaApi.refuse(response, 503, I18n.tr("server.kafka.connectNotRunning"));
        JSONArray connectors = listConnectorsWithStatus();
        if (connectors == null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.conn.listFailed"));
        return response.put("success", true).put("connectors", connectors);
    }

    // "create_connector" is gone (26/11/2026): no page used it (the Kafka page creates connectors through
    // the stream, createConnector), and it waited for the snapshot with no limit while holding the lock
    // every page and API waits on. It read the offsets without their keys, so it never saw the end: one
    // call stopped the whole panel for good (measured on the VM). "list_connectors" (the list without the task's
    // state) and "get_mysql_databases" went on 06/12/2026: no page asked for them (PAGES-SHAPE.md section 7).

    /** The action "pause_connector" {name}. */
    static JSONObject actionPauseConnector(KafkaCall call) throws Exception {
        return pauseOrResume(call, "/pause", "KAFKA_CONNECTOR_PAUSED", "server.kafka.conn.pauseFailed");
    }

    /** The action "resume_connector" {name}. */
    static JSONObject actionResumeConnector(KafkaCall call) throws Exception {
        return pauseOrResume(call, "/resume", "KAFKA_CONNECTOR_RESUMED", "server.kafka.conn.resumeFailed");
    }

    private static JSONObject pauseOrResume(KafkaCall call, String path, String line, String failed) {
        JSONObject response = call.response();
        String name = existing(call.request(), response);
        if (name == null) return response;
        if (!org.daemoxcp.web.system.KafkaConnect.put(org.daemoxcp.web.system.KafkaConnect.connectorPath(name, path)).ok())
            return KafkaApi.refuse(response, 500, I18n.tr(failed));
        KafkaApi.audit(call, line, "connector=" + name);
        return response.put("success", true);
    }

    /**
     * The request's connector, if Connect has it: its name; otherwise the refusal written in {@code response} (400 a
     * name that is not one, 503 Connect down, 404 none of that name) and null.
     */
    static String existing(JSONObject request, JSONObject response) {
        if (!(request.opt("name") instanceof String name) || !KafkaApi.isValidConnectorName(name)) {
            KafkaApi.refuse(response, 400, I18n.tr("server.kafka.badConnector"));
            return null;
        }
        if (!connectRunning.getAsBoolean()) {
            KafkaApi.refuse(response, 503, I18n.tr("server.kafka.connectNotRunning"));
            return null;
        }
        java.util.List<String> all = org.daemoxcp.web.system.KafkaConnect.connectors();
        if (all == null) {
            KafkaApi.refuse(response, 500, I18n.tr("server.kafka.conn.listFailed"));
            return null;
        }
        if (!all.contains(name)) {
            KafkaApi.refuse(response, 404, I18n.tr("server.kafka.conn.notFound", Map.of("name", name)));
            return null;
        }
        return name;
    }

    /** Whether Kafka Connect answers on its port; the tests replace it. */
    static volatile java.util.function.BooleanSupplier connectRunning = () -> KafkaApi.checkServiceStatus("connect");

    /**
     * The action "delete_connector" {name, deleteTopics}: with its topics in a job of its own (its line when it starts),
     * without them at once (its line when done).
     */
    static JSONObject actionDeleteConnector(KafkaCall call) throws Exception {
        JSONObject request = call.request();
        JSONObject response = call.response();
        Object withTopics = request.opt("deleteTopics");
        if (withTopics != null && !(withTopics instanceof Boolean)) return KafkaApi.refuse(response, 400, I18n.tr("server.common.badData"));
        String connName = existing(request, response);
        if (connName == null) return response;
        if (Boolean.TRUE.equals(withTopics)) {
            String jobId = KafkaJobs.newId("kafka-delete");
            KafkaJob job = new KafkaJob(jobId, "delete_connector", connName);
            KafkaJobRegistry.kafkaJobs.put(jobId, job);
            String[] turn = call.turn();
            org.daemoxcp.web.system.KafkaOperation.start(turn[0], "kafka-delete", () -> runDeleteConnectorJob(job, connName, true));
            turn[0] = null;
            KafkaApi.audit(call, "KAFKA_CONNECTOR_DELETION_STARTED", "connector=" + connName + " topics=true job=" + jobId);
            return response.put("success", true).put("jobId", jobId).put("async", true).put("message", I18n.tr("server.kafka.bgStarted"));
        }
        JSONObject deleted = KafkaApi.deleteConnectorWithTopics(connName, false);
        if (!deleted.optBoolean("success"))
            return KafkaApi.refuse(response, deleted.optInt("status", 500), deleted.optString("error", I18n.tr("server.kafka.deleteError")));
        KafkaApi.audit(call, "KAFKA_CONNECTOR_DELETED", "connector=" + connName + " topics=false");
        return response.put("success", true);
    }

    /** The action "connector_status" {name}: its state, its task's and the task's trace. */
    static JSONObject actionConnectorStatus(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        String name = existing(call.request(), response);
        if (name == null) return response;
        JSONObject statusResult = KafkaApi.getConnectorStatus(name);
        return response.put("success", true)
                .put("connectorState", statusResult.optString("connectorState", "UNKNOWN"))
                .put("taskState", statusResult.optString("taskState", "UNKNOWN"))
                .put("trace", statusResult.optString("trace", ""));
    }

    /** The action "restart_connector" {name}: its task restarted; still FAILED three seconds later said (500). */
    static JSONObject actionRestartConnector(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        String name = existing(call.request(), response);
        if (name == null) return response;
        if (!org.daemoxcp.web.system.KafkaConnect.post(org.daemoxcp.web.system.KafkaConnect.connectorPath(name, "/tasks/0/restart"), "").ok())
            return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.task.restartError"));
        KafkaApi.audit(call, "KAFKA_CONNECTOR_RESTARTED", "connector=" + name);
        Thread.sleep(3000);
        if ("FAILED".equals(KafkaApi.getConnectorStatus(name).optString("taskState", "UNKNOWN")))
            return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.task.stillFailed"));
        return response.put("success", true);
    }

    /** Between two tries at starting the connector again after its offsets went; a test shortens it. */
    static volatile long copyPauseMillis = 2000;

    /**
     * The action "copy_connector_again" {name} (22/12/2026): a connector that MySQL has left behind (the binary log it
     * had got to is deleted) starts again as at its creation, with a new copy of its tables. Its offsets go (Connect's
     * own API: stopped, then deleted), then it is started. Until now only its deletion and a new creation did it, and
     * its topics' readers lost their place. Refused (409) for a connector that can still go on from where it is: its
     * readers would get every row again for nothing. One left stopped halfway starts its new copy with the page's "Start".
     */
    static JSONObject actionCopyConnectorAgain(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        String name = existing(call.request(), response);
        if (name == null) return response;
        if (!"binlog".equals(org.daemoxcp.web.system.ConnectorRecovery.reason(org.daemoxcp.web.system.KafkaConnect.status(name))))
            return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.conn.copyNotNeeded"));
        boolean forgotten = org.daemoxcp.web.system.KafkaConnect.dropOffsets(name);
        boolean started = false;
        for (int i = 0; i < 5 && !started; i++) {
            if (i > 0) Thread.sleep(copyPauseMillis);
            started = org.daemoxcp.web.system.KafkaConnect.put(org.daemoxcp.web.system.KafkaConnect.connectorPath(name, "/resume")).ok();
        }
        if (!forgotten) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.conn.copyNotReady"));
        if (!started) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.conn.copyNotStarted"));
        KafkaApi.audit(call, "KAFKA_CONNECTOR_COPIED_AGAIN", "connector=" + name);
        return response.put("success", true);
    }

    /** The action "cleanup_failed_connectors": a job that deletes every connector whose task FAILED; its line at the start. */
    static JSONObject actionCleanupFailedConnectors(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        String[] turn = call.turn();
        String cleanupJobId = KafkaJobs.newId("kafka-cleanup");
        KafkaJob cleanupJob = new KafkaJob(cleanupJobId, "cleanup_failed", I18n.tr("server.kafka.job.cleanupFailed"));
        KafkaJobRegistry.kafkaJobs.put(cleanupJobId, cleanupJob);
        org.daemoxcp.web.system.KafkaOperation.start(turn[0], "kafka-cleanup", () -> runCleanupFailedJob(cleanupJob));
        turn[0] = null;
        KafkaApi.audit(call, "KAFKA_FAILED_CLEANUP_STARTED", "job=" + cleanupJobId);
        return response.put("success", true).put("jobId", cleanupJobId).put("async", true).put("message", I18n.tr("server.kafka.cleanupStarted"));
    }

    /** The action "get_mysql_users": the panel's MySQL users, and whether MySQL asks each for TLS. */
    static JSONObject actionGetMysqlUsers(KafkaCall call) throws Exception {
        return call.response().put("success", true).put("users", getMysqlUsers());
    }

    /** The action "get_mysql_host": MySQL's address for a new connector; none configured 404. */
    static JSONObject actionGetMysqlHost(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        // The panel's configuration is root's: in the work part asked to it (WorkOps "kafka_mysql_host").
        String host = mysqlHost();
        if (host == null) return KafkaApi.refuse(response, 404, I18n.tr("server.kafka.noMysqlHost"));
        return response.put("success", true).put("host", host);
    }

    /** MySQL's address for a new connector: the public host of the MySQL page, or the panel's address; null: none. */
    public static String mysqlHost() throws Exception {
        if (org.daemoxcp.web.util.Shell.inWorkPart())
            return org.daemoxcp.web.system.WorkOps.call("kafka_mysql_host", null).optString("host", null);
        return org.daemoxcp.web.system.WorkOps.mysqlHostOfConfig();
    }

    /** The action "update_connector_description" {name, description}: the panel's row of that connector. */
    static JSONObject actionUpdateConnectorDescription(KafkaCall call) throws Exception {
        JSONObject request = call.request();
        JSONObject response = call.response();
        if (!(request.opt("name") instanceof String name) || !KafkaApi.isValidConnectorName(name))
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.badConnector"));
        // The rule of every description (KafkaApi.validDescription): anything else is refused, not silently removed.
        if (!(request.opt("description") instanceof String description) || !KafkaApi.validDescription(description))
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.badDescription"));
        if (!Main.dbManager.updateKafkaConnectorDescription(name, description))
            return KafkaApi.refuse(response, 404, I18n.tr("server.kafka.conn.notFound", Map.of("name", name)));
        KafkaApi.audit(call, "KAFKA_CONNECTOR_DESCRIPTION_CHANGED", "connector=" + name);
        return response.put("success", true);
    }

    /**
     * Every connector with its state and its first task's, and the panel's row of it (description, prefix, database);
     * null when Connect does not say which connectors it has. A state Connect does not give is "UNKNOWN". Until
     * 06/12/2026 a Connect that did not answer was a list without connectors.
     */
    private static JSONArray listConnectorsWithStatus() {
        java.util.List<String> names = org.daemoxcp.web.system.KafkaConnect.connectors();
        if (names == null) return null;
        java.util.Map<String, org.json.JSONObject> meta = KafkaApi.loadConnectorMeta();
        JSONArray connectors = new JSONArray();
        for (String name : names) {
            JSONObject connector = new JSONObject().put("name", name).put("connectorState", "UNKNOWN").put("taskState", "UNKNOWN");
            org.daemoxcp.web.system.KafkaConnect.Reply statusReply = org.daemoxcp.web.system.KafkaConnect.get(
                    org.daemoxcp.web.system.KafkaConnect.connectorPath(name, "/status"));
            if (statusReply.ok()) {
                JSONObject status = statusReply.json();
                JSONObject connectorStatus = status.optJSONObject("connector");
                if (connectorStatus != null) connector.put("connectorState", connectorStatus.optString("state", "UNKNOWN"));
                JSONArray tasks = status.optJSONArray("tasks");
                if (tasks != null && tasks.optJSONObject(0) != null) connector.put("taskState", tasks.getJSONObject(0).optString("state", "UNKNOWN"));
                // Why it failed, for the page's words: never the trace, which can carry a row's data.
                String failure = org.daemoxcp.web.system.ConnectorRecovery.reason(status);
                if (!failure.isEmpty()) connector.put("failure", failure);
            }
            org.json.JSONObject m = meta.get(name);
            if (m != null) {
                connector.put("description", m.optString("description", ""));
                connector.put("topicPrefix", m.optString("topicPrefix", ""));
                connector.put("databaseName", m.optString("databaseName", ""));
                connector.put("mysqlDescription", m.optString("mysqlDescription", ""));
            }
            connectors.put(connector);
        }
        return connectors;
    }

    // ============ BACKGROUND JOB RUNNERS ============

    /**
     * The deletion of a connector with its topics, in a job: the same deletion as the page's quick one
     * ({@link KafkaApi#deleteConnectorWithTopics}), its topics the ones that are its alone, its offsets with them. A topic
     * Kafka did not delete, or topics Kafka did not list, end the job in error, said.
     */
    private static void runDeleteConnectorJob(KafkaJob job, String connectorName, boolean deleteTopics) {
        // The job's end set last, after its last line: a page that stops asking when it ends has read every line.
        String end = "error";
        try {
            job.status = "running";
            job.appendLog(I18n.tr("server.kafka.job.delTitle"));
            job.appendLog(I18n.tr("server.kafka.job.connector", Map.of("name", connectorName)));
            job.setProgress(1, 2);
            job.appendLog(I18n.tr("server.kafka.job.del1"));
            JSONObject r = KafkaApi.deleteConnectorWithTopics(connectorName, deleteTopics);
            if (!r.optBoolean("success")) {
                job.errorMessage = r.optString("error", I18n.tr("server.kafka.deleteError"));
                job.appendLog(I18n.tr("server.kafka.job.errorPrefix", Map.of("error", job.errorMessage)));
                return;
            }
            job.appendLog(I18n.tr("server.kafka.job.deleted"));
            String notDone = topicsSaid(job, r);
            job.setProgress(2, 2);
            job.result.put("topicsDeleted", r.getJSONArray("topicsDeleted")).put("topicsNotDeleted", r.getJSONArray("topicsNotDeleted"))
                    .put("offsetsDeleted", r.optBoolean("offsetsDeleted"));
            job.appendLog("");
            if (notDone != null) {
                job.errorMessage = notDone;
            } else {
                job.appendLog(I18n.tr("server.kafka.job.done"));
                end = "completed";
            }
            // The panel's row went with the connector (KafkaConnect.deleteWithItsUser).
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "Error in delete connector job", e);
            job.failed(e);
        } finally {
            job.endTime = System.currentTimeMillis();
            job.appendLog(I18n.tr("server.kafka.job.time", Map.of("s", (job.endTime - job.startTime) / 1000)));
            job.status = end;
        }
    }

    /**
     * A deletion's topics and offsets in the job's log: each topic deleted, each one Kafka did not delete; the sentence
     * that ends the job in error when one was not deleted or Kafka did not list them, null when all went.
     */
    private static String topicsSaid(KafkaJob job, JSONObject r) {
        job.appendLog(r.optBoolean("offsetsDeleted") ? I18n.tr("server.kafka.job.offsetsDeleted") : I18n.tr("server.kafka.job.offsetsKept"));
        JSONArray deleted = r.getJSONArray("topicsDeleted"), notDeleted = r.getJSONArray("topicsNotDeleted");
        for (int i = 0; i < deleted.length(); i++)
            job.appendLog(I18n.tr("server.kafka.job.deletingTopic", Map.of("topic", deleted.getString(i))) + " " + I18n.tr("server.kafka.job.topicDeleted"));
        for (int i = 0; i < notDeleted.length(); i++)
            job.appendLog(I18n.tr("server.kafka.job.topicNotDeleted", Map.of("topic", notDeleted.getString(i))));
        job.appendLog(I18n.tr("server.kafka.job.topicsDeleted", Map.of("n", deleted.length())));
        String notDone = r.optBoolean("topicsNotListed") ? I18n.tr("server.kafka.job.topicsNotListed")
                : notDeleted.length() > 0 ? I18n.tr("server.kafka.job.topicsNotDeleted", Map.of("n", notDeleted.length())) : null;
        if (notDone != null) job.appendLog(I18n.tr("server.kafka.job.errorPrefix", Map.of("error", notDone)));
        return notDone;
    }

    /**
     * The cleanup of the connectors whose task FAILED, in a job: each one deleted as the page's deletion with its topics
     * deletes it ({@link KafkaApi#deleteConnectorWithTopics}), its topics the ones that are its alone, its offsets with
     * them. Until 06/12/2026 the topics were guessed from the connector's name (PREFIX.PREFIX.*) and deleted even when
     * another connector shared the prefix, the offsets stayed, and Connect not answering ended as "0 found, done". One
     * that cannot be deleted is said and the others go on; the job ends in error when one was not.
     */
    private static void runCleanupFailedJob(KafkaJob job) {
        String end = "error";
        try {
            job.status = "running";
            job.appendLog(I18n.tr("server.kafka.job.cleanTitle"));
            java.util.List<String> all = KafkaMigration.connectorNames();
            if (all == null) {
                job.errorMessage = I18n.tr("server.kafka.connect.noAnswer8083");
                job.appendLog(I18n.tr("server.kafka.job.errorPrefix", Map.of("error", job.errorMessage)));
                return;
            }
            job.appendLog(I18n.tr("server.kafka.job.found", Map.of("n", all.size())));
            int deleted = 0, notDone = 0;
            JSONArray deletedTopics = new JSONArray(), deletedConnectors = new JSONArray();
            for (int i = 0; i < all.size(); i++) {
                String name = all.get(i);
                job.setProgress(i + 1, all.size());
                job.appendLog(I18n.tr("server.kafka.job.checking", Map.of("i", i + 1, "total", all.size(), "name", KafkaApi.isValidConnectorName(name) ? name : "?")));
                String taskState = KafkaApi.getConnectorStatus(name).optString("taskState", "UNKNOWN");
                if (!"FAILED".equals(taskState)) {
                    job.appendLog("  → " + taskState + " - OK");
                    continue;
                }
                // One that only lost its connection starts again by itself (ConnectorRecovery): never deleted with its topics.
                if ("connection".equals(org.daemoxcp.web.system.ConnectorRecovery.reason(org.daemoxcp.web.system.KafkaConnect.status(name)))) {
                    job.appendLog(I18n.tr("server.kafka.job.failedKept"));
                    continue;
                }
                job.appendLog(I18n.tr("server.kafka.job.failedDeleting"));
                JSONObject r = KafkaApi.deleteConnectorWithTopics(name, true);
                if (!r.optBoolean("success")) {
                    notDone++;
                    job.appendLog(I18n.tr("server.kafka.job.connectorDeleteFailed") + ": " + r.optString("error", I18n.tr("server.kafka.deleteError")));
                    continue;
                }
                deleted++;
                deletedConnectors.put(name);
                job.appendLog(I18n.tr("server.kafka.job.connectorDeleted"));
                if (topicsSaid(job, r) != null) notDone++;
                for (Object t : r.getJSONArray("topicsDeleted")) deletedTopics.put(t);
            }
            job.result.put("deleted", deleted).put("deletedConnectors", deletedConnectors).put("topicsDeleted", deletedTopics);
            job.appendLog("");
            job.appendLog(I18n.tr("server.kafka.job.cleanDone"));
            job.appendLog(I18n.tr("server.kafka.job.connectorsDeleted", Map.of("n", deleted)));
            job.appendLog(I18n.tr("server.kafka.job.topicsDeleted", Map.of("n", deletedTopics.length())));
            if (notDone > 0) {
                job.errorMessage = I18n.tr("server.kafka.job.cleanNotAll", Map.of("n", notDone));
                job.appendLog(I18n.tr("server.kafka.job.errorPrefix", Map.of("error", job.errorMessage)));
            } else {
                end = "completed";
            }
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "Error in cleanup failed job", e);
            job.failed(e);
        } finally {
            job.endTime = System.currentTimeMillis();
            job.appendLog(I18n.tr("server.kafka.job.time", Map.of("s", (job.endTime - job.startTime) / 1000)));
            job.status = end;
        }
    }

    private static JSONArray getMysqlUsers() {
        JSONArray users = new JSONArray();
        try {
            // Get MySQL root password from config (needed to query SSL requirements)
            String rootPassword = "";
            // The secrets file alone (the work part has no config table: ROOT-REDUCTION.md).
            rootPassword = org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword();

            // Get SSL requirements from MySQL for all users
            java.util.Map<String, String> sslTypes = new java.util.HashMap<>();
            if (!rootPassword.isEmpty()) {
                // Via JDBC: the root password does not go on the command line.
                try (Connection c = Main.dbManager.newMysqlRootConnection(rootPassword);
                     Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT User, ssl_type FROM mysql.user")) {
                    while (rs.next()) {
                        String username = String.valueOf(rs.getString(1)).trim();
                        String sslType = rs.getString(2) == null ? "" : rs.getString(2).trim();
                        // SSL type: empty = no SSL, ANY/X509 = SSL required
                        sslTypes.put(username, sslType.isEmpty() ? "disabled" : "required");
                    }
                } catch (SQLException e) {
                    KafkaApi.LOGGER.log(Level.WARNING, "MySQL SSL requirements not read: " + e.getMessage());
                }
            }

            // Get users from SQLite (users created via panel have passwords stored)
            // Here or from the work part (ROOT-REDUCTION.md stage 2).
            for (JSONObject r : Main.dbManager.mysqlUserRows()) {
                JSONObject user = new JSONObject();
                String username = r.optString("username", "");
                user.put("username", username);
                // The password does not go to the browser: the connector receives it from the server
                // (see createConnector)
                user.put("database", r.optString("database_name", ""));
                user.put("description", r.optString("description", ""));
                user.put("host", "localhost");
                // Get SSL requirement from MySQL
                user.put("ssl_type", sslTypes.getOrDefault(username, "required"));
                users.put(user);
            }

        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "Error getting MySQL users", e);
        }
        return users;
    }
}
