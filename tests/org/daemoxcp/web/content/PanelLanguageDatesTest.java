package org.daemoxcp.web.content;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dates, times and numbers in the pages are written in the panel's language, never the browser's (21/12/2026: with an
 * English browser and the panel in Italian a certificate ending on 1 December read "12/1/2027", 12 January to an
 * Italian; the databases page wrote the same kind of date as "2027-12-21"). The pages call panelDate, panelDateTime,
 * panelTime and panelNumber (panel.js), which pass the panel's language.
 *
 * <ol>
 *   <li>No script of the pages calls toLocaleString, toLocaleDateString or toLocaleTimeString without a language: that
 *       is the browser's. Nor does it cut a moment of the server's (a name ending in _at) to its first characters:
 *       "2026-12-21 15:43" is no language's (the account's passkeys and the Cloudflare accounts, until 21/12/2026).</li>
 *   <li>panel.js has the four helpers, and they pass the panel's language.</li>
 *   <li>The check fails where it should: a planted call without a language is found, one with it is not.</li>
 * </ol>
 *
 * Usage (from the project root):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PanelLanguageDatesTest
 */
public class PanelLanguageDatesTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** A call with nothing between the brackets: the browser's language. */
    static final Pattern BROWSER_LANGUAGE = Pattern.compile("\\.toLocale(?:Date|Time)?String\\(\\s*\\)");

    /** A moment of the server's (created_at, verified_at...) cut to its date or its minutes, as it came. */
    static final Pattern RAW_MOMENT = Pattern.compile("_at\\)?\\s*\\.(?:slice|substring|substr)\\(\\s*0\\s*,\\s*1[0-9]\\s*\\)");

    static List<String> browserLanguageCalls(String name, String text) {
        List<String> found = new ArrayList<>();
        for (Pattern p : List.of(BROWSER_LANGUAGE, RAW_MOMENT)) {
            Matcher m = p.matcher(text);
            while (m.find()) found.add(name + ":" + (text.substring(0, m.start()).split("\n", -1).length));
        }
        return found;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. No call in the browser's language ==");
        Path assets = Path.of("src/main/resources/assets");
        List<String> found = new ArrayList<>();
        int scripts = 0;
        try (var files = Files.walk(assets)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".js")).sorted().toList()) {
                scripts++;
                found.addAll(browserLanguageCalls(assets.relativize(f).toString(), Files.readString(f, StandardCharsets.UTF_8)));
            }
        }
        check(scripts + " scripts of the pages read", scripts > 25);
        check("none formats a date, a time or a number in the browser's language" + (found.isEmpty() ? "" : ": " + found), found.isEmpty());

        System.out.println("\n== 2. The helpers ==");
        String panel = Files.readString(assets.resolve("panel.js"), StandardCharsets.UTF_8);
        for (String helper : List.of("panelLang", "panelDate", "panelDateTime", "panelTime", "panelNumber"))
            check("panel.js has " + helper, panel.contains("function " + helper + "("));
        check("  panelLang is the panel's language (window.I18N_LANG)", panel.contains("function panelLang() { return window.I18N_LANG"));
        check("  each formats with it", panel.contains("toLocaleDateString(panelLang()") && panel.contains("toLocaleString(panelLang()")
                && panel.contains("toLocaleTimeString(panelLang())") && panel.contains("Number(n).toLocaleString(panelLang()"));

        System.out.println("\n== 3. The check fails where it should ==");
        check("a call without a language is found", browserLanguageCalls("x.js", "a\nconst w = d.toLocaleString();\n").equals(List.of("x.js:2"))
                && browserLanguageCalls("x.js", "d.toLocaleDateString( )").size() == 1 && browserLanguageCalls("x.js", "d.toLocaleTimeString()").size() == 1);
        check("one with the panel's language is not", browserLanguageCalls("x.js", "d.toLocaleString(panelLang(), { dateStyle: 'medium' })").isEmpty());
        check("a moment of the server's cut as it came is found",
                browserLanguageCalls("x.js", "{ date: pk.created_at.slice(0, 10) }").equals(List.of("x.js:1"))
                && browserLanguageCalls("x.js", "a\nb\nString(a.verified_at).substring(0, 16)").equals(List.of("x.js:3")));
        check("  the same moment through the helpers is not, nor a list cut to ten",
                browserLanguageCalls("x.js", "panelDate(pk.created_at) + panelDateTime(a.verified_at) + jobs.slice(0, 10)").isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
