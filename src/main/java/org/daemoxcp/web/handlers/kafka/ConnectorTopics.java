package org.daemoxcp.web.handlers.kafka;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.KafkaConnect;
import org.json.JSONObject;

/**
 * What Kafka Connect's connectors say of the topics: each one's prefix and tables, its schema history, what it reads.
 * Read whole or not at all (06/12/2026, PAGES-SHAPE.md section 7): the orphan topics ({@link KafkaSnapshots}) and the
 * topics that go with a connector's deletion ({@link KafkaApi#deleteConnectorWithTopics}) are judged from it, and when
 * the panel cannot tell (Connect not answering, a configuration that did not come, a connector with a name it does not
 * accept, one that renames its topics, a sink's pattern that is not one) no topic is judged by a guess. Until then a
 * configuration that did not come counted as a connector without a prefix, a connector with a name the panel does not
 * accept was not seen, and what a sink reads was not looked at.
 */
final class ConnectorTopics {

    private ConnectorTopics() {}

    /**
     * What one connector says: its prefix ("" when none), its tables (null: every table of its databases), its schema
     * history ("" when none), the topics it reads by name and by pattern (null when none).
     */
    record Feeds(String name, String prefix, List<String> tables, String history, Set<String> reads, Pattern readsMatching) {

        /** Whether it reads a topic, by name or by its pattern. */
        boolean reads(String topic) {
            return reads.contains(topic) || readsMatching != null && readsMatching.matcher(topic).matches();
        }

        /** Whether a topic carries its prefix: the prefix itself (its DDL topic) or a name under it. */
        boolean carries(String topic) {
            return !prefix.isEmpty() && (topic.equals(prefix) || topic.startsWith(prefix + "."));
        }
    }

    /** Every connector's feeds, or the refusal: its status and its sentence. */
    record Read(List<Feeds> feeds, int status, String refusal) {}

    /** What every connector Connect has says of the topics, read now; a refusal when the panel cannot tell. */
    static Read read() {
        List<String> names = KafkaMigration.connectorNames();
        if (names == null) return refused(503, I18n.tr("server.kafka.connect.noAnswer8083"));
        List<Feeds> feeds = new ArrayList<>();
        for (String name : names) {
            if (!KafkaConnect.validName(name)) return refused(409, I18n.tr("server.kafka.topicsOf.oddName"));
            JSONObject cfg = configOf(name);
            if (cfg == null) return refused(503, I18n.tr("server.kafka.topicsOf.configUnread", Map.of("name", name)));
            // Topics renamed on the way out (a router among the transforms, a naming strategy of its own): which ones it
            // feeds cannot be told from its prefix.
            if (!cfg.optString("transforms", "").isBlank() || !cfg.optString("topic.naming.strategy", "").isBlank())
                return refused(409, I18n.tr("server.kafka.topicsOf.renamed", Map.of("name", name)));
            Set<String> reads = new HashSet<>();
            for (String t : cfg.optString("topics", "").split(",")) if (!t.isBlank()) reads.add(t.strip());
            Pattern matching = null;
            String regex = cfg.optString("topics.regex", "");
            if (!regex.isBlank()) {
                try {
                    matching = Pattern.compile(regex);
                } catch (PatternSyntaxException e) {
                    return refused(409, I18n.tr("server.kafka.topicsOf.pattern", Map.of("name", name)));
                }
            }
            feeds.add(new Feeds(name, prefixOf(cfg), tablesOf(cfg), historyOf(cfg), reads, matching));
        }
        return new Read(feeds, 0, null);
    }

    /**
     * Null when no connector Connect has writes under {@code prefix}: neither its topics' prefix nor its schema history
     * the one a new connector of that prefix would have (06/12/2026: until then a second connector with the same prefix
     * was created, and the two wrote into the same topics and the same schema history, which Debezium wants a
     * connector's alone). Otherwise why not, or why it cannot be told: the creation stops there.
     */
    static String prefixTaken(String prefix) {
        List<String> names = KafkaMigration.connectorNames();
        if (names == null) return I18n.tr("server.kafka.connect.noAnswer8083");
        for (String name : names) {
            if (!KafkaConnect.validName(name)) return I18n.tr("server.kafka.topicsOf.oddName");
            JSONObject cfg = configOf(name);
            if (cfg == null) return I18n.tr("server.kafka.topicsOf.configUnread", Map.of("name", name));
            if (prefixOf(cfg).equals(prefix) || historyOf(cfg).equals(HISTORY_PREFIX + prefix))
                return I18n.tr("server.kafka.topicsOf.prefixTaken", Map.of("prefix", prefix, "name", name));
        }
        return null;
    }

    /** The schema history topic of a connector the panel makes: this, then its topics' prefix. */
    static final String HISTORY_PREFIX = "schema-changes.";

    /** A connector's configuration as Connect says it now, or null when it did not come. */
    private static JSONObject configOf(String name) {
        KafkaConnect.Reply r = KafkaConnect.get(KafkaConnect.connectorPath(name, "/config"));
        try {
            return r.ok() ? new JSONObject(r.body()) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** A connector's schema history topic, "" when it has none. */
    private static String historyOf(JSONObject cfg) {
        return cfg.optString("schema.history.internal.kafka.topic", "").strip();
    }

    private static Read refused(int status, String text) {
        return new Read(null, status, text);
    }

    /** A connector's topic prefix: topic.prefix, or database.server.name before Debezium 2; "" when it has neither. */
    static String prefixOf(JSONObject cfg) {
        String p = cfg.optString("topic.prefix", "").strip();
        return p.isEmpty() ? cfg.optString("database.server.name", "").strip() : p;
    }

    /** A connector's tables (database.table, or patterns), null when it captures every table of its databases. */
    static List<String> tablesOf(JSONObject cfg) {
        String list = cfg.optString("table.include.list", "");
        if (list.isBlank()) list = cfg.optString("table.whitelist", "");
        List<String> tables = new ArrayList<>();
        for (String t : list.split(",")) if (!t.isBlank()) tables.add(t.strip());
        return tables.isEmpty() ? null : tables;
    }

    /** The table a topic is of under a prefix (database.table, one dot), or null when it is not a table's topic. */
    static String tableOf(String topic, String prefix) {
        if (!topic.startsWith(prefix + ".")) return null;
        String rest = topic.substring(prefix.length() + 1);
        int dot = rest.indexOf('.');
        return dot > 0 && dot < rest.length() - 1 && rest.indexOf('.', dot + 1) < 0 ? rest : null;
    }

    private static final Pattern NOT_IN_TOPIC = Pattern.compile("[^A-Za-z0-9._-]");

    /**
     * Whether a table's topic is among a connector's tables as Debezium matches them: each entry a pattern over the
     * whole name, case ignored; the name as it is in the topic too (Debezium writes "_" for a character a topic's name
     * cannot hold), an escape the panel wrote taken away. A pattern that is not one: the table captured, never judged
     * an orphan by a guess.
     */
    static boolean captured(List<String> tables, String table) {
        for (String t : tables) {
            // An entry the panel wrote has the characters a pattern reads otherwise escaped (shop.order\$items): its name
            // without the escapes, and as the topic holds it.
            String plain = t.replaceAll("\\\\(.)", "$1");
            if (plain.equalsIgnoreCase(table) || NOT_IN_TOPIC.matcher(plain).replaceAll("_").equalsIgnoreCase(table)) return true;
            try {
                if (Pattern.compile(t, Pattern.CASE_INSENSITIVE).matcher(table).matches()) return true;
            } catch (PatternSyntaxException e) {
                return true;
            }
        }
        return false;
    }
}
