package org.daemoxcp.web;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The panel speaks through its logger (java.util.logging), never by printing: System.out, System.err and
 * printStackTrace() are left to the classes that talk to the person at the terminal (the console and the start of the
 * three parts). MAIL-PARITY.md stage 8, from DaemoxCP Mail's pull requests 302, 312 and 345 (its DatabaseLogsTest is
 * part of this one here: the database classes have no print to keep).
 *
 * <p>The service's standard output and error go to panel.log (daemon -o), so a print does reach the log, but without
 * the time, the level and the class of every other line, and the logger's level does not hold it back. On 18/12/2026
 * there were 102 prints in 19 classes of the service: 62 in the two database classes ("getClientCerts error: ..." with
 * no date), a DEBUG line for every request through Cloudflare and one for every health check, a yellow line with its
 * escape codes written into the log, six stack traces. Two stay on purpose: SiteFilesWorker's answer to the process
 * that started it (its standard output is that answer), and StartWork's line that the start's work is over, which
 * upgrade-panel.sh waits for as it is.
 *
 * <p>A print became a WARNING only where something went wrong: upgrade-panel.sh stops at every warning of a start.
 * What a request did (a Host refused) and a state of the machine (fail2ban not installed) are INFO, a line per request
 * that only helps a search (a request from Cloudflare, a health check) FINE.
 *
 * <p>The colors of the terminal's classes (Main.ANSI_*) are on only at a terminal (24/11/2026); Fail2ban had its own
 * escape codes in a line of the service until 18/12/2026.
 *
 * <p>A line is read only outside the comments (a line that starts with "//" or "*" is skipped); a print in a string is
 * reported too, which is generous: no file of the panel has one.
 *
 * <p>Anywhere (it only reads files), from the repository's folder:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.TerminalPrintsTest
 */
