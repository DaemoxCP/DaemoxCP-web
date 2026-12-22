package org.daemoxcp.web.content;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.daemoxcp.web.i18n.I18n;

/**
 * The outline of every page (MAIL-PARITY.md stage 7, from DaemoxCP Mail's pull request 286), as the panel sends it:
 * each PanelContent.get...Html() with its layout put in (Layout.expand: the menu and the panel's own dialogs), in
 * English, as a superadmin sees it with every service installed. It is what a screen reader lists and walks with its
 * heading keys. One h1, the page's title, and it comes first; then no level skipped on the way down (an h2 under the
 * h1, an h3 under an h2, never an h5 under an h2). A dialog is a context of its own: its title is an h2 (class
 * modal-title) and its other headings are h3 or below, without skipping either. A card's title is a heading too (class
 * card-heading, with the header's look): a header that says it in plain text is a title a screen reader cannot list.
 *
 * <p>Read in the HTML as written, hidden sections included (a collapsed guide, a dialog, a warning shown only when it
 * applies): a screen reader reads them once they are shown. On 18/12/2026, 25 of the 27 pages had no h1 (the title was
 * an h2, and three pages had no title at all: the first heading was a card's h5), 51 cards' titles were plain text in
 * their header, the headings went from h2 or h3 to h5 and h6, and the 27 dialogs' titles were h5. The headings the
 * scripts write once the page has loaded are measured in the browser (screen-reader-watch.js, in twenty browser tests,
 * and headings-browser-test.js on a test machine's panel).
 *
 * <p>Also read, in every page file, script and in the Java: every modal-title is an h2 (the panel's own dialogs, built
 * by Layout, included).
 *
 * <p>From the project's folder (it only reads):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageHeadingsTest
 */
