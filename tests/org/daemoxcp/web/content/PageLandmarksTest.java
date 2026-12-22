package org.daemoxcp.web.content;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The pages' accessibility rules that the sources can keep by themselves (r9, EN 301 549): one {@code <main>} per
 * page, the skip link's target, and no {@code <div id="main">} left; every Font Awesome icon written in the pages, the
 * pages' scripts and the Java that draws HTML hidden from screen readers (aria-hidden), and a button or a link made of
 * an icon alone named by aria-label or title. Found on the clean install of 01/12/2026. Run from the project's folder.
 */
public class PageLandmarksTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static List<Path> files(String dir, String suffix) throws Exception {
        try (Stream<Path> s = Files.walk(Path.of(dir))) {
            return s.filter(p -> p.toString().endsWith(suffix)).sorted().toList();
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== The <main> landmark ==");
        List<String> noMain = new ArrayList<>(), divMain = new ArrayList<>();
        for (Path p : files("src/main/resources/pages", ".html")) {
            String s = Files.readString(p);
            int mains = s.split("<main\\b", -1).length - 1, closes = s.split("</main>", -1).length - 1;
            if (mains != 1 || closes != 1) noMain.add(p.getFileName() + " (" + mains + "/" + closes + ")");
            if (s.contains("<div id=\"main\"")) divMain.add(p.getFileName().toString());
        }
        check("every page has one <main> and closes it: " + (noMain.isEmpty() ? "all" : noMain), noMain.isEmpty());
        check("no <div id=\"main\"> left: " + divMain, divMain.isEmpty());
        String layout = Files.readString(Path.of("src/main/java/org/daemoxcp/web/content/Layout.java"));
        check("the skip link goes to #main", layout.contains("href=\"#main\""));

        System.out.println("\n== Icons ==");
        List<Path> all = new ArrayList<>(files("src/main/resources/pages", ".html"));
        all.addAll(files("src/main/resources/assets", ".js"));
        all.addAll(files("src/main/java", ".java"));
        Pattern icon = Pattern.compile("<i class=\\\\?\"fa[^>]*>");
        Pattern iconOnly = Pattern.compile("<(button|a)\\b([^>]*)>\\s*<i class=\"fa[^\"]*\"[^>]*></i>\\s*</\\1>");
        List<String> shown = new ArrayList<>(), unnamed = new ArrayList<>();
        int icons = 0;
        for (Path p : all) {
            String s = Files.readString(p);
            Matcher m = icon.matcher(s);
            while (m.find()) {
                icons++;
                if (!m.group().contains("aria-hidden")) shown.add(p.getFileName() + ": " + m.group());
            }
            Matcher b = iconOnly.matcher(s);
            while (b.find()) if (!b.group(2).contains("aria-label") && !b.group(2).contains("title=")) unnamed.add(p.getFileName() + ": " + b.group());
        }
        check(icons + " icons, each hidden from screen readers: " + (shown.isEmpty() ? "all" : shown.subList(0, Math.min(5, shown.size()))), shown.isEmpty() && icons > 500);
        check("every button or link of an icon alone named (aria-label or title): " + (unnamed.isEmpty() ? "all" : unnamed), unnamed.isEmpty());

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
