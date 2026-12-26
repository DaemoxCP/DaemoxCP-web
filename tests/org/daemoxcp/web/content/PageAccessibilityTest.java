package org.daemoxcp.web.content;

import java.io.IOException;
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
 * What a screen reader needs from the pages' HTML, read in their sources (MAIL-PARITY.md stage 7, from DaemoxCP Mail's
 * pull request 287): a name for every button that is only an icon, a label for every field, a scope for every table
 * header, a name for every table, the name that opens a row of names and values as its header, buttons for actions and
 * links only to go somewhere, and every help text tied to its field. The icons themselves are PageLandmarksTest's.
 *
 * <p>Read here: the pages (src/main/resources/pages), the scripts (src/main/resources/assets, not the vendors'
 * libraries) and the HTML the Java builds (src/main/java). This panel builds most of its tables in its scripts, as
 * strings and with small helpers (cEl, branchEl, panelEl, createElement): a table or a header a helper makes gets its
 * name or its scope within the next three lines.
 *
 * <p>On 18/12/2026, before this rule: 62 of 127 table headers said nothing of what they head (and the 4 cron.js made),
 * 44 tables had no name, 41 labels were tied to nothing, about 30 rows opened with a bold label in a plain cell (and
 * every row of sysRow, 29 calls), 5 links to "#" ran a script, 6 buttons that are only an icon were named by a title
 * alone (a screen reader may not read it), and 5 help texts were heard by nobody.
 *
 * <p>Anywhere (it only reads files), from the project root:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageAccessibilityTest
 */