public class PageHeadingsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    // Floors, measured on 18/12/2026 (27 pages, 263 headings, 104 dialogs; 30 dialog titles in the files; 62 card
    // headers with a heading): they only say that the pages were read, not how many there must be.
    static final int MIN_PAGES = 25, MIN_HEADINGS = 240, MIN_DIALOGS = 95, MIN_TITLES = 27, MIN_CARD_HEADINGS = 55;

    static final Set<String> VOID = Set.of("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta",
            "source", "track", "wbr");
    static final Pattern TAG = Pattern.compile("<(/?)([a-zA-Z][a-zA-Z0-9]*)\\b([^>]*)>");
    static final Pattern CLASS = Pattern.compile("\\bclass=\"([^\"]*)\"");
    static final Pattern ID = Pattern.compile("\\bid=\"([^\"]*)\"");

    record Heading(int level, String modal, boolean title, String text) {
        String show() { return "h" + level + " '" + text + "'"; }
    }

    /** The text without comments, scripts and styles, each replaced by spaces so the positions stay. */
    static String markup(String html) {
        StringBuilder out = new StringBuilder(html);
        Matcher m = Pattern.compile("(?s)<!--.*?-->|<script\\b.*?</script>|<style\\b.*?</style>").matcher(html);
        while (m.find()) for (int k = m.start(); k < m.end(); k++) out.setCharAt(k, ' ');
        return out.toString();
    }

    /** The headings of a page in the order written, each with the dialog it is in (null outside dialogs). */
    static List<Heading> headings(String html) {
        String text = markup(html);
        List<String[]> stack = new ArrayList<>(); // {tag, classes, id}
        List<Heading> out = new ArrayList<>();
        Matcher m = TAG.matcher(text);
        while (m.find()) {
            String tag = m.group(2).toLowerCase();
            if (m.group(1).isEmpty()) {
                if (VOID.contains(tag) || m.group(3).endsWith("/")) continue;
                Matcher c = CLASS.matcher(m.group(3)), i = ID.matcher(m.group(3));
                String classes = " " + (c.find() ? c.group(1) : "") + " ";
                if (tag.matches("h[1-6]")) {
                    String modal = null;
                    for (int k = stack.size() - 1; k >= 0 && modal == null; k--)
                        if (stack.get(k)[1].contains(" modal ")) modal = stack.get(k)[2];
                    int end = text.indexOf("</" + tag + ">", m.end());
                    String inner = end < 0 ? "" : text.substring(m.end(), end).replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
                    out.add(new Heading(tag.charAt(1) - '0', modal, classes.contains(" modal-title "),
                            inner.length() > 40 ? inner.substring(0, 40) : inner));
                }
                stack.add(new String[] {tag, classes, i.find() ? i.group(1) : "(no id)"});
            } else {
                for (int k = stack.size() - 1; k >= 0; k--) {
                    if (stack.get(k)[0].equals(tag)) {
                        stack.subList(k, stack.size()).clear();
                        break;
                    }
                }
            }
        }
        return out;
    }

    /**
     * The cards' headers whose title is not a heading, as "file:line 'text'"; counted in found[0] (headers with a
     * heading). A header that holds a heading (class card-heading, or a heading already there) is in order; one that
     * holds only an introduction in small print and buttons (the Server page's) has its section's heading above the card.
     */
    static List<String> plainHeaders(String file, String html, int[] found) {
        String text = markup(html);
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("<div\\b[^>]*\\bclass=\"card-header\\b[^\"]*\"[^>]*>").matcher(text);
        while (m.find()) {
            int depth = 1, at = m.end();
            Matcher t = TAG.matcher(text);
            t.region(at, text.length());
            while (depth > 0 && t.find()) {
                if (!t.group(2).equalsIgnoreCase("div")) continue;
                depth += t.group(1).isEmpty() ? 1 : -1;
                at = t.start();
            }
            String inside = text.substring(m.end(), at);
            if (inside.matches("(?s).*<h[1-6]\\b.*")) {
                found[0]++;
                continue;
            }
            if (inside.matches("(?s)\\s*<span class=\"small\">.*")) continue;
            String words = inside.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
            out.add(file + ":" + PageAccessibilityTest.line(html, m.start()) + " '"
                    + (words.length() > 30 ? words.substring(0, 30) : words) + "'");
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> pages = new TreeMap<>();
        for (Method method : PanelContent.class.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers()) && Modifier.isPublic(method.getModifiers())
                    && method.getParameterCount() == 0 && method.getName().matches("get\\w+Html")) {
                String html = String.valueOf(method.invoke(null));
                pages.put(method.getName(), I18n.render(Layout.expand(html, "en", PageGenerator.ALL_SERVICES,
                        PageGenerator.SUPERADMIN), "en"));
            }
        }
        System.out.println("== The outline of every page (" + pages.size() + " pages) ==");
        int total = 0, dialogs = 0;
        List<String> pagesProblems = new ArrayList<>();
        for (Map.Entry<String, String> page : pages.entrySet()) {
            List<Heading> all = headings(page.getValue());
            total += all.size();
            List<String> problems = new ArrayList<>();
            List<Heading> outside = all.stream().filter(h -> h.modal() == null).toList();
            long h1 = outside.stream().filter(h -> h.level() == 1).count();
            if (h1 != 1) problems.add(h1 + " h1");
            if (!outside.isEmpty() && outside.get(0).level() != 1) problems.add("first " + outside.get(0).show());
            for (int k = 1; k < outside.size(); k++)
                if (outside.get(k).level() > outside.get(k - 1).level() + 1)
                    problems.add("h" + outside.get(k - 1).level() + " then " + outside.get(k).show());
            List<String> modals = all.stream().map(Heading::modal).filter(x -> x != null).distinct().toList();
            dialogs += modals.size();
            for (String modal : modals) {
                List<Heading> in = all.stream().filter(h -> modal.equals(h.modal())).toList();
                if (in.get(0).level() != 2 || !in.get(0).title()) problems.add("dialog " + modal + ": title " + in.get(0).show());
                for (int k = 1; k < in.size(); k++)
                    if (in.get(k).level() < 3 || in.get(k).level() > in.get(k - 1).level() + 1)
                        problems.add("dialog " + modal + ": h" + in.get(k - 1).level() + " then " + in.get(k).show());
            }
            System.out.println(page.getKey() + ": " + outside.size() + " headings, " + modals.size() + " dialogs"
                    + (problems.isEmpty() ? "" : " -- " + problems));
            if (!problems.isEmpty()) pagesProblems.add(page.getKey());
        }
        check("at least " + MIN_PAGES + " pages, " + MIN_HEADINGS + " headings and " + MIN_DIALOGS + " dialogs read ("
                + pages.size() + ", " + total + ", " + dialogs + ")",
                pages.size() >= MIN_PAGES && total >= MIN_HEADINGS && dialogs >= MIN_DIALOGS);
        check("every page: one h1, first; no level skipped; each dialog's title an h2 and its headings below it"
                + (pagesProblems.isEmpty() ? "" : ": " + pagesProblems), pagesProblems.isEmpty());

        // A dialog's title is an h2 wherever it is written: a page, a script, the Java (Layout's own dialogs).
        System.out.println("\n== The dialogs' titles and the cards' headers, in every file ==");
        Pattern title = Pattern.compile("<(h[1-6]|div|span|p)\\b[^>]*\\bclass=\\\\?[\"'][^\"']*\\bmodal-title\\b");
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.walk(Path.of("src/main"))) {
            s.filter(p -> p.toString().matches(".*\\.(html|js|java)") && !p.toString().contains("/cm/")
                    && !p.getFileName().toString().endsWith(".min.js")).sorted().forEach(files::add);
        }
        int titles = 0;
        int[] cardHeadings = {0};
        List<String> notH2 = new ArrayList<>(), plain = new ArrayList<>();
        for (Path f : files) {
            String text = Files.readString(f);
            Matcher m = title.matcher(text);
            while (m.find()) {
                titles++;
                if (!m.group(1).equals("h2")) notH2.add(f.getFileName() + ":" + PageAccessibilityTest.line(text, m.start()) + " " + m.group(1));
            }
            if (f.toString().endsWith(".html")) plain.addAll(plainHeaders(f.getFileName().toString(), text, cardHeadings));
        }
        check("at least " + MIN_TITLES + " dialog titles found (" + titles + ")", titles >= MIN_TITLES);
        check("each an h2" + (notH2.isEmpty() ? "" : ": " + notH2), notH2.isEmpty());
        check("at least " + MIN_CARD_HEADINGS + " cards' headers with their title a heading (" + cardHeadings[0] + ")",
                cardHeadings[0] >= MIN_CARD_HEADINGS);
        check("no card's title in plain text in its header" + (plain.isEmpty() ? "" : ": " + plain), plain.isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
