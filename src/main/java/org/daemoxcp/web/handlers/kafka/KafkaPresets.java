package org.daemoxcp.web.handlers.kafka;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The connectors' presets: saved, listed, deleted, exported and imported.
 *
 * <p>Actions of {@link KafkaApi}, answered from its table (CLASS-SPLIT.md, stage 3). In the pages' shape since
 * PAGES-SHAPE.md section 7: until 06/12/2026 only the name, the base name and the description were checked (the name
 * trimmed first), a preset with a host, a port or a table list the connector would refuse was kept, a deletion of a
 * preset that was not there said only "error", a list that could not be read was empty, and nothing went into the audit
 * log. Seven fields the connector never used (the snapshot's mode, three of the producer's sizes, the heartbeat, the
 * poll interval, the DDL) are no longer kept: the creation always used its own values.
 */
final class KafkaPresets {

    private KafkaPresets() {}

    /** The most presets kept: beyond it a new one is refused (409), a change to one already there is not. */
    static final int MAX_PRESETS = 200;

    /** The most presets in one import: a file of more is refused whole. */
    static final int MAX_IMPORT = 200;

    /** A preset's name: words of letters, digits and _ . - with one space between them, at most 64 characters. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]+( [A-Za-z0-9_.-]+)*");

    /** A port as the form writes it: digits, no leading zero (its value checked by the connector's rule). */
    private static final Pattern PORT = Pattern.compile("[1-9][0-9]{0,4}");

    /** A table list: tables (or database.table) of MySQL's names, separated by single commas, no spaces. */
    private static final Pattern TABLES = Pattern.compile("([A-Za-z0-9_$]{1,64}\\.)?[A-Za-z0-9_$]{1,64}(,([A-Za-z0-9_$]{1,64}\\.)?[A-Za-z0-9_$]{1,64})*");

    /** The longest table list: the one the work part accepts of a preset moved to it (WorkTables). */
    static final int MAX_TABLES = org.daemoxcp.web.system.WorkTables.MAX_TABLE_LIST;

