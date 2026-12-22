package org.daemoxcp.web.content;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The rules for a finger and for less motion (MAIL-PARITY.md stage 7, from DaemoxCP Mail's pull request 288), written
 * once in assets/touch-and-motion.css: under a finger (pointer: coarse) what is touched is at least 44 by 44 px and a
 * field's text 16 px; for who asked the system for less motion, no transition and no smooth scrolling. Every page links
 * the file (PageAssetsTest counts it in each page the panel builds, the sign-in page too). Every script that scrolls
 * with a behavior asks panelScrollBehavior(), which says 'auto' when the system asks for less motion: until 18/12/2026
 * the System page's scroll was smooth for everyone, the 191 small buttons were 31 px high under a finger, the fields'
 * text 14 px, and the cards' transitions ran for everyone. What the browser makes of them is measured on the panel of a
 * test machine by tests/touch-motion-browser-test.js.
 *
 * <p>Anywhere (it only reads), from the project root:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.TouchAndMotionTest
 */
public class TouchAndMotionTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static int line(String text, int at) {
        return (int) text.substring(0, at).chars().filter(c -> c == '\n').count() + 1;
    }

    public static void main(String[] args) throws Exception {
        Path file = Path.of("src/main/resources/assets/touch-and-motion.css");
        System.out.println("== The rules, written once ==");
        check("the rules are in " + file, Files.exists(file));
        String rules = Files.exists(file) ? Files.readString(file) : "";
        int coarse = rules.indexOf("@media (pointer: coarse)"), motion = rules.indexOf("@media (prefers-reduced-motion: reduce)");
        String finger = coarse < 0 ? "" : rules.substring(coarse, motion > coarse ? motion : rules.length());
        check("under a finger: buttons, .btn, fields, menu entries 44 px high", finger.contains("button, input[type=\"button\"]")
                && finger.contains(".btn { min-height: 44px; min-width: 44px;") && finger.contains(".form-control, .form-select, .form-range { min-height: 44px; }")
                && finger.contains(".sidebar-link, .nav-link, .dropdown-item { min-height: 44px;"));
        check("  a field's text 1rem (16 px), the small ones too", finger.contains(".form-control-sm, .form-select-sm") && finger.contains("{ font-size: 1rem; }"));
        check("  a file editor's own field (CodeMirror's, the one that takes the focus) 1rem too",
                finger.contains(".CodeMirror textarea { font-size: 1rem; }"));
        check("  a check box's label the target, 44 px high", finger.contains(".form-check .form-check-label { display: inline-block; min-height: 44px;"));
        String less = motion < 0 ? "" : rules.substring(motion);
        check("less motion asked: no transition, no smooth scrolling, for everything", less.contains("*, *::before, *::after {")
                && less.contains("transition: none !important;") && less.contains("scroll-behavior: auto !important;"));
        check("  the rules only under their media queries (nothing changes with a mouse and motion allowed)",
                rules.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?s)@media \\([^)]*\\) \\{(?:[^{}]*\\{[^{}]*\\})*\\s*\\}", "").isBlank());

        System.out.println("\n== Every page links them ==");
        String pages = Files.readString(Path.of("src/main/java/org/daemoxcp/web/content/Pages.java"));
        int head = pages.indexOf("static String head(String page)");
        int frame = pages.indexOf("Assets.url(\"frame.css\")", head), touch = pages.indexOf("Assets.url(\"touch-and-motion.css\")", head);
        check("the panel's pages: Pages.head links them, after the frame's styles (they win over them under a finger)",
                head > 0 && frame > head && touch > frame && touch < pages.indexOf("Assets.url(\"panel.js\")", head));
        String signIn = Files.readString(Path.of("src/main/resources/pages/sign-in.html"));
        check("  the sign-in page, with a head of its own: linked after the frame's styles", signIn.indexOf("{{ASSET:touch-and-motion.css}}")
                > signIn.indexOf("{{ASSET:frame.css}}") && signIn.contains("{{ASSET:frame.css}}"));
        String allPages = String.join("\n", generated());
        check("  every page file but the sign-in takes Pages.head ({{HEAD:...}})", !allPages.isEmpty() && !allPages.contains("MISSING"));

        System.out.println("\n== The scripts' scrolling ==");
        String panel = Files.readString(Path.of("src/main/resources/assets/panel.js"));
        int fn = panel.indexOf("function panelScrollBehavior()");
        check("panelScrollBehavior() in panel.js: 'auto' when less motion is asked, 'smooth' otherwise", fn >= 0
                && panel.indexOf("matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth'", fn) > fn);
        List<Path> scripts = new ArrayList<>();
        try (Stream<Path> s = Files.walk(Path.of("src/main/resources"))) {
            s.filter(p -> p.toString().matches(".*\\.(html|js)") && !p.toString().contains("/vendor/") && !p.toString().contains("/cm/")
                    && !p.toString().contains("/fa/")).sorted().forEach(scripts::add);
        }
        try (Stream<Path> s = Files.walk(Path.of("src/main/java"))) {
            s.filter(p -> p.toString().endsWith(".java")).sorted().forEach(scripts::add);
        }
        Pattern behavior = Pattern.compile("\\bbehavior\\s*:\\s*([^,}\\n]+)");
        int scrolls = 0;
        List<String> fixed = new ArrayList<>();
        for (Path f : scripts) {
            String text = Files.readString(f);
            Matcher m = behavior.matcher(text);
            while (m.find()) {
                // A comment that shows how to call it is not a scroll.
                int from = text.lastIndexOf('\n', m.start()) + 1;
                String lineStart = text.substring(from, m.start()).strip();
                if (lineStart.startsWith("//") || lineStart.startsWith("*")) continue;
                scrolls++;
                if (!m.group(1).trim().equals("panelScrollBehavior()"))
                    fixed.add(f.getFileName() + ":" + line(text, m.start()) + " " + m.group(1).trim());
            }
        }
        check("at least 1 scroll with a behavior found (" + scrolls + ")", scrolls >= 1);
        check("  each asks panelScrollBehavior()" + (fixed.isEmpty() ? "" : ": " + fixed), fixed.isEmpty());
        List<String> smooth = new ArrayList<>();
        try (Stream<Path> s = Files.walk(Path.of("src/main/resources/assets"))) {
            for (Path f : s.filter(p -> p.toString().endsWith(".css")).sorted().toList()) {
                String text = Files.readString(f);
                int at = text.indexOf("scroll-behavior: smooth");
                if (at >= 0) smooth.add(f.getFileName() + ":" + line(text, at));
            }
        }
        check("  no style scrolls smoothly for everyone" + (smooth.isEmpty() ? "" : ": " + smooth), smooth.isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /** Each page file's head: "{{HEAD:name}}" for those that take Pages.head, the sign-in page's own, "MISSING" otherwise. */
    static List<String> generated() throws Exception {
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(Path.of("src/main/resources/pages"))) {
            for (Path p : s.filter(f -> f.toString().endsWith(".html")).sorted().toList()) {
                String text = Files.readString(p);
                String name = p.getFileName().toString().replace(".html", "");
                if (name.equals("sign-in")) out.add(text.contains("{{ASSET:touch-and-motion.css}}") ? "sign-in" : "MISSING sign-in");
                else out.add(text.contains("{{HEAD:" + name + "}}") ? name : "MISSING " + name);
            }
        }
        return out;
    }
}
