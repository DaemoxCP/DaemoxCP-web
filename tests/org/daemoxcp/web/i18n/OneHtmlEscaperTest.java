package org.daemoxcp.web.i18n;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The pages escape text for HTML with one function, escHtml, the one I18n gives every page with t() (MAIL-PARITY.md
 * stage 6, as DaemoxCP Mail's pull request 285). On 18/12/2026 the pages had ten helpers of their own under six names
 * (esc, escapeHtml, escF, certEscape, admEsc, and panel.js's q): five of them read a text node back as innerHTML, which
 * leaves the quotes as they are, so a value in an attribute could close it (the PHP page put the host's PHP version in
 * data-version that way); escHtml itself wrote "null" for null.
 *
 * <p>Read here, in src/main/resources/assets and src/main/resources/pages (at least 50 files, or the test fails): no
 * function that escapes HTML by itself (a text node read back as innerHTML, or "&amp;" put by hand), and none of the old
 * names called. An action is a name in data-action (or data-on-change...), its values in data- attributes read with
 * element.dataset: no action's text takes arguments. And escHtml itself, in I18n's T_FUNCTIONS, by its text: the five
 * characters, the ampersand first, null and undefined as no text.
 *
 * <p>The Java side had three as well: I18n.escapeHtml, SecurityUtils.escapeHtml (null for null) and InputProfiles' own
 * (without the apostrophe). Read in src/main/java: no escaping by hand outside I18n. And I18n.escapeHtml is run.
 *
 * <p>Anywhere (it only reads files), from the project root:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.i18n.OneHtmlEscaperTest
 */
public class OneHtmlEscaperTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** A helper of a page's own: a text node read back as HTML, or the ampersand replaced by hand. */
    static final Pattern OWN_ESCAPER = Pattern.compile("\\.textContent\\s*=[^;]*;\\s*return\\s+[\\w$]+\\.innerHTML"
            + "|replace\\(/&/g,\\s*['\"]&amp;['\"]\\)");
    /** The names of the helpers that are gone, called or passed as a value (.map(esc)). */
    static final Pattern OLD_NAMES = Pattern.compile("(?<![\\w$.])(esc|escapeHtml|escF|certEscape|admEsc)\\s*[(),]");
    /** An action's text with arguments: data-action="f('...')". The attribute is HTML, decoded before it is read. */
    static final Pattern ACTION_WITH_ARGUMENTS = Pattern.compile("data-(?:action|on-[a-z]+)=\\\\?\"[A-Za-z0-9_$]*\\(");

    public static void main(String[] args) throws Exception {
        List<Path> files = new ArrayList<>();
        for (String dir : List.of("src/main/resources/assets", "src/main/resources/pages")) {
            try (Stream<Path> s = Files.walk(Path.of(dir))) {
                s.filter(p -> (p.toString().endsWith(".js") || p.toString().endsWith(".html")) && !p.toString().contains("/vendor/"))
                        .sorted().forEach(files::add);
            }
        }
        System.out.println("== The pages and their scripts (" + files.size() + " files) ==");
        check("at least 50 files read (a folder moved would leave nothing to read)", files.size() >= 50);
        List<String> own = new ArrayList<>(), old = new ArrayList<>(), actions = new ArrayList<>();
        for (Path f : files) {
            String text = Files.readString(f);
            Matcher m = OWN_ESCAPER.matcher(text);
            while (m.find()) own.add(f.getFileName() + ":" + line(text, m.start()));
            m = OLD_NAMES.matcher(text);
            while (m.find()) old.add(f.getFileName() + ":" + line(text, m.start()) + " " + m.group(1));
            m = ACTION_WITH_ARGUMENTS.matcher(text);
            while (m.find()) actions.add(f.getFileName() + ":" + line(text, m.start()));
        }
        check("no page escapes HTML with a function of its own" + (own.isEmpty() ? "" : ": " + own), own.isEmpty());
        check("no page uses an escaper that is gone" + (old.isEmpty() ? "" : ": " + old), old.isEmpty());
        check("no action takes arguments in its text (its values in data- attributes)"
                + (actions.isEmpty() ? "" : ": " + actions), actions.isEmpty());

        System.out.println("\n== escHtml, the one every page has ==");
        String i18n = Files.readString(Path.of("src/main/java/org/daemoxcp/web/i18n/I18n.java"));
        int at = i18n.indexOf("function escHtml(text)");
        String body = at < 0 ? "" : i18n.substring(at, i18n.indexOf("}", at));
        check("I18n's T_FUNCTIONS has it", at >= 0);
        check("null and undefined are no text", body.contains("text == null ? '' : text"));
        for (String[] c : new String[][] {{"&", "&amp;"}, {"<", "&lt;"}, {">", "&gt;"}, {"\"", "&quot;"}, {"'", "&#39;"}})
            check(c[0] + " becomes " + c[1], body.contains(c[1]));
        check("the ampersand first (or the others would be escaped twice)",
                body.indexOf("&amp;") >= 0 && body.indexOf("&amp;") < body.indexOf("&lt;"));

        System.out.println("\n== The Java side ==");
        List<Path> javas = new ArrayList<>();
        try (Stream<Path> s = Files.walk(Path.of("src/main/java"))) {
            s.filter(p -> p.toString().endsWith(".java")).sorted().forEach(javas::add);
        }
        check("at least 250 Java files read", javas.size() >= 250);
        Pattern byHand = Pattern.compile("replace\\(\"&\",\\s*\"&amp;\"\\)|append\\(\"&amp;\"\\)|\\bescapeHtml\\s*\\(String");
        List<String> java = new ArrayList<>();
        for (Path f : javas) {
            if (f.endsWith(Path.of("i18n", "I18n.java"))) continue;
            String text = Files.readString(f);
            Matcher m = byHand.matcher(text);
            while (m.find()) java.add(f.getFileName() + ":" + line(text, m.start()));
        }
        check("no Java escapes HTML by hand, or declares an escaper, outside I18n" + (java.isEmpty() ? "" : ": " + java), java.isEmpty());
        check("I18n.escapeHtml: the five characters", I18n.escapeHtml("a&b<c>d\"e'f").equals("a&amp;b&lt;c&gt;d&quot;e&#39;f"));
        String noText;
        try { noText = I18n.escapeHtml(null); } catch (RuntimeException e) { noText = e.toString(); }
        check("I18n.escapeHtml: null is no text (" + noText + ")", "".equals(noText));
        check("I18n.escapeHtml: \"&amp;\" escaped again, once", I18n.escapeHtml("&amp;").equals("&amp;amp;"));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static int line(String text, int index) {
        int n = 1;
        for (int i = 0; i < index; i++) if (text.charAt(i) == '\n') n++;
        return n;
    }
}
