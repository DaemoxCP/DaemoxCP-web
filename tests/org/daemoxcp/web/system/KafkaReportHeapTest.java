package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Kafka in the periodic report, and its heap at the installation (26/11/2026), without Kafka:
 *
 * <ol>
 *   <li>A connector's state: FAILED when the connector or one of its tasks failed.</li>
 *   <li>The report's Kafka section: the counts, each failed connector by name, Connect not answering; no section without
 *       Kafka.</li>
 *   <li>The heap at the installation: an eighth of the memory each, between 512 MB and 2 GB, only the first time, in the
 *       file the Kafka page reads, before the authentication is added to Connect's options.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaReportHeapTest
 */
public class KafkaReportHeapTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static JSONObject status(String connector, String... tasks) {
        JSONArray t = new JSONArray();
        for (String s : tasks) t.put(new JSONObject().put("id", t.length()).put("state", s));
        return new JSONObject().put("connector", new JSONObject().put("state", connector)).put("tasks", t);
    }

    /** The text version of the report's email made from these data, in English. */
    static String text(JSONObject d) {
        return ReportMail.message(new ReportMail.Context("en", "web.example.net", "me@example.net", true, "weekly",
                java.time.ZonedDateTime.now()), d).text();
    }

    /** The text with its line breaks and indents as single spaces: a sentence wrapped at 72 columns read whole. */
    static String flat(String s) {
        return s.replaceAll("\\s+", " ");
    }

    public static void main(String[] args) {
        System.out.println("== 1. A connector's state ==");
        check("running", "RUNNING".equals(KafkaConnect.stateOf(status("RUNNING", "RUNNING"))));
        check("  the connector running but a task failed: FAILED", "FAILED".equals(KafkaConnect.stateOf(status("RUNNING", "RUNNING", "FAILED"))));
        check("  paused", "PAUSED".equals(KafkaConnect.stateOf(status("PAUSED", "PAUSED"))));
        check("  no answer: UNKNOWN", "UNKNOWN".equals(KafkaConnect.stateOf(new JSONObject())) && "UNKNOWN".equals(KafkaConnect.stateOf(null)));

        System.out.println("\n== 2. The report's Kafka section ==");
        JSONObject d = new JSONObject().put("todo", new JSONArray());
        String section = I18n.t("en", "mail.report.section.kafka").toUpperCase(java.util.Locale.ROOT);
        String without = text(d);
        check("no Kafka: no section", !without.contains(section));
        d.put("kafka", new JSONObject().put("answered", true).put("total", 3).put("running", 1).put("paused", 1)
                .put("failed", new JSONArray().put("mysql-shop-connector-1795723743807")).put("other", 0));
        String with = flat(text(d));
        check("the section, with the counts", with.contains(section)
                && with.contains(I18n.t("en", "mail.report.fact.connectors") + ": 3")
                && with.contains(I18n.t("en", "mail.report.fact.connectorsRunning") + ": 1")
                && with.contains(I18n.t("en", "mail.report.fact.connectorsPaused") + ": 1")
                && with.contains(I18n.t("en", "mail.report.fact.connectorsFailed") + ": 1"));
        check("  each failed connector by name", with.contains(I18n.t("en", "mail.report.list.connectorsFailed") + " - mysql-shop-connector-1795723743807"));
        check("  none in another state: no line for them", !with.contains(I18n.t("en", "mail.report.connectorsOther.other", java.util.Map.of("n", 0))));
        d.put("kafka", new JSONObject().put("answered", true).put("total", 3).put("running", 0).put("paused", 0).put("failed", new JSONArray()).put("other", 3));
        check("  three whose state was not read: said, never left out of \"3 connectors, 0 running, 0 paused, 0 failed\" (MAIL-PARITY.md stage 6)",
                flat(text(d)).contains(I18n.t("en", "mail.report.connectorsOther.other", java.util.Map.of("n", 3))));
        String spaceText = text(new JSONObject().put("todo", new JSONArray()));
        String spaceTitle = I18n.t("en", "mail.report.section.space").toUpperCase(java.util.Locale.ROOT);
        int at = spaceText.indexOf("\n" + spaceTitle + "\n");
        check("the disk space not read: said under its title, never an empty line",
                at >= 0 && spaceText.substring(at + 1).split("\n")[1].trim().equals(I18n.t("en", "mail.report.fact.notMeasured")));
        d.put("kafka", new JSONObject().put("answered", false));
        check("Connect not answering: said", flat(text(d)).contains(I18n.t("en", "mail.report.kafkaNoAnswer")));

        System.out.println("\n== 3. The heap at the installation ==");
        String s = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
        int heap = s.indexOf("if [ ! -f \"${KAFKA_ETC}/heap-config.properties\" ]; then");
        int jaas = s.indexOf("java.security.auth.login.config");
        check("only the first time: when the Kafka page's file is not there yet", heap > 0);
        check("  an eighth of the memory, from 512 MB to 2 GB", s.contains("HEAP_MB=$(( MEM_MB / 8 ))")
                && s.contains("[ \"${HEAP_MB}\" -lt 512 ] && HEAP_MB=512") && s.contains("[ \"${HEAP_MB}\" -gt 2048 ] && HEAP_MB=2048")
                && s.contains("MEM_MB=$(( $(sysctl -n hw.physmem) / 1048576 ))"));
        check("  written where the page reads it, for Kafka and for Connect",
                s.contains("printf 'connect.heap.mb=%s\\nbroker.heap.mb=%s\\n' \"${HEAP_MB}\" \"${HEAP_MB}\" > \"${KAFKA_ETC}/heap-config.properties\"")
                        && s.contains("sysrc kafka_java_opts=\"-Xms${HEAP_MB}m -Xmx${HEAP_MB}m\"")
                        && s.contains("sysrc kafka_connect_java_opts=\"-Xms${HEAP_MB}m -Xmx${HEAP_MB}m\""));
        int heapFile = s.indexOf("> \"${KAFKA_ETC}/heap-config.properties\"");
        check("  the file last: an installation stopped before it does the heap again", heapFile > s.indexOf("sysrc kafka_java_opts=\"-Xms")
                && heapFile > s.indexOf("sysrc kafka_connect_java_opts=\"-Xms") && s.indexOf("sysrc kafka_connect_java_opts=\"-Xms") > heap);
        check("  before the authentication is added to Connect's options (added to the heap, never in its place)", heap > 0 && jaas > heap);

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