public class PageAccessibilityTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static int line(String text, int index) {
        int n = 1;
        for (int i = 0; i < index; i++) if (text.charAt(i) == '\n') n++;
        return n;
    }

    /**
     * A source as it is read here. A page: with the field and the card of a new password in it (Pages.newPassword), whose
     * id and label are the page's; in Pages.java that field, which has no page around it, is left out.
     */
    static String source(Path f) throws IOException {
        String text = Files.readString(f);
        if (f.toString().endsWith(".html"))
            return Pattern.compile("\\{\\{NEW_PASSWORD:([A-Za-z]+)\\}\\}").matcher(text.replace("{{NEW_PASSWORD_SAVED}}", Pages.newPasswordSaved()))
                    .replaceAll(m -> Matcher.quoteReplacement(Pages.newPassword(m.group(1))));
        if (!f.endsWith("content/Pages.java")) return text;
        int from = text.indexOf("static String newPassword("), to = text.indexOf("\n    }\n", from);
        if (from < 0 || to < 0) throw new IllegalStateException("Pages.newPassword is no more where it was");
        return text.substring(0, from) + text.substring(from, to).replaceAll("[^\n]", "") + text.substring(to);
    }

    /** A line that is a comment: "<table>" or "<th>" there is not one. */
    static boolean comment(String text, int at) {
        String start = text.substring(text.lastIndexOf('\n', at) + 1, at).trim();
        return start.startsWith("//") || start.startsWith("*") || start.startsWith("#");
    }

    /** The next three lines after (and with) the one holding {@code at}. */
    static String next(String text, int at) {
        String[] lines = text.split("\n", -1);
        int l = line(text, at);
        StringBuilder out = new StringBuilder();
        for (int i = l - 1; i < Math.min(lines.length, l + 3); i++) out.append(lines[i]).append('\n');
        return out.toString();
    }

    public static void main(String[] args) throws Exception {
        List<Path> pages = new ArrayList<>();
        try (Stream<Path> s = Files.list(Path.of("src/main/resources/pages"))) {
            s.filter(p -> p.toString().endsWith(".html")).sorted().forEach(pages::add);
        }
        try (Stream<Path> s = Files.walk(Path.of("src/main/resources/assets"))) {
            s.filter(p -> p.toString().endsWith(".js")).sorted().forEach(pages::add);
        }
        List<Path> all = new ArrayList<>(pages);
        try (Stream<Path> s = Files.walk(Path.of("src/main/java"))) {
            s.filter(p -> p.toString().endsWith(".java")).sorted().forEach(all::add);
        }
        System.out.println("== The sources (" + pages.size() + " page and script files, " + (all.size() - pages.size()) + " Java files) ==");
        check("at least 50 page and script files read", pages.size() >= 50);

        System.out.println("\n== Buttons that are only an icon ==");
        int iconButtons = 0;
        List<String> unnamed = new ArrayList<>();
        Pattern button = Pattern.compile("<button\\b([^>]*)>(.*?)</button>", Pattern.DOTALL);
        for (Path f : all) {
            String text = source(f);
            Matcher m = button.matcher(text);
            while (m.find()) {
                String rest = m.group(2).replaceAll("<i [^>]*></i>", "").replaceAll("\\\\\"", "\"")
                        .replaceAll("'\\s*\\+\\s*'|\"\\s*\\+\\s*\"|\\\\n|\\s+", "");
                if (!rest.isEmpty() && !rest.equals("''") && !rest.equals("\"\"")) continue;
                iconButtons++;
                if (!m.group(1).contains("aria-label")) unnamed.add(f.getFileName() + ":" + line(text, m.start()));
            }
        }
        check("at least " + MIN_ICON_BUTTONS + " found (" + iconButtons + ")", iconButtons >= MIN_ICON_BUTTONS);
        check("each has an aria-label (a title alone may not be read)" + (unnamed.isEmpty() ? "" : ": " + unnamed), unnamed.isEmpty());

        System.out.println("\n== Fields ==");
        Set<String> labelled = new HashSet<>();
        Pattern labelFor = Pattern.compile("<label[^>]*\\bfor=\\\\?\"([^\"\\\\]+)\\\\?\"|htmlFor\\s*=\\s*'([^']+)'");
        for (Path f : all) {
            Matcher m = labelFor.matcher(source(f));
            while (m.find()) labelled.add(m.group(1) != null ? m.group(1) : m.group(2));
        }
        Pattern field = Pattern.compile("<(input|select|textarea)\\b([^>]*)>");
        Pattern type = Pattern.compile("type=\\\\?\"([^\"\\\\]+)");
        Pattern id = Pattern.compile("\\bid=\\\\?\"([^\"\\\\]+)");
        int fields = 0;
        List<String> bareFields = new ArrayList<>();
        for (Path f : all) {
            String text = source(f);
            Matcher m = field.matcher(text);
            while (m.find()) {
                if (comment(text, m.start())) continue;
                String attrs = m.group(2);
                Matcher t = type.matcher(attrs);
                if (t.find() && List.of("hidden", "submit", "button", "reset").contains(t.group(1))) continue;
                // The input profiles' template (InputProfiles.template): copies of the attributes, never shown, never sent.
                if (attrs.contains("data-profile=")) continue;
                fields++;
                if (attrs.contains("aria-label") || attrs.contains("aria-labelledby")) continue;
                Matcher i = id.matcher(attrs);
                // An id written by a script (' + x + ' or ${x}): its label is made the same way, read below.
                if (i.find() && (labelled.contains(i.group(1)) || i.group(1).contains("'") || i.group(1).contains("${"))) continue;
                // Inside its label: the label has words of its own (a switch drawn inside an empty label has none).
                String back = text.substring(Math.max(0, m.start() - 400), m.start());
                int open = back.lastIndexOf("<label");
                if (open > back.lastIndexOf("</label>")) {
                    int close = text.indexOf("</label>", m.end());
                    String inside = back.substring(open) + (close < 0 ? "" : text.substring(m.end(), close));
                    if (!inside.replaceAll("<[^>]*>", "").replaceAll("\\\\n|\\s", "").isEmpty()) continue;
                }
                bareFields.add(f.getFileName() + ":" + line(text, m.start()));
            }
        }
        // A field a script makes (cEl('input'), createElement('select')...) gets a label for it or its own name.
        Pattern madeField = Pattern.compile("createElement\\(['\"](input|select|textarea)['\"]\\)|\\w+El\\(['\"](input|select|textarea)['\"]");
        for (Path f : pages) {
            String text = source(f);
            Matcher m = madeField.matcher(text);
            while (m.find()) {
                fields++;
                String around = text.substring(Math.max(0, m.start() - 400), Math.min(text.length(), m.end() + 400));
                if (!around.contains("htmlFor") && !around.contains("aria-label") && !around.contains("'type', 'hidden'")
                        && !around.contains("type = 'hidden'"))
                    bareFields.add(f.getFileName() + ":" + line(text, m.start()) + " (made)");
            }
        }
        check("at least " + MIN_FIELDS + " fields found (" + fields + ")", fields >= MIN_FIELDS);
        check("each has a label" + (bareFields.isEmpty() ? "" : ": " + bareFields), bareFields.isEmpty());
        List<String> lostLabels = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Path f : all) {
            Matcher i = Pattern.compile("\\bid=\\\\?\"([^\"\\\\]+)|\\.id\\s*=\\s*'([^']+)'").matcher(source(f));
            while (i.find()) ids.add(i.group(1) != null ? i.group(1) : i.group(2));
        }
        for (String target : labelled)
            if (!target.contains("'") && !target.contains("${") && !target.contains("{{") && !ids.contains(target)) lostLabels.add(target);
        check("each label for names a field that is there" + (lostLabels.isEmpty() ? "" : ": " + lostLabels), lostLabels.isEmpty());

        System.out.println("\n== Table headers ==");
        int headers = 0;
        List<String> noScope = new ArrayList<>();
        Pattern th = Pattern.compile("<th\\b([^>]*)>");
        Pattern madeTh = Pattern.compile("createElement\\(['\"]th['\"]\\)|\\w+El\\(['\"]th['\"]");
        for (Path f : all) {
            String text = source(f);
            Matcher m = th.matcher(text);
            while (m.find()) {
                if (comment(text, m.start())) continue;
                headers++;
                if (!m.group(1).contains("scope=")) noScope.add(f.getFileName() + ":" + line(text, m.start()));
            }
            Matcher made = madeTh.matcher(text);
            while (made.find()) {
                headers++;
                if (!next(text, made.start()).contains("scope")) noScope.add(f.getFileName() + ":" + line(text, made.start()) + " (made)");
            }
        }
        check("at least " + MIN_HEADERS + " found (" + headers + ")", headers >= MIN_HEADERS);
        check("each says what it heads (scope: col or row)" + (noScope.isEmpty() ? "" : ": " + noScope), noScope.isEmpty());

        // A table's name: a caption as its first child (right after the tag, maybe across a string's ' + ' or " + "),
        // or an aria-label or aria-labelledby on the tag.
        System.out.println("\n== Tables ==");
        int tables = 0;
        List<String> noCaption = new ArrayList<>();
        Pattern table = Pattern.compile("<table\\b([^>]*)>");
        Pattern madeTable = Pattern.compile("createElement\\(['\"]table['\"]\\)|\\w+El\\(['\"]table['\"]");
        for (Path f : all) {
            String text = source(f);
            Matcher m = table.matcher(text);
            while (m.find()) {
                String tag = m.group(1).replace("\\\"", "\"");
                if (tag.contains("role=\"presentation\"") || comment(text, m.start())) continue;
                tables++;
                String after = text.substring(m.end(), Math.min(text.length(), m.end() + 160));
                boolean named = after.replaceFirst("^(\\\\n|[\"'`]\\s*\\+\\s*[\"'`]|\\s)*", "").startsWith("<caption")
                        || tag.contains("aria-label=") || tag.contains("aria-labelledby=");
                if (!named) noCaption.add(f.getFileName() + ":" + line(text, m.start()));
            }
            Matcher made = madeTable.matcher(text);
            while (made.find()) {
                tables++;
                String n = next(text, made.start());
                if (!n.contains("'aria-label'") && !n.contains("createCaption(") && !n.contains("'aria-labelledby'") && !n.contains("'caption'"))
                    noCaption.add(f.getFileName() + ":" + line(text, made.start()) + " (made)");
            }
        }
        check("at least " + MIN_TABLES + " found (" + tables + ")", tables >= MIN_TABLES);
        check("each named by its caption (or aria-label)" + (noCaption.isEmpty() ? "" : ": " + noCaption), noCaption.isEmpty());

        // In a table of names and values the name opens the row in bold: that cell is the row's header, so a screen
        // reader says it with the value (th scope="row"), not a cell like the others.
        System.out.println("\n== Row headers ==");
        String label = "(?:[^<'`]|' \\+ [^<]*? \\+ '|\\$\\{[^}]*\\}|\\{\\{t:[\\w.]+\\}\\}|<i [^>]*></i>)*?";
        Pattern boldFirst = Pattern.compile("<tr[^>]*>(?:\\s|'\\s*\\+\\s*'|\\\\n)*(?:<td[^>]*><strong>" + label
                + "</strong></td>|<td class=\\\\?\"fw-bold\\\\?\"[^>]*>" + label + "</td>)");
        List<String> boldCells = new ArrayList<>();
        int rowHeaders = 0;
        for (Path f : all) {
            String text = source(f);
            Matcher m = boldFirst.matcher(text);
            while (m.find()) boldCells.add(f.getFileName() + ":" + line(text, m.start()));
            rowHeaders += text.split("<th scope=\\\\?\"row\\\\?\"", -1).length - 1;
        }
        check("at least " + MIN_ROW_HEADERS + " row headers written (" + rowHeaders + ")", rowHeaders >= MIN_ROW_HEADERS);
        check("no row opens with a bold label in a plain cell" + (boldCells.isEmpty() ? "" : ": " + boldCells), boldCells.isEmpty());

        // An action is a button, a link goes somewhere (r9): a link to "#" that runs a script is read as a link, is not
        // pressed by the space bar and, without its preventDefault, takes the page to its top.
        System.out.println("\n== Actions that are links ==");
        Pattern hashLink = Pattern.compile("href=\\\\?\"#\\\\?\"|<a\\b[^>]*\\bdata-action=");
        List<String> hashLinks = new ArrayList<>();
        for (Path f : all) {
            String text = source(f);
            Matcher m = hashLink.matcher(text);
            while (m.find()) if (!comment(text, m.start())) hashLinks.add(f.getFileName() + ":" + line(text, m.start()));
        }
        check("no link to \"#\" and no link with an action: a button" + (hashLinks.isEmpty() ? "" : ": " + hashLinks), hashLinks.isEmpty());

        // A field's help text (class form-text) is read with the field only if the field names it in aria-describedby:
        // without, a screen reader that reaches the field never hears it.
        System.out.println("\n== Help texts ==");
        Pattern help = Pattern.compile("<(?:div|small|p|span)\\b[^>]*\\bclass=\\\\?\"[^\"\\\\]*\\bform-text\\b[^>]*>");
        Pattern idOf = Pattern.compile("\\bid=\\\\?\"([\\w-]+)");
        StringBuilder described = new StringBuilder();
        for (Path f : all) {
            Matcher d = Pattern.compile("aria-describedby=\\\\?\"([^\"\\\\]+)|'aria-describedby',\\s*'([^']+)'").matcher(source(f));
            while (d.find()) described.append(' ').append(d.group(1) != null ? d.group(1) : d.group(2)).append(' ');
        }
        int helps = 0;
        List<String> untied = new ArrayList<>();
        for (Path f : all) {
            String text = source(f);
            Matcher m = help.matcher(text);
            while (m.find()) {
                helps++;
                Matcher helpId = idOf.matcher(m.group());
                if (!helpId.find() || !described.toString().contains(" " + helpId.group(1) + " "))
                    untied.add(f.getFileName() + ":" + line(text, m.start()));
            }
        }
        check("at least " + MIN_HELPS + " found (" + helps + ")", helps >= MIN_HELPS);
        check("each tied to its field by aria-describedby" + (untied.isEmpty() ? "" : ": " + untied), untied.isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /**
     * Floors, measured on 18/12/2026 (75 buttons that are only an icon, 206 fields, 189 table headers, 57 tables, 61 row
     * headers, 17 help texts): they say that the sources were read, not how many there must be. 47 tables on 21/12/2026:
     * the Updates page's old System state, maintenance and package window went with the "Update the server" card.
     */
    static final int MIN_ICON_BUTTONS = 60, MIN_FIELDS = 180, MIN_HEADERS = 160, MIN_TABLES = 40, MIN_ROW_HEADERS = 50, MIN_HELPS = 15;
}
