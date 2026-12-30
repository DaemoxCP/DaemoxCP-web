package org.daemoxcp.web.i18n;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The panel's labels are written in sentence case in every language, as DaemoxCP Mail's: "Create a virtual host", never
 * "Create A New Virtual Host" (21/12/2026: 141 labels of one language file were in title case, some half in another
 * language, and the README's screenshots showed them).
 *
 * <p>A short label (at most 60 characters, no full stop, question, exclamation, semicolon or colon followed by a space,
 * on one line) may have a capital letter inside it only on: a word that starts the label or follows something that is
 * not a word ("===", "--", "1)", "[2/3]", "(", a quotation mark, a slash or a dash); an acronym or a word with more
 * than one capital ("PHP", "MySQL", "OPcache"); a word with a digit, a dot, a slash or an at sign; the name of a page
 * or of a card in that language, read from the language file itself (the sidebar's entries and the Certificate card),
 * so a label may send the reader to "Settings"; the names of the software the panel drives and of the days of the
 * week, which are English words.
 *
 * <ol>
 *   <li>Every label of every language file follows the rule.</li>
 *   <li>The rule fails where it should: a planted label in title case is found, a name of the software is not.</li>
 * </ol>
 *
 * Usage (from the project root):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.i18n.SentenceCaseTest
 */
public class SentenceCaseTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** Names of the software the panel drives, English day names and the oceans' (the zone list): a capital in every language. */
    static final Set<String> NAMES = Set.of("Telegram", "Patreon", "Kafka", "Web", "Connect", "Cloudflare", "Debezium", "Encrypt", "Let's",
            "Apache", "Python", "Java", "Nginx", "Passkey", "Connector", "Topic", "Admin", "Col", "Monday", "Friday",
            "Ocean", "Atlantico", "Pacifico", "Indiano");

    static final Pattern NOT_SHORT = Pattern.compile("[.!?;\\n]|:\\s");
    static final Pattern OPENS = Pattern.compile("^[(«\"'“]+");
    static final Pattern CLOSES = Pattern.compile("[)»\"'”,]+$");
    static final Pattern SPECIAL = Pattern.compile("[0-9._@/]|[A-Z].*[A-Z]");
    static final Pattern LETTER = Pattern.compile("\\p{L}");
    static final Pattern PLACEHOLDER = Pattern.compile("\\{[A-Za-z]+\\}");

    /** The first word with a capital that the rule does not allow, or null. */
    static String titleCaseWord(String value, Set<String> pageNames) {
        if (value.length() > 60 || NOT_SHORT.matcher(value).find()) return null;
        String[] tokens = value.trim().split("\\s+");
        for (int i = 1; i < tokens.length; i++) {
            String token = tokens[i], previous = tokens[i - 1];
            String word = CLOSES.matcher(OPENS.matcher(token).replaceFirst("")).replaceFirst("");
            if (word.isEmpty() || !Character.isUpperCase(word.codePointAt(0))) continue;
            if (!token.equals(OPENS.matcher(token).replaceFirst(""))) continue;          // after ( « " '
            // after a marker: "===", "--", "1)", "[2/{total}]", "[{server}]" (a placeholder is not a word)
            if (!LETTER.matcher(PLACEHOLDER.matcher(previous).replaceAll("")).find() || previous.endsWith(":") || previous.endsWith("/")) continue;
            if (word.equals(word.toUpperCase()) || SPECIAL.matcher(word).find()) continue;
            String bare = word.replaceAll("['’]s$|[:…®]$", "");
            if (NAMES.contains(word) || NAMES.contains(bare) || pageNames.contains(word) || pageNames.contains(bare)) continue;
            return word;
        }
        return null;
    }

    /** The words of the sidebar's entries and of the Certificate card's title, in that language. */
    static Set<String> pageNames(JSONObject lang) {
        Set<String> names = new HashSet<>();
        for (String key : lang.keySet()) {
            if (!key.startsWith("nav.") && !key.equals("vhostMod.cert.title")) continue;
            for (String w : lang.optString(key, "").split("\\s+")) names.add(w);
        }
        return names;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. Every label in sentence case ==");
        // Italian and English, the two complete ones: another language has its own rule (German capitalises every noun).
        int languages = 0;
        try (var files = Files.list(Path.of("src/main/resources/lang"))) {
            for (Path file : files.filter(f -> f.getFileName().toString().matches("(en|it)\\.json")).sorted().toList()) {
                languages++;
                JSONObject lang = new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
                Set<String> pages = pageNames(lang);
                List<String> wrong = new ArrayList<>();
                int labels = 0;
                for (String key : lang.keySet()) {
                    Object v = lang.get(key);
                    if (!(v instanceof String s)) continue;
                    if (s.length() <= 60 && !NOT_SHORT.matcher(s).find()) labels++;
                    String word = titleCaseWord(s, pages);
                    if (word != null) wrong.add(key + " (" + word + ")");
                }
                check(file.getFileName() + ": " + labels + " short labels, none with a capital inside it"
                        + (wrong.isEmpty() ? "" : ": " + wrong.subList(0, Math.min(10, wrong.size())) + (wrong.size() > 10 ? " and " + (wrong.size() - 10) + " more" : "")),
                        labels > 500 && wrong.isEmpty());
            }
        }
        check("the language files read (" + languages + ")", languages == 2);

        System.out.println("\n== 2. The rule fails where it should ==");
        Set<String> none = Set.of();
        check("a label in title case is found", "New".equals(titleCaseWord("Create New Virtual Host", none)));
        check("  and one in the middle of a short label", "Permissions".equals(titleCaseWord("Fix SSL Permissions", none)));
        check("a name of the software is not (\"Restart Kafka Connect\")", titleCaseWord("Restart Kafka Connect", none) == null);
        check("acronyms and versions are not (\"Install PHP 8.4 with OPcache\")", titleCaseWord("Install PHP 8.4 with OPcache", none) == null);
        check("a start after a marker is not (\"=== Final state ===\", \"-- Select a domain --\", \"5) Install it\", \"[{server}] All good\")",
                titleCaseWord("=== Final state ===", none) == null && titleCaseWord("-- Select a domain --", none) == null
                        && titleCaseWord("5) Install it", none) == null && titleCaseWord("[{server}] All good", none) == null
                        && titleCaseWord("[2/{total}] The list", none) == null);
        check("  but a word in brackets is a word (\"[draft] New Site\")", "New".equals(titleCaseWord("[draft] New Site", none)));
        check("a page's name is not, when the language file names that page (\"Open Settings\")",
                titleCaseWord("Open Settings", Set.of("Settings")) == null && "Settings".equals(titleCaseWord("Open Settings", none)));
        check("a sentence is not a label: its capitals are its own (\"Saved. Restart it now\")", titleCaseWord("Saved. Restart It now", none) == null);

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
