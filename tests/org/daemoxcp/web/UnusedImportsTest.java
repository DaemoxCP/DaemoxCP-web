package org.daemoxcp.web;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * No source of the project imports a name it never uses (MAIL-PARITY.md stage 8, from DaemoxCP Mail's pull request
 * 332). On 18/12/2026 there were 88: 67 in the panel's sources (15 in SSLWebServer, left when its handlers went to
 * their own classes, 6 in Main, the rest by earlier changes) and 21 in the tests and tools. They do no harm to the
 * program, but they say a file depends on classes it does not use: whoever reads Main's imports learned that it used
 * the web server, the host check and the Debezium certificates, which it no longer touches.
 *
 * <p>An import is used when its simple name appears as a word anywhere else in the file, comments included: a name in a
 * Javadoc {@code {@link}} needs its import. That is generous (a word in a comment or a string counts too), so the check
 * misses some, never wrongly reports one. Imports with "*" are not checked.
 *
 * <p>Anywhere (it only reads files), from the repository's folder:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.UnusedImportsTest
 */
public class UnusedImportsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final Pattern IMPORT = Pattern.compile("(?m)^import\\s+(?:static\\s+)?[\\w.]+\\.(\\w+)\\s*;[^\\n]*$");

    /** The names a source imports and never uses, each as "line: name". */
    static List<String> unused(String source) {
        String rest = IMPORT.matcher(source).replaceAll("");
        List<String> out = new ArrayList<>();
        for (Matcher m = IMPORT.matcher(source); m.find(); ) {
            String name = m.group(1);
            if (!Pattern.compile("(?<![\\w$])" + Pattern.quote(name) + "(?![\\w$])").matcher(rest).find())
                out.add(source.substring(0, m.start()).split("\n", -1).length + ": " + name);
        }
        return out;
    }

    public static void main(String[] a) throws Exception {
        System.out.println("== 1. The check can fail");
        String head = "package p;\n\nimport java.util.List;\nimport java.util.Map;\n"
                + "import static java.lang.Math.max;\n\n";
        check("used imports: none reported",
                unused(head + "class A { List<Map<String, Integer>> x; int m = max(1, 2); }\n").isEmpty());
        check("an import never used: reported with its line",
                unused(head + "class A { List<String> x; int m = max(1, 2); }\n").equals(List.of("4: Map")));
        check("a static import never used: reported", unused(head + "class A { List<Map<String, Integer>> x; }\n")
                .equals(List.of("5: max")));
        check("a name in a Javadoc link: used",
                unused(head + "/** {@link Map} */\nclass A { List<String> x; int m = max(1, 2); }\n").isEmpty());
        check("a longer name that contains it: not a use",
                unused(head + "class A { List<String> x; HashMap y; int m = maxValue(1); MapEntry z; }\n").size() == 2);
        check("the name only in another import: not a use",
                unused("package p;\n\nimport java.util.Map;\nimport a.Map.Entry;\n\nclass A { Entry e; }\n")
                        .equals(List.of("3: Map")));
        check("an import with *: not checked", unused("package p;\n\nimport java.util.*;\n\nclass A { }\n").isEmpty());

        // Links followed: a test machine may hold tests/ and tools/ as links to a copy.
        System.out.println("\n== 2. The sources");
        int read = 0, imports = 0;
        List<String> found = new ArrayList<>();
        for (String dir : List.of("src/main/java", "tests", "tools")) {
            try (Stream<Path> s = Files.walk(Path.of(dir), java.nio.file.FileVisitOption.FOLLOW_LINKS)) {
                for (Path p : s.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                    String source = Files.readString(p, StandardCharsets.UTF_8);
                    read++;
                    for (Matcher m = IMPORT.matcher(source); m.find(); ) imports++;
                    for (String u : unused(source)) found.add(p + ":" + u);
                }
            }
        }
        check("the sources read (" + read + " files, " + imports + " imports)", read > 500 && imports > 4000);
        for (String f : found) System.out.println("    " + f);
        check("every import is used (" + found.size() + " not)", found.isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