public class TerminalPrintsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The classes that talk to the person at the terminal: their prints are their job. */
    static final Set<String> TERMINAL = Set.of("Main.java", "ConsoleCommands.java", "RootPartStart.java", "ServerSetup.java",
            "WebPartMain.java", "WorkPartMain.java");
    static final String TERMINAL_FOLDER = "org/daemoxcp/web/gui/";
    /** The prints kept on purpose outside those classes: a file, and the start of each print it may keep. */
    static final java.util.Map<String, List<String>> KEPT = java.util.Map.of(
            // A program of its own, started with the wrong arguments.
            "org/daemoxcp/web/system/FtpSignIn.java", List.of("System.err.println(\"usage: FtpSignIn"),
            "org/daemoxcp/web/system/SiteFilesWorker.java", List.of("System.out.print(r);"),
            "org/daemoxcp/web/system/StartWork.java", List.of("System.out.println(OVER);"),
            // The menu's log not writable: the lines go to the terminal, or nowhere.
            "org/daemoxcp/web/util/MenuLog.java", List.of("if (record.getLevel().intValue() < Level.WARNING.intValue()) System.err.print(text)"));

    /**
     * A print to the terminal: System.out or System.err, and a stack trace printed there (printStackTrace() or
     * printStackTrace(System.err)). A stack trace written into a PrintWriter of the code's own is not a print: the log
     * format writes an exception's trace that way into its line (EnglishLogFormat, 21/12/2026).
     */
    static final Pattern PRINT = Pattern.compile("System\\s*\\.\\s*(out|err)\\s*\\.\\s*(print|println|printf|format)\\s*\\(|\\.printStackTrace\\s*\\(\\s*(\\)|System\\s*\\.)");

    /** Lanterna's own wait looks for a key a thousand times a second: 6 % of a processor for a menu left open (29/12/2026). */
    static final Pattern WAIT = Pattern.compile("\\.(addWindowAndWait|waitUntilClosed|waitForWindowToClose)\\(");

    /** The lines of a source that print, each as "line: text". */
    static List<String> prints(String source) {
        List<String> out = new ArrayList<>();
        String[] lines = source.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) continue;
            if (PRINT.matcher(t).find()) out.add((i + 1) + ": " + t);
        }
        return out;
    }

    /**
     * The lines of a source with a terminal's escape code, ESC as Java writes it (\\u001B), each as "line: text". A shell
     * script's own text in a Java string is the script's (NginxScript's comment on "\\033" says why it prints plain text).
     */
    static List<String> escapes(String source) {
        List<String> out = new ArrayList<>();
        String[] lines = source.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) continue;
            if (t.contains("\\u001B") || t.contains("\\u001b")) out.add((i + 1) + ": " + t);
        }
        return out;
    }

    static boolean terminal(Path p) {
        String s = p.toString().replace('\\', '/');
        return TERMINAL.contains(p.getFileName().toString()) && s.contains("org/daemoxcp/web/" + p.getFileName())
                || s.contains(TERMINAL_FOLDER);
    }

    public static void main(String[] a) throws Exception {
        System.out.println("== 1. The check can fail");
        check("a logger: nothing", prints("class A {\n  void f() { LOGGER.warning(\"x\"); }\n}\n").isEmpty());
        check("System.out.println: found with its line",
                prints("class A {\n  void f() {\n    System.out.println(\"x\");\n  }\n}\n").equals(List.of("3: System.out.println(\"x\");")));
        check("System.err.print, printf and a stack trace: found", prints("class A {\nSystem.err.print(1);\n"
                + "System.out.printf(\"%s\", 1);\ne.printStackTrace();\n}\n").size() == 3);
        check("a stack trace printed to System.err: found; one written into a writer of the code's own: not a print",
                prints("class A {\ne.printStackTrace(System.err);\ne.printStackTrace( System.out );\ne.printStackTrace(out);\n}\n")
                        .equals(List.of("2: e.printStackTrace(System.err);", "3: e.printStackTrace( System.out );")));
        check("an escape code in a string: found", escapes("class A {\n  String s = \"\\u001B[33mx\";\n}\n").size() == 1
                && escapes("class A {\n  // \\u001B[33m\n}\n").isEmpty());
        check("in a comment: not a print", prints("class A {\n// System.out.println(1);\n * System.err.println(2);\n}\n").isEmpty());
        check("the terminal's classes are only those", terminal(Path.of("src/main/java/org/daemoxcp/web/Main.java"))
                && terminal(Path.of("src/main/java/org/daemoxcp/web/gui/ModifyData.java"))
                && !terminal(Path.of("src/main/java/org/daemoxcp/web/system/Main.java"))
                && !terminal(Path.of("src/main/java/org/daemoxcp/web/webserver/SSLWebServer.java")));

        System.out.println("\n== 2. The panel's sources");
        Path root = Path.of("src/main/java");
        if (!Files.isDirectory(root)) {
            System.out.println("  run it from the repository's folder");
            System.exit(2);
        }
        List<String> waits = new ArrayList<>();
        List<String> found = new ArrayList<>(), colored = new ArrayList<>();
        java.util.Set<String> keptSeen = new java.util.HashSet<>();
        int read = 0;
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                read++;
                if (WAIT.matcher(Files.readString(p, StandardCharsets.UTF_8)).find()) waits.add(root.relativize(p).toString());
                if (terminal(p)) continue;
                String name = root.relativize(p).toString().replace('\\', '/');
                for (String hit : escapes(Files.readString(p, StandardCharsets.UTF_8))) colored.add(name + ":" + hit);
                List<String> kept = KEPT.getOrDefault(name, List.of());
                for (String hit : prints(Files.readString(p, StandardCharsets.UTF_8))) {
                    String text = hit.substring(hit.indexOf(": ") + 2);
                    if (kept.stream().anyMatch(text::startsWith)) keptSeen.add(name + " " + kept.stream().filter(text::startsWith).findFirst().get());
                    else found.add(name + ":" + hit);
                }
            }
        }
        found.forEach(f -> System.out.println("    " + f));
        check(read + " sources read, outside the terminal's classes no print (" + found.size() + ")", read > 200 && found.isEmpty());
        colored.forEach(f -> System.out.println("    " + f));
        check("  outside the terminal's classes no escape code of a color (" + colored.size() + ")", colored.isEmpty());
        check("  every window waits with Page.open: Lanterna's own wait keeps the processor busy " + waits,
                waits.isEmpty() && WAIT.matcher("gui.addWindowAndWait(w);").find() && WAIT.matcher("w.waitUntilClosed();").find());
        int keptCount = KEPT.values().stream().mapToInt(List::size).sum();
        check("  the prints kept on purpose are still there (" + keptSeen.size() + " of " + keptCount + ")", keptSeen.size() == keptCount);

        System.out.println("\n== 3. The terminal's colors");
        if (System.console() != null && System.console().isTerminal()) {
            System.out.println("  (run at a terminal: the colors are on, nothing to check)");
        } else {
            check("not at a terminal (this test's output goes to a file): no escape code", Main.ANSI_RESET.isEmpty()
                    && Main.ANSI_RED.isEmpty() && Main.ANSI_GREEN.isEmpty() && Main.ANSI_YELLOW.isEmpty());
        }

        System.out.println("\n" + (failed == 0 ? "ALL OK" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
