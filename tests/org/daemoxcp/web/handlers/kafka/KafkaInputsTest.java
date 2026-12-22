package org.daemoxcp.web.handlers.kafka;

import org.json.JSONObject;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * What Kafka's page sends, checked on the server (r4), as found running every Kafka action on the VM with Kafka
 * installed (28/11/2026):
 * <ul>
 *   <li>the broker's message sizes: whole numbers from 1 MB to 100 MB, the replicas' fetch at least the message (-5 was
 *       written into server.properties and left Kafka stopped);</li>
 *   <li>one rule for every description (the form, the presets, their import, the update), MySQL's, without spaces at
 *       the ends; the preset's name and base name refused, never cleaned;</li>
 *   <li>the size of a small database in megabytes, rounded up (under half a megabyte it was 0, "could not be
 *       measured");</li>
 *   <li>in the sources: the connector made from the page writes its row, the memory's file goes through no fixed name
 *       in /tmp, "start all" waits for both services.</li>
 * </ul>
 *
 *   (cd <project> && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.kafka.KafkaInputsTest)
 */
public class KafkaInputsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final long MB = 1L << 20;

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The broker's message sizes ==");
        check("20 MB and 20 MB, 1 MB and 1 MB, 100 MB and 100 MB, 1 MB and 100 MB: accepted",
                KafkaSettings.brokerValuesValid(20 * MB, 20 * MB) && KafkaSettings.brokerValuesValid(MB, MB)
                        && KafkaSettings.brokerValuesValid(100 * MB, 100 * MB) && KafkaSettings.brokerValuesValid(MB, 100 * MB));
        check("-5, 0, one byte under 1 MB, one over 100 MB: refused",
                !KafkaSettings.brokerValuesValid(-5L, 20 * MB) && !KafkaSettings.brokerValuesValid(0L, 0L)
                        && !KafkaSettings.brokerValuesValid(MB - 1, MB) && !KafkaSettings.brokerValuesValid(20 * MB, 100 * MB + 1));
        check("the replicas' fetch under the message: refused", !KafkaSettings.brokerValuesValid(20 * MB, 10 * MB));
        check("a value missing: refused", !KafkaSettings.brokerValuesValid(null, 20 * MB) && !KafkaSettings.brokerValuesValid(20 * MB, null));
        JSONObject r = new JSONObject("{\"a\":20971520,\"b\":\"20971520\",\"c\":\"x\",\"d\":1.5,\"e\":\"-5\",\"f\":-5,\"g\":true,"
                + "\"h\":\"1234567890123\",\"i\":99999999999999999999}");
        check("whole numbers: a JSON number or a string of digits",
                Long.valueOf(20971520L).equals(KafkaSettings.wholeNumber(r, "a")) && Long.valueOf(20971520L).equals(KafkaSettings.wholeNumber(r, "b")));
        check("not whole numbers: letters, a fraction, a string with a sign, a boolean, 13 digits, a number beyond a long, nothing",
                KafkaSettings.wholeNumber(r, "c") == null && KafkaSettings.wholeNumber(r, "d") == null && KafkaSettings.wholeNumber(r, "e") == null
                        && KafkaSettings.wholeNumber(r, "g") == null && KafkaSettings.wholeNumber(r, "h") == null
                        && KafkaSettings.wholeNumber(r, "i") == null && KafkaSettings.wholeNumber(r, "none") == null);
        check("a negative JSON number is a whole number (the range refuses it)", Long.valueOf(-5L).equals(KafkaSettings.wholeNumber(r, "f")));

        System.out.println("== 2. Descriptions and presets ==");
        check("descriptions accepted: empty, words, MySQL's characters (. , ! ? ( ) _ : / -), 255 characters",
                KafkaApi.validDescription("") && KafkaApi.validDescription("Shop database (main)")
                        && KafkaApi.validDescription("orders: eu/west_1 - v2, ok? yes!") && KafkaApi.validDescription("a".repeat(255)));
        check("descriptions refused: a space at an end, markup, an accented letter, a new line, 256 characters, null",
                !KafkaApi.validDescription(" lead") && !KafkaApi.validDescription("trail ") && !KafkaApi.validDescription("<b>bold</b>")
                        && !KafkaApi.validDescription("città") && !KafkaApi.validDescription("one\ntwo")
                        && !KafkaApi.validDescription("a".repeat(256)) && !KafkaApi.validDescription(null));
        JSONObject good = new JSONObject().put("presetName", "shop preset").put("baseName", "shop").put("description", "The shop")
                .put("dbHost", "localhost").put("dbPort", "3306").put("dbUser", "u_shop").put("dbName", "db_shop").put("sslMode", "preferred");
        check("a good preset: nothing to say", KafkaPresets.presetError(good) == null);
        check("a name with an accented letter (the import took it): refused",
                "server.kafka.preset.badName".equals(KafkaPresets.presetError(new JSONObject(good.toString()).put("presetName", "Città"))));
        check("a name with two spaces, or 65 characters: refused",
                "server.kafka.preset.badName".equals(KafkaPresets.presetError(new JSONObject(good.toString()).put("presetName", "a  b")))
                        && "server.kafka.preset.badName".equals(KafkaPresets.presetError(new JSONObject(good.toString()).put("presetName", "a".repeat(65)))));
        check("a bad base name (the import emptied it): refused",
                "server.kafka.preset.badBase".equals(KafkaPresets.presetError(new JSONObject(good.toString()).put("baseName", "../x"))));
        check("a bad description (a preset had no rule): refused",
                "server.kafka.badDescription".equals(KafkaPresets.presetError(new JSONObject(good.toString()).put("description", "<script>"))));

        System.out.println("== 3. A database's size in megabytes ==");
        check("no tables: 0; nothing: 0", KafkaMigrationChecks.sizeMb(null) == 0 && KafkaMigrationChecks.sizeMb(BigDecimal.ZERO) == 0);
        check("one byte, 16 KB (an empty InnoDB table), 1 MB: 1",
                KafkaMigrationChecks.sizeMb(BigDecimal.ONE) == 1 && KafkaMigrationChecks.sizeMb(BigDecimal.valueOf(16384)) == 1
                        && KafkaMigrationChecks.sizeMb(BigDecimal.valueOf(MB)) == 1);
        check("1 MB and a byte: 2; 5.5 MB: 6; 2 GB: 2048",
                KafkaMigrationChecks.sizeMb(BigDecimal.valueOf(MB + 1)) == 2 && KafkaMigrationChecks.sizeMb(BigDecimal.valueOf(11 * MB / 2)) == 6
                        && KafkaMigrationChecks.sizeMb(BigDecimal.valueOf(2048 * MB)) == 2048);

        System.out.println("== 4. In the sources ==");
        Path dir = Path.of("src/main/java/org/daemoxcp/web/handlers/kafka");
        if (!Files.isDirectory(dir)) {
            check("the sources are here (run from the folder with src/)", false);
        } else {
            String creation = Files.readString(dir.resolve("ConnectorCreation.java"));
            int made = creation.indexOf("String refused = maker.make(name, target, prefix, chosen.tables());");
            int row = creation.indexOf("Main.dbManager.insertKafkaConnector(name, description, prefix, database)");
            // The form's fields go through the presets' rules (KafkaPresets.connectorError), the description's among them.
            int descCheck = creation.indexOf("String bad = KafkaPresets.connectorError(fields);");
            String presets = Files.readString(dir.resolve("KafkaPresets.java"));
            int rules = presets.indexOf("static String connectorError(JSONObject p) {");
            check("the description is one of the rules", rules > 0 && presets.indexOf("KafkaApi.validDescription(description)", rules) > rules
                    && presets.indexOf("KafkaApi.validDescription(description)", rules) < presets.indexOf("return null;", rules));
            check("the connector made from the page writes its row, after Connect has it", made > 0 && row > made);
            check("  its description checked before anything is made", descCheck > 0 && descCheck < made);
            String settings = Files.readString(dir.resolve("KafkaSettings.java"));
            // Since 18/12/2026 through AtomicReplace (its copy next to the file, of a random name), before which its old
            // copies of a stopped write are removed (UnfinishedCopiesTest).
            check("the memory's file goes through no fixed name in /tmp: AtomicReplace, next to the file", !settings.contains("\"/tmp/")
                    && settings.contains("org.daemoxcp.web.system.AtomicReplace.text(target, text, \"rw-r--r--\");"));
            String services = Files.readString(dir.resolve("KafkaServices.java"));
            check("\"start all\" waits for each service, Connect once Kafka answers", services.contains("boolean kafkaUp = within(\"kafka\", true);")
                    && services.contains("connectUp = within(\"connect\", true);") && services.contains("static volatile int looks = 40;")
                    && services.indexOf("within(\"kafka\", true)") < services.indexOf("SERVICE, \"kafka_connect\", \"start\""));
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