    /** The action "save_preset" {presetName, dbHost, dbPort, dbUser, dbName, sslMode, ...}: saved as it is. */
    static JSONObject actionSavePreset(KafkaCall call) throws Exception {
        JSONObject request = call.request();
        JSONObject response = call.response();
        String refused = presetError(request);
        if (refused != null) return KafkaApi.refuse(response, 400, I18n.tr(refused));
        String name = request.getString("presetName");
        List<String> names = Main.dbManager.kafkaPresetNames();
        if (names == null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.preset.loadFailed"));
        boolean exists = names.contains(name);
        if (!exists && names.size() >= MAX_PRESETS)
            return KafkaApi.refuse(response, 409, I18n.tr("server.kafka.preset.full", Map.of("max", MAX_PRESETS)));
        if (!Main.dbManager.saveKafkaPreset(request)) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.preset.saveError"));
        KafkaApi.audit(call, exists ? "KAFKA_PRESET_CHANGED" : "KAFKA_PRESET_SAVED", "preset=" + name);
        return response.put("success", true);
    }

    /** Why a preset cannot be kept (a text's key), or null: its name, then the connector's fields ({@link #connectorError}). */
    static String presetError(JSONObject p) {
        String name = text(p, "presetName", null);
        if (name == null || !validName(name)) return "server.kafka.preset.badName";
        return connectorError(p);
    }

    /** A preset's name: {@link #NAME}, at most 64 characters. */
    static boolean validName(String name) {
        return name.length() <= 64 && NAME.matcher(name).matches();
    }

    /**
     * Why a connector's fields cannot be used (a text's key), or null: the one rule of a preset kept and of a connector
     * created, from the form or from a preset (06/12/2026: until then the creation read its fields with defaults of its
     * own, a port that was not one became 3306 and a table list was trimmed). Every field as the page sends it, refused
     * never cleaned (rule r4): the description; the connector's base name; the host, the port, the user, the database,
     * the topics' prefix and the TLS mode by the connector's own rule (KafkaApi.connectorParamsError), with the base name
     * and the prefix a creation derives when they are empty; the password (none for this machine's MySQL, which a
     * connector reaches with a user of its own); the table lists. Keys this does not name are not read.
     */
    static String connectorError(JSONObject p) {
        String description = text(p, "description", "");
        if (description == null || !KafkaApi.validDescription(description)) return "server.kafka.badDescription";
        String base = text(p, "baseName", "");
        if (base == null || (!base.isEmpty() && !base.matches("[A-Za-z0-9_-]{1,80}"))) return "server.kafka.preset.badBase";
        String host = text(p, "dbHost", null);
        if (host == null) return "server.kafka.param.host";
        String port = text(p, "dbPort", null);
        if (port == null || !PORT.matcher(port).matches()) return "server.kafka.param.port";
        String user = text(p, "dbUser", null);
        if (user == null) return "server.kafka.param.user";
        String database = text(p, "dbName", null);
        if (!org.daemoxcp.web.webserver.SSLWebServer.validMysqlName(database)) return "server.kafka.param.database";
        String prefix = text(p, "topicPrefix", "");
        if (prefix == null) return "server.kafka.param.topicPrefix";
        String ssl = text(p, "sslMode", null);
        if (ssl == null) return "server.kafka.param.sslMode";
        String params = KafkaApi.connectorParamsError(baseName(p), host, Integer.parseInt(port), user, database, topicPrefix(p), ssl);
        if (params != null) return params;
        String password = text(p, "dbPassword", "");
        if (password == null) return "server.kafka.preset.badPassword";
        if (org.daemoxcp.web.system.DebeziumUser.isLocal(host)) {
            if (!password.isEmpty()) return "server.kafka.preset.noPasswordHere";
        } else if (!password.isEmpty() && !org.daemoxcp.web.webserver.SecurityUtils.isValidPassword(password)) {
            return "server.kafka.preset.badPassword";
        }
        for (String list : List.of("tableIncludeList", "tableExcludeList")) {
            String tables = text(p, list, "");
            if (tables == null || (!tables.isEmpty() && (tables.length() > MAX_TABLES || !TABLES.matcher(tables).matches())))
                return "server.kafka.preset.badTables";
        }
        return null;
    }

    /** The connector's base name of fields {@link #connectorError} accepted: "mysql-DATABASE-connector" when empty. */
    static String baseName(JSONObject p) {
        String base = p.optString("baseName", "");
        return base.isEmpty() ? "mysql-" + p.optString("dbName") + "-connector" : base;
    }

    /** The topics' prefix of fields {@link #connectorError} accepted: the database's name when empty. */
    static String topicPrefix(JSONObject p) {
        String prefix = p.optString("topicPrefix", "");
        return prefix.isEmpty() ? p.optString("dbName") : prefix;
    }

    /** A field's text: the value when it is a string, {@code absent} when it is not there, null when it is anything else. */
    private static String text(JSONObject p, String key, String absent) {
        Object v = p.opt(key);
        return v == null ? absent : v instanceof String s ? s : null;
    }

    /** The action "list_presets": every preset, never with its password; one that cannot be read 500. */
    static JSONObject actionListPresets(KafkaCall call) throws Exception {
        return listed(call.response());
    }

    /** The action "export_presets": the list, for a file; the passwords never go out, a remote one is typed again. */
    static JSONObject actionExportPresets(KafkaCall call) throws Exception {
        return listed(call.response());
    }

    private static JSONObject listed(JSONObject response) {
        JSONArray presets = Main.dbManager.listKafkaPresets();
        if (presets == null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.preset.loadFailed"));
        return response.put("success", true).put("presets", presets);
    }

    /** The action "delete_preset" {presetName}: 404 when there is none of that name. */
    static JSONObject actionDeletePreset(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        String name = text(call.request(), "presetName", null);
        if (name == null || name.length() > 64 || !NAME.matcher(name).matches())
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.preset.badName"));
        int deleted = Main.dbManager.deleteKafkaPreset(name);
        if (deleted == 0) return KafkaApi.refuse(response, 404, I18n.tr("server.kafka.preset.notFound", Map.of("name", name)));
        if (deleted < 0) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.preset.deleteFailed"));
        KafkaApi.audit(call, "KAFKA_PRESET_DELETED", "preset=" + name);
        return response.put("success", true);
    }

    /**
     * The action "import_presets" {presets, overwrite}: each preset by the same rule as one saved from the form; one
     * refused is said with its place in the file and why, the others go on. A file with more than MAX_IMPORT presets, an
     * overwrite that is not true or false: refused whole, nothing kept.
     */
    static JSONObject actionImportPresets(KafkaCall call) throws Exception {
        JSONObject request = call.request();
        JSONObject response = call.response();
        if (!(request.opt("presets") instanceof JSONArray presets) || presets.isEmpty())
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.preset.nothingToImport"));
        if (presets.length() > MAX_IMPORT)
            return KafkaApi.refuse(response, 400, I18n.tr("server.kafka.preset.tooMany", Map.of("max", MAX_IMPORT)));
        Object overwriteValue = request.opt("overwrite");
        if (overwriteValue != null && !(overwriteValue instanceof Boolean)) return KafkaApi.refuse(response, 400, I18n.tr("server.common.badData"));
        boolean overwrite = Boolean.TRUE.equals(overwriteValue);
        List<String> names = Main.dbManager.kafkaPresetNames();
        if (names == null) return KafkaApi.refuse(response, 500, I18n.tr("server.kafka.preset.loadFailed"));
        names = new java.util.ArrayList<>(names);
        int imported = 0, updated = 0, skipped = 0;
        JSONArray refused = new JSONArray();
        for (int i = 0; i < presets.length(); i++) {
            JSONObject p = presets.optJSONObject(i);
            String why = p == null ? "server.common.badData" : presetError(p);
            String name = why == null ? p.getString("presetName") : null;
            boolean exists = name != null && names.contains(name);
            if (why == null && exists && !overwrite) { skipped++; continue; }
            if (why == null && !exists && names.size() >= MAX_PRESETS) why = "server.kafka.preset.full";
            if (why == null && !Main.dbManager.saveKafkaPreset(p)) why = "server.kafka.preset.saveError";
            if (why != null) {
                refused.put(new JSONObject().put("place", i + 1).put("error", I18n.tr(why, Map.of("max", MAX_PRESETS))));
                continue;
            }
            if (exists) updated++;
            else { imported++; names.add(name); }
        }
        if (imported + updated > 0)
            KafkaApi.audit(call, "KAFKA_PRESETS_IMPORTED", "new=" + imported + " updated=" + updated + " skipped=" + skipped + " refused=" + refused.length());
        return response.put("success", true).put("imported", imported).put("updated", updated).put("skipped", skipped)
                .put("failed", refused.length()).put("refused", refused);
    }
}
