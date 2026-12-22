package org.daemoxcp.web.i18n;

import org.json.JSONObject;

import java.util.Map;

/**
 * A text in every language of the panel (Translated), as a site's last request to Let's Encrypt keeps its reason:
 *
 *  1. Made: a text of the panel's in each language, its values said in the same language (a value itself a Translated);
 *     words from elsewhere the same in each; a code that translates run once in each language, and the current
 *     language of before put back after.
 *  2. Read: in a language, in the fallback language for one it does not have, in the current one, in English for logs.
 *  3. Kept and read back: the same texts; a plain string (as kept before) is words; nothing, junk, or languages the
 *     panel does not have read as nothing.
 *
 * Usage (from the project root):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.i18n.TranslatedTest
 */
public class TranslatedTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) {
        System.out.println("== 1. Made ==");
        Translated t = Translated.of("server.acme.noZone", Map.of("name", "a.example.org"));
        check("a text of the panel's in each language (" + t.in("it") + " | " + t.in("en") + ")",
                t.in("it").equals(I18n.t("it", "server.acme.noZone", Map.of("name", "a.example.org")))
                        && t.in("en").equals(I18n.t("en", "server.acme.noZone", Map.of("name", "a.example.org"))) && !t.in("it").equals(t.in("en")));
        Translated inner = Translated.of("server.acme.why.exit", Map.of("code", 3));
        Translated outer = Translated.of("server.acme.why.leNotIssued", Map.of("why", inner, "said", " (x)"));
        check("a value that is itself translated: said in the same language (" + outer.in("it") + ")",
                outer.in("it").equals(I18n.t("it", "server.acme.why.leNotIssued", Map.of("why", I18n.t("it", "server.acme.why.exit", Map.of("code", 3)), "said", " (x)")))
                        && outer.in("en").equals("Let's Encrypt did not issue the certificate: acme.sh ended with 3 (x)"));
        Translated w = Translated.words("Invalid API Token");
        check("words from elsewhere: the same in each language", w.in("it").equals("Invalid API Token") && w.in("en").equals("Invalid API Token")
                && Translated.words(null).in("en").isEmpty());
        I18n.setCurrent("en");
        Translated each = Translated.each(() -> I18n.tr("server.cfw.error", Map.of("kind", "IOException")));
        String after = I18n.current();
        I18n.clearCurrent();
        check("a code that translates: run once in each language (" + each.in("it") + " | " + each.in("en") + "), the current language put back ("
                + after + ")", each.in("it").equals(I18n.t("it", "server.cfw.error", Map.of("kind", "IOException")))
                && each.in("en").equals(I18n.t("en", "server.cfw.error", Map.of("kind", "IOException"))) && "en".equals(after));
        String none = I18n.inLanguage("en", () -> I18n.current());
        check("  no current language before: none after (" + I18n.current() + " outside, " + none + " inside)",
                "en".equals(none) && I18n.current().equals(I18n.SOURCE_LANGUAGE));
        check("  nothing said: nothing", Translated.each(() -> null) == null);

        System.out.println("\n== 2. Read ==");
        I18n.setCurrent("en");
        String here = t.here();
        I18n.clearCurrent();
        check("in the current language (" + here + "), English for the logs", here.equals(t.in("en")) && t.english().equals(t.in("en"))
                && t.toString().equals(t.in("en")) && t.here().equals(t.in("it")));
        check("a language it does not have: the fallback one", t.in("xx").equals(t.in(I18n.FALLBACK_LANGUAGE)) && t.in(null).equals(t.in(I18n.FALLBACK_LANGUAGE)));
        Translated mapped = t.map(s -> s + "!");
        check("changed the same way in each language", mapped.in("it").equals(t.in("it") + "!") && mapped.in("en").equals(t.in("en") + "!"));

        System.out.println("\n== 3. Kept and read back ==");
        JSONObject kept = outer.json();
        check("kept as each language's text (" + kept + ")", kept.length() == I18n.LANGUAGES.size() && kept.getString("it").equals(outer.in("it")));
        check("  read back: the same", outer.equals(Translated.kept(new JSONObject(kept.toString()))) && outer.hashCode() == Translated.kept(kept).hashCode());
        check("a plain string, as kept before: words", Translated.words("old reason").equals(Translated.kept("old reason")));
        check("nothing, junk, or only languages the panel does not have: nothing", Translated.kept(null) == null && Translated.kept("") == null
                && Translated.kept(new JSONObject()) == null && Translated.kept(42) == null && Translated.kept(new JSONObject().put("xx", "a")) == null
                && Translated.kept(new JSONObject().put("it", 5)) == null);
        Translated partial = Translated.kept(new JSONObject().put("en", "only English"));
        check("  one language only: that one for every reader", partial != null && partial.in("it").equals("only English") && partial.in("en").equals("only English"));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
