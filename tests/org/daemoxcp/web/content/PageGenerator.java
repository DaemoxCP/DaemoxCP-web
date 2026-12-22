package org.daemoxcp.web.content;

import org.daemoxcp.web.i18n.I18n;

import java.io.*;
import java.lang.reflect.Method;
import java.util.Set;

/**
 * Generates EVERY panel page on disk, so that their JavaScript can be checked with a parser
 * and they can be tried in the browser.
 *
 * Why it exists. The pages are HTML and JavaScript inside Java text blocks, where the
 * backslash-n sequence is a JAVA escape: written single it becomes a REAL newline and breaks
 * the JavaScript string. The browser's parser stops there and the WHOLE script block is not
 * executed — the page is left with all the indicators spinning, and it looks like the calls
 * never finish while they have not even started.
 *
 * The Java compiler does not see this: for it, it is a valid string. A JavaScript parser is
 * needed on the result, and that is what this class makes possible.
 *
 * Every page comes out already complete as the server sends it, with all the services
 * installed: the frame (Layout) and the texts, in Italian (name.html) and in English
 * (name.en.html). Only {{CSRF_TOKEN}} is left, which the browser tests replace by themselves.
 * In i18n/ there are the two dictionaries of the scripts, to be served as /i18n/it.js and
 * /i18n/en.js.
 *
 * Usage:
 *   javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java
 *   java  -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator /tmp/pages
 *   then the script blocks are extracted and passed to "node --check" (see README.md).
 */
public class PageGenerator {

    static final Set<String> ALL_SERVICES = Set.of("nginx", "php", "mysql", "kafka");
    /** The pages as a superadmin sees them: every menu item. */
    static final Layout.Viewer SUPERADMIN = new Layout.Viewer("admin", "superadmin",
            org.daemoxcp.web.security.AuthStore.permissionsOf("superadmin"));

    public static void main(String[] a) throws Exception {
        File folder = new File(a[0]);
        new File(folder, "i18n").mkdirs();
        for (String lang : I18n.LANGUAGES) write(new File(folder, "i18n/" + lang + ".js"), I18n.script(lang));
        int done = 0, skipped = 0;
        for (Method m : PanelContent.class.getDeclaredMethods()) {
            String n = m.getName();
            if (!n.startsWith("get") || !n.endsWith("Html")) continue;
            if (m.getParameterCount() != 0) continue;
            try {
                String html = String.valueOf(m.invoke(null));
                String name = n.substring(3, n.length() - 4).toLowerCase();
                for (String lang : I18n.LANGUAGES) {
                    String ready = I18n.render(Layout.expand(html, lang, ALL_SERVICES, SUPERADMIN), lang);
                    write(new File(folder, name + (lang.equals("it") ? "" : "." + lang) + ".html"), ready);
                }
                System.out.println("  " + name + ".html  " + html.length());
                done++;
            } catch (Throwable t) {
                System.out.println("  SKIPPED " + n + ": " + t.getCause());
                skipped++;
            }
        }
        System.out.println("generated " + done + ", skipped " + skipped);
    }

    static void write(File f, String text) throws IOException {
        try (PrintWriter w = new PrintWriter(f, "UTF-8")) {
            w.print(text);
        }
    }
}
