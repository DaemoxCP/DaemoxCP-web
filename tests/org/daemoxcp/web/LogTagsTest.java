package org.daemoxcp.web;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A log line's tag ("[SqlImportStart] SQL import refused: ...") that is the name of one of the panel's classes names
 * the file that writes the line: the class declared in it, or one of its methods. The tag is there to find the line's
 * code from the log. MAIL-PARITY.md stage 8, from DaemoxCP Mail's pull request 326 (its ErrorCallerNamesTest, for the
 * names its error lines carry). On 18/12/2026 seven tags in five files named another class: "[SafeNames]" in the two
 * places that refuse a name SafeNames does not give (the reader went to SafeNames.java, which writes nothing),
 * "[KafkaPresets]" in DatabaseManager, "[ProductRename]" in Database, "[PanelSeparation]" and "[Outbound]" in
 * RootPartStart. Each now names the method that writes it; "[startWebServer] NOT STARTED" is read by upgrade-panel.sh,
 * changed there too.
 *
 * <p>A tag that is not a class's name is a topic ("[Migration]", "[Report]") and is free. Read: the first string of a
 * logger call (info, warning, severe, fine, finer, finest, config, log after its Level) and of a print to System.out or
 * System.err, outside the comments.
 *
 * <p>Anywhere (it only reads files), from the repository's folder:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.LogTagsTest
 */
public class LogTagsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** A log call or a print, then its first string: the tag is the word in square brackets at its start. */
    static final Pattern CALL = Pattern.compile(
            "\\.\\s*(?:info|warning|severe|fine|finer|finest|config)\\s*\\(\\s*\"\\[([A-Za-z][A-Za-z0-9]*)\\]"
            + "|\\.\\s*log\\s*\\(\\s*(?:java\\.util\\.logging\\.)?Level\\.[A-Z]+\\s*,\\s*\"\\[([A-Za-z][A-Za-z0-9]*)\\]"
            + "|System\\s*\\.\\s*(?:out|err)\\s*\\.\\s*(?:println|print|printf|format)\\s*\\(\\s*\"\\[([A-Za-z][A-Za-z0-9]*)\\]");
    static final Pattern TYPE = Pattern.compile("\\b(?:class|record|enum|interface)\\s+([A-Z]\\w*)");
    // A declaration: modifiers, a type, the name and "(". Not a statement such as "return helper(x)" or "new A(x)".
    static final Pattern METHOD = Pattern.compile("(?m)^[ \\t]+(?!(?:return|new|throw|else|case|yield)\\b)"
            + "(?:(?:public|private|protected|static|final|synchronized|abstract|default)\\s+)*"
            + "(?:<[^>]+>\\s+)?[\\w<>\\[\\], .?]+\\s+(\\w+)\\s*\\(");

    /** The source with its comments blanked out, strings kept, so a commented-out call is not read. */
    static String withoutComments(String src) {
        StringBuilder sb = new StringBuilder(src);
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (src.startsWith("\"\"\"", i)) {
                int end = src.indexOf("\"\"\"", i + 3);
                i = end < 0 ? n : end + 3;
            } else if (c == '"') {
                int j = i + 1;
                while (j < n && src.charAt(j) != '"' && src.charAt(j) != '\n') j += src.charAt(j) == '\\' ? 2 : 1;
                i = j + 1;
            } else if (c == '\'') {
                int j = i + 1;
                if (j < n && src.charAt(j) == '\\') j += 2; else j++;
                int end = src.indexOf('\'', j);
                i = end < 0 ? n : end + 1;
            } else if (src.startsWith("//", i)) {
                int end = src.indexOf('\n', i);
                if (end < 0) end = n;
                for (int k = i; k < end; k++) sb.setCharAt(k, ' ');
                i = end;
            } else if (src.startsWith("/*", i)) {
                int end = src.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                for (int k = i; k < end; k++) if (sb.charAt(k) != '\n') sb.setCharAt(k, ' ');
                i = end;
            } else {
                i++;
            }
        }
        return sb.toString();
    }

    /** The tags of a source that name one of the panel's classes and not the file's own, each as "line: [tag]". */
    static List<String> wrong(String source, Set<String> classes, int[] tags) {
        // The declarations from the source as it is, as DaemoxCP Mail's test reads them: on the code with its comments
        // blanked out, long runs of spaces, METHOD took a quarter of an hour on the test machine.
        String code = withoutComments(source);
        Set<String> types = new HashSet<>(), methods = new HashSet<>();
        for (Matcher m = TYPE.matcher(source); m.find(); ) types.add(m.group(1));
        for (Matcher m = METHOD.matcher(source); m.find(); ) methods.add(m.group(1));
        List<String> out = new ArrayList<>();
        for (Matcher m = CALL.matcher(code); m.find(); ) {
            String tag = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            tags[0]++;
            if (classes.contains(tag) && !types.contains(tag) && !methods.contains(tag))
                out.add(code.substring(0, m.start()).split("\n", -1).length + ": [" + tag + "]");
        }
        return out;
    }

    public static void main(String[] a) throws Exception {
        Set<String> sample = Set.of("Jobs", "SafeNames", "Other");
        int[] none = {0};
        System.out.println("== 1. The check can fail");
        check("the file's own class: right", wrong("class Jobs {\n  void f() { LOGGER.info(\"[Jobs] done\"); }\n}\n", sample, none).isEmpty());
        check("a method of the file: right",
                wrong("class Jobs {\n  void run() {\n    LOGGER.warning(\"[run] failed\");\n  }\n}\n", sample, none).isEmpty());
        check("another class's name: wrong, with its line", wrong("class Jobs {\n  void f() {\n    LOGGER.warning(\"[SafeNames] refused\");\n  }\n}\n",
                sample, none).equals(List.of("3: [SafeNames]")));
        check("in LOGGER.log after its Level, in System.err and in another logger's call: wrong", wrong("class Jobs {\n"
                + "  void f(Exception e) {\n    LOGGER.log(Level.WARNING, \"[Other] x\", e);\n    System.err.println(\"[Other] y\");\n"
                + "    Other.LOGGER.info(\"[SafeNames] z\");\n  }\n}\n", sample, none).size() == 3);
        check("a topic that is no class's name: right", wrong("class Jobs {\n  void f() { LOGGER.info(\"[Migration] DONE: x\"); }\n}\n",
                sample, none).isEmpty());
        check("a commented-out call and a php.ini section in a text: not read", wrong("class Jobs {\n"
                + "  // LOGGER.info(\"[Other] x\");\n  String ini = \"[Other]\\nx = 1\";\n}\n", sample, none).isEmpty());

        System.out.println("\n== 2. The sources");
        Path root = Path.of("src/main/java");
        List<Path> files;
        try (Stream<Path> s = Files.walk(root)) {
            files = s.filter(x -> x.toString().endsWith(".java")).sorted().toList();
        }
        Set<String> classes = new HashSet<>();
        for (Path p : files) classes.add(p.getFileName().toString().replaceFirst("\\.java$", ""));
        int[] tags = {0};
        List<String> found = new ArrayList<>();
        for (Path p : files)
            for (String w : wrong(Files.readString(p, StandardCharsets.UTF_8), classes, tags)) found.add(root.relativize(p) + ":" + w);
        check("the sources read (" + files.size() + " files, " + tags[0] + " tagged log lines)", files.size() > 250 && tags[0] > 300);
        for (String f : found) System.out.println("    " + f);
        check("every tag that is a class's name names its own file's class or method (" + found.size() + " not)", found.isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
