package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * Kafka Connect's REST API on 127.0.0.1:8083, from Java (26/11/2026).
 *
 * <p>Until today the panel called it with {@code curl} inside {@code sh -c}, building the command from the connector
 * names Connect returns: a connector created with a name such as {@code x;touch${IFS}/tmp/p;} by any process of the
 * machine (Connect answers everyone on the loopback) ran that command as root the next time an administrator opened the
 * Kafka page. And {@code curl -s} ends with 0 on a 404 or a 409: deleting a connector that was already gone, or
 * restarting one during a rebalance, said "done".
 *
 * <p>Here: no shell; every name that goes into a path is checked ({@link #validName}) and encoded; every call has a
 * time limit; the answer carries its HTTP status, and {@link Reply#ok} is true only for a 2xx.
 */
public final class KafkaConnect {

    private static final Logger LOGGER = Logger.getLogger(KafkaConnect.class.getName());

    /** Where Connect answers: the loopback only (KafkaScript writes rest.port and listeners so). */
    public static String base = "http://127.0.0.1:8083";

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private KafkaConnect() {}

    /** An answer of Connect: the HTTP status (-1 when it did not answer) and the body. */
    public record Reply(int status, String body) {
        public boolean ok() { return status >= 200 && status < 300; }
        public boolean answered() { return status > 0; }
        /** The body as JSON, or an empty object when it is not one. */
        public JSONObject json() {
            try { return new JSONObject(body); } catch (Exception e) { return new JSONObject(); }
        }
    }

    /** A connector name the panel accepts: letters, digits, dot, underscore and hyphen, 1 to 120 characters. */
    public static boolean validName(String n) {
        return n != null && n.matches("[A-Za-z0-9._-]{1,120}");
    }

    /** The path of one connector, its name checked and encoded; null when the name is not one the panel accepts. */
    public static String connectorPath(String name, String rest) {
        if (!validName(name)) return null;
        return "/connectors/" + URLEncoder.encode(name, StandardCharsets.UTF_8) + (rest == null ? "" : rest);
    }

    public static Reply get(String path) { return call("GET", path, null, Duration.ofSeconds(10)); }
    public static Reply put(String path) { return call("PUT", path, "", Duration.ofSeconds(15)); }
    public static Reply putJson(String path, String json) { return call("PUT", path, json == null ? "" : json, Duration.ofSeconds(30)); }
    public static Reply post(String path, String json) { return call("POST", path, json == null ? "" : json, Duration.ofSeconds(30)); }
    public static Reply delete(String path) { return call("DELETE", path, null, Duration.ofSeconds(15)); }

    /** One call, with the panel's password (KafkaAuth). Never throws: a Connect that does not answer is a Reply with status -1. */
    public static Reply call(String method, String path, String json, Duration timeout) {
        return call(method, path, json, timeout, true);
    }

    /** One call without the password: what any program of the machine would get (KafkaAuth checks it is refused). */
    public static Reply callWithout(String method, String path) {
        return call(method, path, null, Duration.ofSeconds(10), false);
    }

    private static Reply call(String method, String path, String json, Duration timeout, boolean authorization) {
        if (path == null) return new Reply(-1, "");
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout)
                    .header("Accept", "application/json");
            // Only the panel has the REST API's password (KafkaAuth); before it is on, Connect ignores the header.
            if (authorization) b.header("Authorization", KafkaAuth.restAuthorization());
            HttpRequest.BodyPublisher body = json == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8);
            if (json != null) b.header("Content-Type", "application/json");
            HttpResponse<String> r = CLIENT.send(b.method(method, body).build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Reply(r.statusCode(), r.body() == null ? "" : r.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Reply(-1, "");
        } catch (Exception e) {
            return new Reply(-1, "");
        }
    }

    /**
     * The connectors' health for the periodic report (26/11/2026): whether Connect answers, and how many connectors
     * run, are paused, failed (the connector or one of its tasks), with the names of the failed ones.
     */
    public static JSONObject health() {
        List<String> names = connectors();
        JSONObject h = new JSONObject().put("answered", names != null);
        if (names == null) return h;
        int running = 0, paused = 0, other = 0;
        JSONArray failed = new JSONArray();
        for (String n : names) {
            String state = stateOf(get(connectorPath(n, "/status")).json());
            switch (state) {
                case "RUNNING" -> running++;
                case "PAUSED", "STOPPED" -> paused++;
                case "FAILED" -> failed.put(n);
                default -> other++;
            }
        }
        return h.put("total", names.size()).put("running", running).put("paused", paused).put("failed", failed).put("other", other);
    }

    /** A connector's state from its /status: FAILED when the connector or any of its tasks failed. Pure. */
    static String stateOf(JSONObject status) {
        JSONObject c = status == null ? null : status.optJSONObject("connector");
        String state = c == null ? "UNKNOWN" : c.optString("state", "UNKNOWN");
        JSONArray tasks = status == null ? null : status.optJSONArray("tasks");
        if (tasks != null) for (int i = 0; i < tasks.length(); i++)
            if ("FAILED".equals(tasks.optJSONObject(i) == null ? "" : tasks.getJSONObject(i).optString("state"))) return "FAILED";
        return state;
    }

    /**
     * A connector's offsets taken away before it is deleted with its topics (26/11/2026). Connect keeps where every
     * connector got to in its connect-offsets topic, and deleting the connector leaves that there for ever: the panel
     * reads the whole topic at every look at a snapshot. Connect's offsets API (Kafka 3.6 and later) does it: the
     * connector stopped (PUT .../stop, then STOPPED), then DELETE .../offsets. True when Connect says they are gone;
     * false says nothing was removed (an older Connect, or one that did not answer), and the deletion goes on anyway.
     */
    public static boolean dropOffsets(String name) {
        String stop = connectorPath(name, "/stop");
        if (stop == null || !put(stop).ok()) return false;
        for (int i = 0; i < 30; i++) {
            JSONObject state = get(connectorPath(name, "/status")).json().optJSONObject("connector");
            if (state != null && "STOPPED".equals(state.optString("state")))
                return call("DELETE", connectorPath(name, "/offsets"), null, Duration.ofSeconds(60)).ok();
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /**
     * Connect's own check of a connector's configuration, before creating it (26/11/2026). Measured with Kafka 4.3.1 and
     * Debezium 3.6.1: when a configuration has an error, POST /connectors does not say which. It answers 500 with a
     * NullPointerException: the validation also returns a field without a value (internal.legacy.snapshot.max.threads)
     * and Connect trips on it while collecting the errors. PUT .../config/validate answers with each field's errors.
     * Empty: nothing to say, or Connect could not tell; the creation goes on, and Connect has the last word.
     */
    public static List<String> validate(String connectorClass, JSONObject config) {
        if (connectorClass == null || !connectorClass.matches("[A-Za-z0-9_.]{1,200}") || config == null) return List.of();
        Reply r = call("PUT", "/connector-plugins/" + connectorClass + "/config/validate", config.toString(), Duration.ofMinutes(2));
        if (!r.ok()) return List.of();
        try {
            return validationErrors(new JSONObject(r.body()));
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * "field: message" for each error in Connect's answer to a validation. A field without a value is Connect's own
     * (it is not in what the panel sent), not something the administrator can change: left out. Pure.
     */
    public static List<String> validationErrors(JSONObject answer) {
        List<String> out = new ArrayList<>();
        if (answer == null || answer.optInt("error_count", 0) <= 0) return out;
        JSONArray configs = answer.optJSONArray("configs");
        if (configs == null) return out;
        for (int i = 0; i < configs.length(); i++) {
            JSONObject c = configs.optJSONObject(i);
            JSONObject value = c == null ? null : c.optJSONObject("value");
            JSONArray errors = value == null ? null : value.optJSONArray("errors");
            if (errors == null) continue;
            String field = value.optString("name", "");
            for (int j = 0; j < errors.length(); j++) {
                String e = errors.optString(j, "").strip();
                if (!e.isEmpty()) out.add(field.isEmpty() ? e : field + ": " + e);
            }
        }
        return out;
    }

    /**
     * The connectors Connect knows, the names the panel accepts only (a name it does not accept is said in the log and
     * left out: nothing is done with it); null when Connect does not answer.
     */
    public static List<String> connectors() {
        Reply r = get("/connectors");
        if (!r.ok()) return null;
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(r.body().trim());
            for (int i = 0; i < a.length(); i++) {
                String n = a.optString(i, "");
                if (validName(n)) out.add(n);
                else LOGGER.warning("[KafkaConnect] a connector with a name the panel does not accept is left alone (" + n.length() + " characters)");
            }
        } catch (Exception e) {
            return null;
        }
        return out;
    }

    /** A connector's configuration, or an empty object. */
    public static JSONObject config(String name) {
        Reply r = get(connectorPath(name, "/config"));
        return r.ok() ? r.json() : new JSONObject();
    }

    /** A connector's status, or an empty object. */
    public static JSONObject status(String name) {
        Reply r = get(connectorPath(name, "/status"));
        return r.ok() ? r.json() : new JSONObject();
    }

    /** True when Connect answers at its root: it is up and has joined its group. */
    public static boolean up() {
        return get("/").ok();
    }

    /**
     * Deletes a connector and, once Connect has deleted it, the MySQL user of its own it logged in with
     * ({@link DebeziumUser}). A site's user, root or a remote MySQL's user is never touched.
     */
    public static boolean deleteWithItsUser(String name) {
        String path = connectorPath(name, null);
        if (path == null) return false;
        String user = config(name).optString("database.user", "");
        boolean ok = delete(path).ok();
        if (ok && DebeziumUser.isOwn(user)) DebeziumUser.drop(user);
        // Its MySQL password's file goes too (KafkaAuth).
        if (ok) KafkaAuth.removeConnectorSecret(name);
        // And the panel's row of it (its database, prefix, description), whoever deletes it: until 30/11/2026 only the
        // deletion with its topics removed the row, and the quick deletion, the failed ones' cleanup, the full reset and
        // the uninstall left it behind (in the work part's database since stage 4a: through it, from root).
        if (ok && org.daemoxcp.web.Main.dbManager != null) {
            try {
                org.daemoxcp.web.Main.dbManager.deleteKafkaConnector(name);
            } catch (RuntimeException e) {
                LOGGER.warning("[KafkaConnect] the panel's row of " + name + " not removed: " + e.getClass().getSimpleName());
            }
        }
        return ok;
    }

    /**
     * After a creation that did not succeed: the MySQL user made for it and the file with its password (a remote MySQL's
     * too: the user is then empty) go, unless Connect has the connector after all
     * (an answer that came too late): then it goes when that connector is deleted. When Connect does not answer the user
     * stays, and {@link DebeziumUser#dropUnused} takes it away at a later start.
     */
    public static void dropUserIfNoConnector(String name, String user) {
        boolean own = DebeziumUser.isOwn(user);
        // The work part cannot look into Kafka's authentication folder: root removes the file if it is there.
        if (!own && !org.daemoxcp.web.util.Shell.inWorkPart() && !Files.exists(KafkaAuth.secretFile(name))) return;
        Reply r = get(connectorPath(name, null));
        if (r.status() == 404) {
            if (own) DebeziumUser.drop(user);
            KafkaAuth.removeConnectorSecret(name);
        } else if (!r.ok()) LOGGER.warning("[KafkaConnect] Connect did not answer: what " + name + " left (its user, its password's file) is kept until a later start");
    }

    /**
     * The last line of a dump of connect-offsets (key TAB value) whose key names {@code connector} in quotes, or "":
     * never another connector whose name starts the same. Pure.
     */
    public static String lastRecordNaming(String output, String connector) {
        String found = "", quoted = "\"" + connector + "\"";
        if (output == null) return found;
        for (String line : output.split("\n")) if (line.contains(quoted)) found = line;
        return found;
    }

    /** The configuration with the secrets replaced, for a log line: never a password in the panel's log. */
    public static String redacted(String json) {
        if (json == null) return "";
        return json.replaceAll("(\"[A-Za-z0-9_.]*(password|secret|keystore\\.password|truststore\\.password)[A-Za-z0-9_.]*\"\\s*:\\s*)\"[^\"]*\"",
                "$1\"<hidden>\"");
    }

    /**
     * A database.server.id no connector uses yet, between 50000 and 99999 (MySQL's own server_id is 1): two connectors
     * with the same id push each other off the binlog. Before, it was random, or the clock's milliseconds, unchecked.
     */
    public static int freeServerId() {
        java.util.Set<Integer> used = new java.util.HashSet<>();
        List<String> names = connectors();
        if (names != null) for (String n : names) {
            try { used.add(Integer.parseInt(config(n).optString("database.server.id", "0"))); } catch (NumberFormatException ignored) { }
        }
        java.security.SecureRandom r = new java.security.SecureRandom();
        for (int i = 0; i < 1000; i++) {
            int id = 50000 + r.nextInt(50000);
            if (!used.contains(id)) return id;
        }
        for (int id = 50000; id < 100000; id++) if (!used.contains(id)) return id;
        return 50000;
    }

    /**
     * The time zone for database.connectionTimeZone: the server's, where MySQL runs (r13). Until 06/12/2026 a request
     * could ask for another, which no page ever did.
     */
    public static String timeZone() {
        return java.time.ZoneId.systemDefault().getId();
    }
}
