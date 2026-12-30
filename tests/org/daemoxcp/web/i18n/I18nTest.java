package org.daemoxcp.web.i18n;

import org.daemoxcp.web.content.Layout;
import org.daemoxcp.web.content.PanelContent;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The interface languages (I18n) and the page frame (Layout).
 *
 * The language files: they are read without problems, they have the same keys, no empty text,
 * the same {values} in Italian and in English. The pages: every {{t:key}} and every t('key')
 * of the scripts exists in both languages, no {{t:...}} inside a script (there it would not be
 * HTML), and once the page is completed no placeholder is left. The language of a request:
 * Accept-Language with the weights, the cookie, the saved choice. The frame: the entries of
 * services not installed are not there, nor are the empty sections, and the page you are on
 * is marked.
 */
public class I18nTest {

    static int failed = 0;

    static final Layout.Viewer SUPERADMIN = viewer("boss", "superadmin");

    static Layout.Viewer viewer(String name, String role) {
        return new Layout.Viewer(name, role, org.daemoxcp.web.security.AuthStore.permissionsOf(role));
    }

    /** The words that Italian writes like English (names and terms): a text that is the same in both holds no other. */
    static final Set<String> SAME_WORDS = Set.of(("account admin all anti antispam antivirus area auto backup blacklist build catch clamav client "
            + "cloudflare col commit conf cron daemoxcp database dns dovecot efta email encrypt fail2ban file "
            + "firewall freebsd ftp home host https imap info internet jail java jit kafka kernel let's loader mail "
            + "mysql mysqli nato nginx password php pool pop3 postfix preload proc python quota repository "
            + "roundcube rspamd schengen script server software spam ssl standard superadmin system tls token "
            + "userland web webmail whitelist").split(" "));

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{t:([A-Za-z0-9_.-]+)\\}\\}");
    static final Pattern SCRIPT = Pattern.compile("<script\\b[^>]*>(.*?)</script>", Pattern.DOTALL);
    // (even after "...": el.append(...tNodes('key', ...)))
    static final Pattern T_CALL = Pattern.compile("(?:(?<=\\.\\.\\.)|(?<![A-Za-z0-9_.$]))(tNodes|tn|t|panelTr)\\('([A-Za-z0-9_.-]*[A-Za-z0-9_-])'");

    /**
     * The panel's script files (src/main/resources/assets, CLASS-SPLIT.md stage 2), name and text: their texts are
     * checked like those of the scripts written in the pages.
     */
    static Map<String, String> assetScripts() throws java.io.IOException {
        Map<String, String> files = new java.util.TreeMap<>();
        java.nio.file.Path dir = java.nio.file.Path.of("src/main/resources/assets");
        try (var all = java.nio.file.Files.walk(dir)) {
            for (var f : (Iterable<java.nio.file.Path>) all.filter(x -> x.toString().endsWith(".js"))::iterator)
                files.put("assets/" + dir.relativize(f), java.nio.file.Files.readString(f));
        }
        if (files.isEmpty()) throw new IllegalStateException("no script in " + dir + ": run from the project's folder");
        return files;
    }

    public static void main(String[] a) throws Exception {
        Map<String, String> it = I18n.bundle("it"), en = I18n.bundle("en");

        System.out.println("\n== The language files ==");
        check("they are read without problems" + (I18n.problems().isEmpty() ? "" : ": " + I18n.problems()), I18n.problems().isEmpty());
        // Every file in lang/ is a language of the panel, and nothing else is: a file named pt-BR.json or ES.json
        // would be ignored without a word, so its name is checked here.
        Set<String> codes = new TreeSet<>(), oddNames = new TreeSet<>();
        try (var list = java.nio.file.Files.list(java.nio.file.Path.of("src/main/resources/lang"))) {
            for (var f : (Iterable<java.nio.file.Path>) list::iterator) {
                String name = f.getFileName().toString();
                if (name.matches("[a-z]{2}\\.json")) codes.add(name.substring(0, 2));
                else oddNames.add(name);
            }
        }
        check("every file in lang/ is named with its ISO 639-1 code (xx.json)" + (oddNames.isEmpty() ? "" : ": " + oddNames), oddNames.isEmpty());
        check("the panel's languages are the files in lang/, Italian and English first: " + I18n.LANGUAGES,
                new TreeSet<>(I18n.LANGUAGES).equals(codes) && I18n.LANGUAGES.subList(0, 2).equals(List.of("it", "en")));
        check("Italian: " + it.size() + " texts", it.size() > 30);
        Set<String> onlyIt = new TreeSet<>(it.keySet()), onlyEn = new TreeSet<>(en.keySet());
        onlyIt.removeAll(en.keySet());
        onlyEn.removeAll(it.keySet());
        check("the same keys" + (onlyIt.isEmpty() ? "" : "; only in Italian: " + onlyIt) + (onlyEn.isEmpty() ? "" : "; only in English: " + onlyEn),
                onlyIt.isEmpty() && onlyEn.isEmpty());
        // An English label nobody translated: "Reload config", "Postfix config" (26/12/2026). The name of a country or of a continent, a command
        // and a date's pattern are the same in both.
        List<String> sameText = new ArrayList<>();
        for (Map.Entry<String, String> e : it.entrySet()) {
            String k = e.getKey();
            if (!e.getValue().equals(en.get(k)) || k.startsWith("country.") || k.startsWith("console.tz.area.") || k.equals("footer.notice") || k.endsWith(".fix")
                    || k.endsWith("datePattern")) continue;
            Matcher word = Pattern.compile("[A-Za-z][A-Za-z0-9']{2,}").matcher(e.getValue().replaceAll("<[^>]*>|\\{[^}]*\\}", " "));
            while (word.find()) if (!SAME_WORDS.contains(word.group().toLowerCase(java.util.Locale.ROOT))) sameText.add(k + " (" + word.group() + ")");
        }
        check("no English label left in the Italian file " + sameText, sameText.isEmpty());
        List<String> empty = new ArrayList<>(), differentValues = new ArrayList<>();
        for (String k : it.keySet()) {
            if (it.get(k).isBlank() || (en.containsKey(k) && en.get(k).isBlank())) empty.add(k);
            if (en.containsKey(k) && !placeholdersOf(it.get(k)).equals(placeholdersOf(en.get(k)))) differentValues.add(k);
        }
        check("no empty text" + (empty.isEmpty() ? "" : ": " + empty), empty.isEmpty());
        check("the same {values} in the two languages" + (differentValues.isEmpty() ? "" : ": " + differentValues), differentValues.isEmpty());
        // Renaming the code's names had also changed the words of the sentences (24/12/2026)
        Pattern renamed = Pattern.compile("(?<![\\w{./'-])(?:signature|n\u00e8)(?![\\w}-])|(?<![\\w{./-])l[a']? ?fingerprint(?![\\w}-])", Pattern.CASE_INSENSITIVE);
        List<String> badWords = it.entrySet().stream().filter(e -> renamed.matcher(e.getValue()).find()).map(Map.Entry::getKey).sorted().toList();
        check("no English word left in the Italian sentences by a renaming, no wrong accent" + (badWords.isEmpty() ? "" : ": " + badWords), badWords.isEmpty());
        List<String> badPatterns = new ArrayList<>();
        for (Map<String, String> bundle : List.of(it, en))
            for (Map.Entry<String, String> e : bundle.entrySet())
                if (e.getValue().contains("yyyy")) {
                    try { java.time.format.DateTimeFormatter.ofPattern(e.getValue()); }
                    catch (IllegalArgumentException x) { badPatterns.add(e.getKey() + " = " + e.getValue()); }
                }
        check("every date pattern is a valid DateTimeFormatter pattern" + (badPatterns.isEmpty() ? "" : ": " + badPatterns), badPatterns.isEmpty());
        List<String> plurals = new ArrayList<>();
        for (String k : it.keySet()) {
            if (k.endsWith(".one") && !it.containsKey(k.substring(0, k.length() - 4) + ".other")) plurals.add(k);
            if (k.endsWith(".other") && !it.containsKey(k.substring(0, k.length() - 6) + ".one")) plurals.add(k);
        }
        check("every plural has .one and .other" + (plurals.isEmpty() ? "" : ": " + plurals), plurals.isEmpty());
        // An example names nobody's real network (29/12/2026: one of the mail panel's firewall was a real one, called an
        // abuser's): the addresses kept for documentation or for private networks, and the public services a text is about.
        List<String> real = new ArrayList<>();
        for (Map<String, String> texts : List.of(it, en)) for (Map.Entry<String, String> text : texts.entrySet()) {
            Matcher m = Pattern.compile("(?<![\\d.])\\d{1,3}(\\.\\d{1,3}){3}(?![\\d.])").matcher(text.getValue());
            while (m.find()) if (!m.group().matches("(0|10|127|255|192\\.0\\.2|192\\.168|198\\.51\\.100|203\\.0\\.113|169\\.254|172\\.(1[6-9]|2\\d|3[01]))\\..*"))
                real.add(text.getKey() + " " + m.group());
        }
        check("no example with somebody's real address" + (real.isEmpty() ? "" : ": " + real), real.isEmpty());
        // The .html sentences enter the page as they are: only the text tags, nothing else
        Pattern tag = Pattern.compile("<(/?)([a-zA-Z0-9]+)[^>]*>");
        Set<String> allowed = Set.of("strong", "em", "code", "kbd", "br");
        List<String> oddTags = new ArrayList<>();
        for (Map<String, String> b : List.of(it, en)) {
            for (Map.Entry<String, String> e : b.entrySet()) {
                if (!e.getKey().endsWith(".html")) continue;
                Matcher m = tag.matcher(e.getValue());
                while (m.find()) if (!allowed.contains(m.group(2).toLowerCase()) || m.group().length() > m.group(2).length() + 3)
                    oddTags.add(e.getKey() + " " + m.group());
            }
        }
        check("the .html sentences have only strong, em, code, kbd, br (without attributes)" + (oddTags.isEmpty() ? "" : ": " + oddTags), oddTags.isEmpty());
        // The scripts also put the plain texts inside hand-built HTML: without < > &
        // the text is the same, escaped or not. (The server's messages always go through escHtml().)
        List<String> withMarkup = new ArrayList<>();
        for (Map<String, String> b : List.of(it, en)) {
            for (Map.Entry<String, String> e : b.entrySet()) {
                if (e.getKey().endsWith(".html") || e.getKey().startsWith("server.")) continue;
                if (e.getValue().matches("(?s).*[<>&].*")) withMarkup.add(e.getKey());
            }
        }
        check("the plain texts of the pages have no < > &" + (withMarkup.isEmpty() ? "" : ": " + new TreeSet<>(withMarkup)), withMarkup.isEmpty());

        // The same rules for every language, Italian included: only keys Italian has, no empty text, the same
        // {values}, only the plural forms the language has, valid date patterns, the .html sentences with the
        // text tags only, the plain texts without < > &. Another language may be partial: what it lacks is
        // shown in English, then in Italian (I18n.t).
        for (String lang : I18n.LANGUAGES) {
            List<String> problems = languageProblems(lang, I18n.bundle(lang), it);
            int size = I18n.bundle(lang).size();
            check(I18n.nativeName(lang) + " (" + lang + "): " + size + " of " + it.size() + " texts"
                    + (size < it.size() ? " (the others in English)" : "") + ", no problem"
                    + (problems.isEmpty() ? "" : ": " + problems.subList(0, Math.min(8, problems.size()))), problems.isEmpty());
            check(lang + ": its plural rule is written (I18n.PLURAL_RULES), it does not borrow the English one",
                    I18n.PLURAL_RULES.contains(lang));
        }
        // No right-to-left language yet: the frame has no dir="rtl", no mirrored Bootstrap, no mirrored icons.
        // An Arabic or Hebrew file would give a page in the wrong direction (see the README, "Languages").
        Set<String> rtl = new TreeSet<>(I18n.LANGUAGES);
        rtl.retainAll(Set.of("ar", "he", "fa", "ur", "yi", "ps", "sd", "ug", "dv", "ku", "ckb"));
        check("no right-to-left language until the frame supports it" + (rtl.isEmpty() ? "" : ": " + rtl), rtl.isEmpty());

        System.out.println("\n== The language file rules can fail ==");
        // The rules above, on files made here: a check that cannot fail checks nothing.
        Map<String, String> good = Map.of("layout.closeMenu", "Actualizaciones", "cronPage.toMove.one", "{n} seleccionado",
                "cronPage.toMove.other", "{n} seleccionados", "cronPage.toMove.many", "{n} de seleccionados");
        check("a good partial Spanish file: no problem " + languageProblems("es", good, it), languageProblems("es", good, it).isEmpty());
        check("(the test plural is in Italian with {n}: cronPage.toMove)", "{n}".equals(String.join("", placeholdersOf(it.getOrDefault("cronPage.toMove.other", "")).stream().map(v -> "{" + v + "}").toList())));
        check("a key Italian does not have", fails("es", Map.of("no.such.key", "x"), it, "not in Italian"));
        check("an empty text", fails("es", Map.of("layout.closeMenu", " "), it, "empty"));
        check("other {values} than Italian", fails("es", Map.of("cronPage.toMove.other", "{count} seleccionados"), it, "{values}"));
        check("a plural form the language does not have (few in Spanish, fine in Polish)",
                fails("es", Map.of("cronPage.toMove.few", "{n} x", "cronPage.toMove.other", "{n} y"), it, "has no \"few\" form")
                && languageProblems("pl", Map.of("cronPage.toMove.few", "{n} x", "cronPage.toMove.other", "{n} y"), it).isEmpty());
        check("a translated plural without its .other", fails("es", Map.of("cronPage.toMove.one", "{n} x"), it, "without cronPage.toMove.other"));
        String htmlKey = it.keySet().stream().filter(k -> k.endsWith(".html")).findFirst().orElseThrow();
        check("a .html sentence with a link (" + htmlKey + ")", fails("es", Map.of(htmlKey, it.get(htmlKey) + " <a href=\"x\">y</a>"), it, "tag <a"));
        check("a plain text with < > &", fails("es", Map.of("layout.closeMenu", "a & b"), it, "< > &"));
        String dateKey = it.entrySet().stream().filter(e -> e.getValue().contains("yyyy")).map(Map.Entry::getKey).findFirst().orElseThrow();
        check("a broken date pattern (" + dateKey + ")", fails("es", Map.of(dateKey, it.get(dateKey) + " {"), it, "not a date pattern"));

        // The name of a job is kept with its turn, and the page may be in another language than who began it (30/12/2026).
        List<String> asBegun = new ArrayList<>();
        for (String lang : List.of("en", "it")) I18n.inLanguage(lang, () -> {
            for (String k : it.keySet()) if (k.startsWith("server.") && k.contains(".turn") && !it.get(k).contains("{") && !I18n.forReader(it.get(k)).equals(I18n.t(lang, k))) asBegun.add(lang + " " + k);
            return null;
        });
        check("the name of a job begun in Italian, in the language of who reads it " + asBegun, asBegun.isEmpty() && it.keySet().stream().anyMatch(k -> k.startsWith("server.") && k.contains(".turn")));
        check("  what is no text of the dictionary stays as it is", I18n.forReader("somebody's own words").equals("somebody's own words") && I18n.forReader("").isEmpty());
        System.out.println("\n== Any number of languages ==");
        Set<String> asked = new TreeSet<>();
        List<String> found = I18n.discover(code -> { asked.add(code); return Set.of("es", "fr", "de").contains(code); });
        check("the languages: the files found, Italian and English first, the others by code: " + found,
                found.equals(List.of("it", "en", "de", "es", "fr")));
        check("only ISO 639-1 codes are tried (" + asked.size() + "), never a name from outside",
                asked.size() > 100 && asked.stream().allMatch(c -> c.matches("[a-z]{2}")) && asked.contains("es"));
        check("no file but Italian and English: those two", I18n.discover(code -> false).equals(List.of("it", "en")));
        List<String> three = List.of("it", "en", "es");
        check("a missing text: the language, then English, then Italian", I18n.chain("es", three).equals(List.of("es", "en", "it"))
                && I18n.chain("en", three).equals(List.of("en", "it")) && I18n.chain("it", three).equals(List.of("it", "en"))
                && I18n.chain("fr", three).equals(List.of("it", "en")) && I18n.chain(null, three).equals(List.of("it", "en")));
        check("the names of the languages in their own language", I18n.nativeName("it").equals("Italiano")
                && I18n.nativeName("en").equals("English") && I18n.nativeName("es").equals("Español")
                && I18n.nativeName("fr").equals("Français") && I18n.nativeName("de").equals("Deutsch"));
        // The plural forms, from CLDR's cardinal rules for whole numbers: the browser test compares them all with
        // Intl.PluralRules; here a few cases written by hand.
        check("plural forms: Italian one/other, many for millions", plural("it", 1, "one") && plural("it", 0, "other")
                && plural("it", 2, "other") && plural("it", 1_000_000, "many") && plural("it", -1, "one"));
        check("plural forms: French 0 and 1 are one", plural("fr", 0, "one") && plural("fr", 1, "one") && plural("fr", 2, "other"));
        check("plural forms: Polish few for 2-4 and 22, many for 5, 12 and 25", plural("pl", 1, "one") && plural("pl", 3, "few")
                && plural("pl", 22, "few") && plural("pl", 5, "many") && plural("pl", 12, "many") && plural("pl", 25, "many"));
        check("plural forms: Russian one for 21, many for 11", plural("ru", 21, "one") && plural("ru", 11, "many")
                && plural("ru", 23, "few") && plural("ru", 0, "many"));
        check("plural forms: Czech few for 2-4, other for 5", plural("cs", 3, "few") && plural("cs", 5, "other"));
        check("plural forms: Romanian few for 0 and 2-19 and 101, other for 20", plural("ro", 0, "few") && plural("ro", 19, "few")
                && plural("ro", 20, "other") && plural("ro", 101, "few"));
        check("plural forms: Arabic zero, one, two, few, many, other", plural("ar", 0, "zero") && plural("ar", 1, "one")
                && plural("ar", 2, "two") && plural("ar", 3, "few") && plural("ar", 11, "many") && plural("ar", 100, "other"));
        check("plural forms: Japanese only other; German like English", plural("ja", 1, "other") && plural("de", 1, "one")
                && plural("de", 0, "other") && plural("en", 1, "one") && plural("en", 0, "other"));
        String two = Layout.languageSwitch("it", List.of("it", "en")), menu = Layout.languageSwitch("es", three);
        check("the globe says which language is in use, its name in that language, its code for a phone",
                two.contains("<i class=\"fas fa-globe\" aria-hidden=\"true\"></i><span class=\"visually-hidden\">{{t:layout.language}}: </span>"
                    + "<span class=\"lang-name\" lang=\"it\">Italiano</span><span class=\"lang-code\" aria-hidden=\"true\">IT</span></button>")
                && menu.contains("<span class=\"lang-name\" lang=\"es\">Español</span><span class=\"lang-code\" aria-hidden=\"true\">ES</span>"));
        check("the list, with two languages or three: each in its own language, the current one marked",
                count(two, "data-set-lang=\"") == 2 && count(menu, "data-set-lang=\"") == three.size() && count(two, "aria-current") == 1
                && menu.contains("class=\"dropdown-item active\" aria-current=\"true\" data-set-lang=\"es\" lang=\"es\"><i class=\"fas fa-check\" aria-hidden=\"true\"></i>Español</button>")
                && menu.contains("class=\"dropdown-item\" data-set-lang=\"it\" lang=\"it\"><i class=\"fas fa-check\" aria-hidden=\"true\"></i>Italiano</button>")
                && count(menu, "aria-current") == 1);
        check("the frame uses the panel's languages", Layout.expand("<b>{{LANGUAGE_SWITCH}}</b>", "en", Set.of(), Layout.Viewer.NOBODY)
                .contains(Layout.languageSwitch("en", I18n.LANGUAGES)));

        System.out.println("\n== The pages ==");
        Set<String> used = new TreeSet<>();
        List<String> missingKeys = new ArrayList<>(), inScripts = new ArrayList<>(), leftOver = new ArrayList<>();
        int pages = 0;
        List<String> sources = new ArrayList<>();
        for (Method m : PanelContent.class.getDeclaredMethods()) {
            if (!m.getName().startsWith("get") || !m.getName().endsWith("Html") || m.getParameterCount() != 0
                    || !Modifier.isStatic(m.getModifiers())) continue;
            m.setAccessible(true);
            String html = String.valueOf(m.invoke(null));
            String name = m.getName();
            pages++;
            sources.add(html);
            for (String lang : I18n.LANGUAGES) {
                String ready = I18n.render(Layout.expand(html, lang, Set.of("nginx", "php", "mysql", "kafka"), SUPERADMIN), lang);
                Matcher r = Pattern.compile("\\{\\{(t:[^}]*|LAYOUT:[^}]*|LANGUAGE_SWITCH|lang|i18nVersion)\\}\\}").matcher(ready);
                while (r.find()) leftOver.add(name + " (" + lang + "): " + r.group());
            }
            Matcher s = SCRIPT.matcher(html);
            while (s.find()) if (s.group(1).contains("{{t:")) inScripts.add(name);
        }
        // The frame is a page too: its keys are in Layout
        sources.add(Layout.expand(Layout.placeholder("home"), "it", Set.of("nginx", "php", "mysql", "kafka"), SUPERADMIN));
        // The scripts in files of their own: their t() too; and no {{t:...}} there, which nobody would replace.
        for (Map.Entry<String, String> js : assetScripts().entrySet()) {
            sources.add("<script>" + js.getValue() + "</script>");
            if (js.getValue().contains("{{t:")) inScripts.add(js.getKey());
        }
        for (String html : sources) {
            Matcher m = PLACEHOLDER.matcher(html);
            while (m.find()) {
                used.add(m.group(1));
                if (!it.containsKey(m.group(1)) || !en.containsKey(m.group(1))) missingKeys.add("{{t:" + m.group(1) + "}}");
            }
            Matcher s = SCRIPT.matcher(html);
            while (s.find()) {
                Matcher c = T_CALL.matcher(s.group(1));
                while (c.find()) {
                    List<String> keys = c.group(1).equals("tn") ? List.of(c.group(2) + ".one", c.group(2) + ".other") : List.of(c.group(2));
                    for (String k : keys) {
                        used.add(k);
                        if (!it.containsKey(k) || !en.containsKey(k)) missingKeys.add(c.group(1) + "('" + c.group(2) + "')");
                    }
                }
            }
        }
        check(pages + " pages: every text used is in both languages" + (missingKeys.isEmpty() ? "" : ": " + new TreeSet<>(missingKeys)), missingKeys.isEmpty());
        check("no {{t:...}} inside a script" + (inScripts.isEmpty() ? "" : ": " + new TreeSet<>(inScripts)), inScripts.isEmpty());
        // A variable or a parameter named t (or tn, tNodes, escHtml) hides the dictionary
        // function: inside that function t('key') would become an error. No script uses them.
        Pattern shadow = Pattern.compile("\\b(?:let|const|var)\\s+(?:t|tn|tNodes|escHtml)(?:\\s*[=;,)]|\\s+(?:of|in)\\b)"
                + "|function\\s*[A-Za-z0-9_$]*\\s*\\([^)]*\\b(?:t|tn|tNodes|escHtml)\\b[^)]*\\)"
                + "|(?<![A-Za-z0-9_$.])(?:t|tn|tNodes|escHtml)\\s*=>"
                + "|\\(\\s*(?:[A-Za-z0-9_$]+\\s*,\\s*)*(?:t|tn|tNodes|escHtml)\\s*(?:,\\s*[A-Za-z0-9_$]+\\s*)*\\)\\s*=>"
                + "|catch\\s*\\(\\s*(?:t|tn|tNodes|escHtml)\\s*\\)");
        // Nor does it use t as a value (escapeHtml(t), { type: t }): that is a variable renamed
        // halfway. That is how the Kafka page showed the function's code instead of the topics.
        Pattern valueUse = Pattern.compile("(?<![A-Za-z0-9_$.'\"#-])t(?![A-Za-z0-9_$'\"(:-])");
        List<String> shadows = new ArrayList<>(), values = new ArrayList<>();
        Map<String, String> withScripts = new java.util.TreeMap<>();
        for (Method m : PanelContent.class.getDeclaredMethods()) {
            if (!m.getName().startsWith("get") || !m.getName().endsWith("Html") || m.getParameterCount() != 0
                    || !Modifier.isStatic(m.getModifiers())) continue;
            m.setAccessible(true);
            withScripts.put(m.getName(), String.valueOf(m.invoke(null)));
        }
        for (Map.Entry<String, String> js : assetScripts().entrySet()) withScripts.put(js.getKey(), "<script>" + js.getValue() + "</script>");
        for (Map.Entry<String, String> page : withScripts.entrySet()) {
            Matcher s = SCRIPT.matcher(page.getValue());
            while (s.find()) {
                Matcher o = shadow.matcher(s.group(1));
                while (o.find()) shadows.add(page.getKey() + ": " + o.group().trim());
                for (String line : s.group(1).split("\n")) {
                    String r = line.trim();
                    if (r.startsWith("//") || r.startsWith("*") || r.startsWith("/*")) continue;
                    String codeLine = line.replaceAll("'(?:\\\\.|[^'\\\\])*'", "''").replaceAll("\"(?:\\\\.|[^\"\\\\])*\"", "\"\"");
                    if (valueUse.matcher(codeLine).find()) values.add(page.getKey() + ": " + (r.length() > 90 ? r.substring(0, 90) : r));
                }
            }
        }
        check("no script names a variable of its own t (or tn, tNodes, escHtml)" + (shadows.isEmpty() ? "" : ": " + new TreeSet<>(shadows)), shadows.isEmpty());
        check("no script uses t as a value" + (values.isEmpty() ? "" : ": " + new TreeSet<>(values)), values.isEmpty());
        check("once completed, the pages have no placeholders left" + (leftOver.isEmpty() ? "" : ": " + leftOver.subList(0, Math.min(5, leftOver.size()))), leftOver.isEmpty());
        Set<String> unused = new TreeSet<>(it.keySet());
        unused.removeAll(used);
        unused.removeIf(k -> k.startsWith("server.")); // the messages the server writes, not the pages
        System.out.println("  (texts not used by the pages: " + unused.size() + (unused.isEmpty() ? "" : " " + unused) + ")");

        System.out.println("\n== The server's messages ==");
        // The keys the server code writes in full: I18n.tr("..."), jsonError("...") and
        // every "server.something" text (even when passed to a method that then translates it).
        // Those ending with a dot are prefixes completed at runtime: they are checked by the tests
        // of their modules (SoftwareVersionsTest for the roles of the programs).
        Set<String> fromServer = new TreeSet<>();
        // (a "server.x" text with a single dot, like Kafka's server.properties, is not a key)
        Pattern serverKey = Pattern.compile("(?:I18n\\.tr|jsonError)\\(\"([A-Za-z0-9_.-]*[A-Za-z0-9_-])\"|\"(server\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_.-]*[A-Za-z0-9_-])\"");
        // I18n.trn("key", n, ...) uses key.one and key.other
        Pattern plural = Pattern.compile("I18n\\.trn\\(\"([A-Za-z0-9_.-]*[A-Za-z0-9_-])\"");
        Set<String> serverPlurals = new TreeSet<>();
        try (var files = java.nio.file.Files.walk(java.nio.file.Path.of("src/main/java"))) {
            for (var f : (Iterable<java.nio.file.Path>) files.filter(x -> x.toString().endsWith(".java"))::iterator) {
                String source = java.nio.file.Files.readString(f);
                Matcher p = plural.matcher(source);
                while (p.find()) serverPlurals.add(p.group(1));
                Matcher m = serverKey.matcher(source);
                while (m.find()) fromServer.add(m.group(1) != null ? m.group(1) : m.group(2));
            }
        }
        fromServer.removeAll(serverPlurals);
        for (String k : serverPlurals) {
            fromServer.add(k + ".one");
            fromServer.add(k + ".other");
        }
        List<String> missingOnServer = new ArrayList<>();
        for (String k : fromServer) if (!it.containsKey(k) || !en.containsKey(k)) missingOnServer.add(k);
        check(fromServer.size() + " texts used by the server: all in both languages" + (missingOnServer.isEmpty() ? "" : ": missing " + missingOnServer),
                missingOnServer.isEmpty() && !fromServer.isEmpty());

        System.out.println("\n== The values a text needs, passed by whoever asks for it ==");
        // A value the caller does not pass stays in the text as it is: "(code {exitCode})" on the page. A name changed
        // on one side only (r26) breaks it in silence, so every call is read where it is written: I18n.tr("key"),
        // I18n.tr("key", Map.of("name", ...)) and I18n.trn("key", n, Map.of(...)) on the server, t('key'),
        // t('key', { name: ... }) and tn('key', n, { ... }) in the pages' scripts. A call whose names cannot be read
        // (a Map built elsewhere, a spread) is left out and counted.
        List<String> missingValues = new ArrayList<>();
        int[] calls = new int[2];
        try (var files = java.nio.file.Files.walk(java.nio.file.Path.of("src/main/java"))) {
            for (var f : (Iterable<java.nio.file.Path>) files.filter(x -> x.toString().endsWith(".java"))::iterator) {
                String source = java.nio.file.Files.readString(f);
                for (ValueCall c : valueCalls(source)) {
                    if (c.given() == null) { calls[1]++; continue; }
                    calls[0]++;
                    for (String key : c.keys())
                        for (var lang : List.of(Map.entry("it", it), Map.entry("en", en))) {
                            String text = lang.getValue().get(key);
                            if (text == null) continue;
                            Set<String> missing = placeholdersOf(text);
                            missing.removeAll(c.given());
                            if (!missing.isEmpty())
                                missingValues.add(key + " (" + lang.getKey() + ") wants " + missing + ", " + f.getFileName() + ":" + c.line() + " passes " + c.given());
                        }
                }
            }
        }
        check(calls[0] + " calls read (" + calls[1] + " with names built elsewhere): every value a text needs is passed"
                + (missingValues.isEmpty() ? "" : ": " + missingValues), missingValues.isEmpty() && calls[0] > 500);

        System.out.println("\n== The language of a request ==");
        check("it-IT,it;q=0.9,en;q=0.8 -> it", I18n.fromAcceptLanguage("it-IT,it;q=0.9,en;q=0.8").equals("it"));
        check("en-US,en;q=0.9,it;q=0.8 -> en", I18n.fromAcceptLanguage("en-US,en;q=0.9,it;q=0.8").equals("en"));
        check("de,it;q=0.5 -> it (the first among ours)", I18n.fromAcceptLanguage("de,it;q=0.5").equals("it"));
        check("en;q=0.4,it;q=0.6 -> it (the weight counts, not the order)", I18n.fromAcceptLanguage("en;q=0.4,it;q=0.6").equals("it"));
        check("qq-QQ,qq;q=0.9 -> en (none of ours)", I18n.fromAcceptLanguage("qq-QQ,qq;q=0.9").equals("en"));
        check("it;q=0 -> en (q=0 means no)", I18n.fromAcceptLanguage("it;q=0").equals("en"));
        check("EN, upper case -> en; empty or missing -> en", I18n.fromAcceptLanguage("EN").equals("en")
                && I18n.fromAcceptLanguage("").equals("en") && I18n.fromAcceptLanguage(null).equals("en"));
        check("cookie: __Host-lang=en among the others", "en".equals(I18n.fromCookie(List.of("a=1; __Host-lang=en; b=2"))));
        check("cookie: a language that does not exist does not count", I18n.fromCookie(List.of("__Host-lang=fr")) == null
                && I18n.fromCookie(List.of("x__Host-lang=en")) == null && I18n.fromCookie(null) == null);
        check("the cookie: one year, Secure, HttpOnly, SameSite, Path=/", I18n.cookieHeader("en")
                .equals("__Host-lang=en; Path=/; Max-Age=31536000; Secure; HttpOnly; SameSite=Lax"));
        check("an unknown language becomes Italian", I18n.normalize("qq").equals("it") && I18n.normalize(null).equals("it"));

        System.out.println("\n== The texts ==");
        check("render: the text goes in as safe HTML (D'Amico -> D&#39;Amico)",
                I18n.render("<p>{{t:footer.text}}</p>", "it").contains("D&#39;Amico"));
        check("render: {{lang}} is the language", I18n.render("<html lang=\"{{lang}}\">", "en").equals("<html lang=\"en\">"));
        check("render: a .html key goes in with its tags", I18n.render("{{t:test.html}}", "it").equals("test.html")
                && !I18n.render("{{t:footer.text}}", "it").contains("'"));
        check("t(): a key that does not exist stays the key", I18n.t("en", "no.such.key").equals("no.such.key"));
        check("t() with the values: {name} replaced, the value as it is (it is not HTML)",
                I18n.format("Hello {name}, {other}", Map.of("name", "<x>")).equals("Hello <x>, {other}"));
        String script = I18n.script("en");
        check("the scripts' dictionary: language, texts, t() and tn()", script.startsWith("window.I18N_LANG=\"en\";")
                && script.contains("\"nav.updates\":\"Updates\"") && script.contains("function t(key, params)")
                && script.contains("function tn(key, count, params)"));
        check("the fingerprint changes with the language", !I18n.version("it").equals(I18n.version("en")) && I18n.version("it").length() == 12);

        System.out.println("\n== The frame ==");
        String allServices = Layout.expand(Layout.placeholder("cron"), "it", Set.of("nginx", "php", "mysql", "kafka"), SUPERADMIN);
        String none = Layout.expand(Layout.placeholder("cron"), "it", Set.of(), SUPERADMIN);
        check("with all the services: the four sections", allServices.contains("{{t:nav.section.sites}}") && allServices.contains("{{t:nav.section.databases}}")
                && allServices.contains("{{t:nav.section.services}}") && allServices.contains("{{t:nav.section.system}}"));
        check("without services: no Databases or Services, no virtual hosts and backups", !none.contains("nav.section.databases")
                && !none.contains("nav.section.services") && !none.contains("/virtualhosts") && !none.contains("/website_backups")
                && none.contains("/files") && none.contains("/cron"));
        check("the page you are on: a single entry, with aria-current", count(allServices, "aria-current=\"page\"") == 1
                && allServices.contains("class=\"sidebar-link active\" aria-current=\"page\" href=\"/cron\""));
        check("in the top bar: System > Cron", allServices.contains("<span class=\"topbar-section\">{{t:nav.section.system}}</span>")
                && allServices.contains("<span class=\"topbar-page\">{{t:nav.cron}}</span>"));
        check("the active language is marked", allServices.contains(Layout.languageSwitch("it", I18n.LANGUAGES)));
        check("Account: marked in the top bar when you are there", Layout.expand(Layout.placeholder("account"), "it", Set.of(), SUPERADMIN)
                .contains("active\" aria-current=\"page\" href=\"/account\""));
        check("a page without a placeholder stays as it is", Layout.expand("<p>nothing</p>", "it", Set.of(), SUPERADMIN).equals("<p>nothing</p>"));

        System.out.println("\n== The frame by role ==");
        Set<String> all = Set.of("nginx", "php", "mysql", "kafka");
        String asSuper = Layout.expand(Layout.placeholder("home"), "it", all, SUPERADMIN);
        check("superadmin: Administrators and Settings in the menu", asSuper.contains("href=\"/admins\"") && asSuper.contains("href=\"/settings\""));
        String asViewer = Layout.expand(Layout.placeholder("home"), "it", all, viewer("guest", "viewer"));
        check("viewer: no files, backups, import, export, truncate, administrators or settings",
                !asViewer.contains("href=\"/files\"") && !asViewer.contains("href=\"/website_backups\"")
                && !asViewer.contains("href=\"/sql_import\"") && !asViewer.contains("href=\"/sql_export\"")
                && !asViewer.contains("href=\"/truncate_db\"") && !asViewer.contains("href=\"/admins\"")
                && !asViewer.contains("href=\"/settings\""));
        check("viewer: still sees sites, databases, services and system pages",
                asViewer.contains("href=\"/virtualhosts\"") && asViewer.contains("href=\"/list_mysql_user_db\"")
                && asViewer.contains("href=\"/kafka\"") && asViewer.contains("href=\"/updates\"") && asViewer.contains("href=\"/cron\""));
        String operatorFiles = Layout.expand(Layout.placeholder("files"), "it", all, viewer("op", "operator"));
        check("operator: files and backups yes, administrators no", operatorFiles.contains("href=\"/files\"")
                && operatorFiles.contains("href=\"/website_backups\"") && !operatorFiles.contains("href=\"/admins\""));
        check("read-only badge where the role can look but not change", Layout.expand(Layout.placeholder("cron"), "it", all, viewer("guest", "viewer"))
                .contains("{{t:layout.readOnly}}"));
        check("no read-only badge for whoever can change", !Layout.expand(Layout.placeholder("cron"), "it", all, SUPERADMIN)
                .contains("{{t:layout.readOnly}}"));
        check("no read-only badge on Home (nothing to change there)", !asViewer.contains("{{t:layout.readOnly}}"));
        check("Services holds the MySQL configuration and its TLS", asSuper.indexOf("{{t:nav.section.services}}") < asSuper.indexOf("href=\"/mysql_config\"")
                && asSuper.indexOf("{{t:nav.section.services}}") < asSuper.indexOf("href=\"/mysql_ssl\""));
        check("the account button shows the name and the role", asSuper.contains(">boss</span>") && asSuper.contains("{{t:role.superadmin}}"));
        String odd = Layout.expand(Layout.placeholder("home"), "it", all, viewer("<b>{{t:x}}</b>", "viewer"));
        check("the name is escaped: no tags and no {{ for the language step", !odd.contains("<b>") && !odd.contains("{{t:x}}"));
        check("an unknown role: no menu items, no role badge", !Layout.expand(Layout.placeholder("home"), "it", all, viewer("x", "nobody"))
                .contains("class=\"sidebar-link") && !Layout.expand(Layout.placeholder("home"), "it", all, viewer("x", "nobody")).contains("{{t:role."));
        check("no session: no menu items", !Layout.expand(Layout.placeholder("home"), "it", all, Layout.Viewer.NOBODY).contains("class=\"sidebar-link"));

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        if (failed > 0) System.exit(1);
    }

    /** A call for a text and the names of the values it passes; given is null when they cannot be read. */
    record ValueCall(List<String> keys, Set<String> given, int line) {}

    static final Pattern JAVA_TR = Pattern.compile("(?:I18n\\.tr|Translated\\.of)\\(\\s*\"([A-Za-z0-9_.-]+)\"\\s*(\\)|,\\s*(?:java\\.util\\.)?Map\\.of\\(|,)");
    static final Pattern JAVA_TRN = Pattern.compile("I18n\\.trn\\(\\s*\"([A-Za-z0-9_.-]+)\"\\s*,[^;]*?,\\s*(?:java\\.util\\.)?Map\\.of\\(");
    static final Pattern JS_T = Pattern.compile("(?:(?<=\\.\\.\\.)|(?<![A-Za-z0-9_.$]))(tNodes|tn|t)\\(\\s*\\\\?'([A-Za-z0-9_.-]+)\\\\?'\\s*(\\)|,\\s*(?:[^,{}()'\"]+,\\s*)?\\{)");
    static final Pattern JS_NAME = Pattern.compile("^['\"]?([A-Za-z_$][A-Za-z0-9_$]*)['\"]?\\s*(?::|$)");

    static List<ValueCall> valueCalls(String source) {
        List<ValueCall> out = new ArrayList<>();
        for (Matcher m = JAVA_TR.matcher(source); m.find(); ) {
            Set<String> given = m.group(2).equals(")") ? new TreeSet<>()
                    : m.group(2).endsWith("(") ? mapNames(topLevel(source, m.end(), ')', true)) : null;
            out.add(new ValueCall(List.of(m.group(1)), given, lineOf(source, m.start())));
        }
        for (Matcher m = JAVA_TRN.matcher(source); m.find(); ) {
            Set<String> given = mapNames(topLevel(source, m.end(), ')', true));
            if (given != null) given.add("n");
            out.add(new ValueCall(List.of(m.group(1) + ".one", m.group(1) + ".other"), given, lineOf(source, m.start())));
        }
        for (Matcher m = JS_T.matcher(source); m.find(); ) {
            boolean plural = m.group(1).equals("tn");
            Set<String> given;
            if (m.group(3).equals(")")) given = new TreeSet<>();
            else {
                List<String> parts = topLevel(source, m.end(), '}', false);
                given = parts == null ? null : new TreeSet<>();
                for (String part : parts == null ? List.<String>of() : parts) {
                    String s = part.strip();
                    if (s.isEmpty()) continue;
                    Matcher n = JS_NAME.matcher(s);
                    if (s.startsWith("...") || !n.find()) { given = null; break; }
                    given.add(n.group(1));
                }
            }
            if (plural && given != null) given.add("n");
            String key = m.group(2);
            out.add(new ValueCall(plural ? List.of(key + ".one", key + ".other") : List.of(key), given, lineOf(source, m.start())));
        }
        return out;
    }

    /** The names of Map.of("a", x, "b", y): every other argument, each a plain string; null if one is not. */
    static Set<String> mapNames(List<String> args) {
        if (args == null) return null;
        Set<String> names = new TreeSet<>();
        if (args.size() == 1 && args.get(0).isBlank()) return names;
        for (int i = 0; i < args.size(); i += 2) {
            String s = args.get(i).strip();
            if (!s.matches("\"[A-Za-z0-9_]+\"")) return null;
            names.add(s.substring(1, s.length() - 1));
        }
        return names;
    }

    /**
     * The arguments up to the bracket that closes at this depth, split on the commas at this depth. In Java code the
     * strings ("...") are skipped. In the scripts they are not: there a quote is often written \\' inside a Java
     * string, and a comma or a bracket inside a script string is rare enough to only make a call unreadable.
     * Null if nothing closes.
     */
    static List<String> topLevel(String s, int from, char close, boolean java) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (java && c == '"') {
                int j = i + 1;
                while (j < s.length() && s.charAt(j) != c) j += s.charAt(j) == '\\' ? 2 : 1;
                cur.append(s, i, Math.min(j + 1, s.length()));
                i = j;
                continue;
            }
            if (c == '(' || c == '[' || c == '{') depth++;
            if (c == ')' || c == ']' || c == '}') {
                if (depth == 0) {
                    if (c != close) return null;
                    parts.add(cur.toString());
                    return parts;
                }
                depth--;
            }
            if (c == ',' && depth == 0) { parts.add(cur.toString()); cur.setLength(0); }
            else cur.append(c);
        }
        return null;
    }

    static int lineOf(String s, int at) {
        int n = 1;
        for (int i = 0; i < at; i++) if (s.charAt(i) == '\n') n++;
        return n;
    }

    static Set<String> placeholdersOf(String text) {
        Set<String> v = new TreeSet<>();
        Matcher m = I18n.PARAM.matcher(text);
        while (m.find()) v.add(m.group(1));
        return v;
    }

    static int count(String text, String piece) {
        int n = 0;
        for (int i = text.indexOf(piece); i >= 0; i = text.indexOf(piece, i + 1)) n++;
        return n;
    }

    static boolean plural(String lang, long n, String category) {
        boolean ok = I18n.pluralCategory(lang, n).equals(category);
        if (!ok) System.out.println("         " + lang + " " + n + ": " + I18n.pluralCategory(lang, n) + ", expected " + category);
        return ok;
    }

    /** True if the language file has a problem whose text contains what (it fails, and for the right reason). */
    static boolean fails(String lang, Map<String, String> bundle, Map<String, String> source, String what) {
        List<String> problems = languageProblems(lang, bundle, source);
        boolean ok = problems.stream().anyMatch(p -> p.contains(what));
        if (!ok) System.out.println("         expected \"" + what + "\", got " + problems);
        return ok;
    }

    static final Set<String> CATEGORIES = Set.of("zero", "one", "two", "few", "many", "other");

    /** The plural forms a language has for whole numbers (I18n.pluralCategory over many numbers). */
    static Set<String> categoriesOf(String lang) {
        Set<String> out = new TreeSet<>();
        for (long n = 0; n <= 1000; n++) out.add(I18n.pluralCategory(lang, n));
        for (long n : new long[]{1_000_000, 2_000_000}) out.add(I18n.pluralCategory(lang, n));
        return out;
    }

    /**
     * What is wrong in a language file, measured against Italian (the language the panel is written in): an empty
     * list if nothing. A key is a plural form when it ends with a CLDR category and Italian has base.other.
     */
    static List<String> languageProblems(String lang, Map<String, String> bundle, Map<String, String> source) {
        List<String> out = new ArrayList<>();
        Set<String> forms = categoriesOf(lang);
        Pattern tag = Pattern.compile("<(/?)([a-zA-Z0-9]+)[^>]*>");
        Set<String> allowedTags = Set.of("strong", "em", "code", "kbd", "br");
        for (Map.Entry<String, String> e : new java.util.TreeMap<>(bundle).entrySet()) {
            String k = e.getKey(), v = e.getValue();
            int dot = k.lastIndexOf('.');
            String last = dot < 0 ? "" : k.substring(dot + 1), base = dot < 0 ? k : k.substring(0, dot);
            boolean pluralForm = CATEGORIES.contains(last) && source.containsKey(base + ".other");
            if (!source.containsKey(k) && !pluralForm) { out.add(k + ": not in Italian"); continue; }
            if (v.isBlank()) out.add(k + ": empty");
            Set<String> expected = new TreeSet<>();
            if (source.containsKey(k)) expected.addAll(placeholdersOf(source.get(k)));
            else for (String c : CATEGORIES) if (source.containsKey(base + "." + c)) expected.addAll(placeholdersOf(source.get(base + "." + c)));
            if (source.containsKey(k) ? !placeholdersOf(v).equals(expected) : !expected.containsAll(placeholdersOf(v)))
                out.add(k + ": {values} " + placeholdersOf(v) + ", Italian " + expected);
            // .other is always there: it is the text used when a form is missing (Polish whole numbers never ask
            // for it, but tn() falls back to it)
            if (pluralForm && !last.equals("other") && !forms.contains(last))
                out.add(k + ": " + lang + " has no \"" + last + "\" form, only " + forms);
            if (pluralForm && !bundle.containsKey(base + ".other")) out.add(k + ": translated without " + base + ".other");
            if (v.contains("yyyy")) {
                try { java.time.format.DateTimeFormatter.ofPattern(v); }
                catch (IllegalArgumentException x) { out.add(k + ": not a date pattern"); }
            }
            if (k.endsWith(".html")) {
                // The .html sentences enter the page as they are: only the text tags, without attributes
                Matcher m = tag.matcher(v);
                while (m.find()) if (!allowedTags.contains(m.group(2).toLowerCase()) || m.group().length() > m.group(2).length() + 3)
                    out.add(k + ": tag " + m.group());
            } else if (!k.startsWith("server.") && v.matches("(?s).*[<>&].*")) {
                // The scripts also put the plain texts inside hand-built HTML: without < > & the text is the same,
                // escaped or not. (The server's messages always go through escape().)
                out.add(k + ": < > & in a plain text");
            }
        }
        return out;
    }
}
