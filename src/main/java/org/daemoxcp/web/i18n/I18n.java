package org.daemoxcp.web.i18n;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The interface languages: Italian and English.
 *
 * The texts are only in lang/it.json and lang/en.json, inside the jar, with the same keys
 * (I18nTest checks it). Pages write {{t:key}} where a text goes and the server replaces
 * it on every request, already as safe HTML; scripts call t('key') and read the
 * same dictionary from /i18n/(language).js, which the browser keeps in cache.
 *
 * The language of a request: the one saved in the account, if there is a session; then the
 * __Host-lang cookie (the choice made on this browser, even before logging in); then the
 * browser language (Accept-Language); and for a browser that asks for neither Italian nor
 * English, English.
 */
public final class I18n {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(I18n.class.getName());

    public static final List<String> LANGUAGES = List.of("it", "en");
    /** The language the panel is written in: a text missing in English is shown in Italian. */
    public static final String SOURCE_LANGUAGE = "it";
    /** For a browser that asks for neither Italian nor English. */
    public static final String FALLBACK_LANGUAGE = "en";
    public static final String COOKIE = "__Host-lang";

    static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.-]{1,120}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{t:([A-Za-z0-9_.-]{1,120})\\}\\}");
    static final Pattern PARAM = Pattern.compile("\\{([A-Za-z0-9_]{1,40})\\}");

    private static final Map<String, Map<String, String>> BUNDLES = new LinkedHashMap<>();
    private static final Map<String, String> SCRIPTS = new LinkedHashMap<>();
    private static final Map<String, String> VERSIONS = new LinkedHashMap<>();
    private static final List<String> PROBLEMS = new ArrayList<>();
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    static {
        // Italian first: English takes from there the texts it does not have yet.
        for (String lang : LANGUAGES) BUNDLES.put(lang, load(lang));
        for (String lang : LANGUAGES) {
            String script = buildScript(lang);
            SCRIPTS.put(lang, script);
            VERSIONS.put(lang, sha256(script).substring(0, 12));
        }
    }

    private I18n() {}

    /**
     * A language file. If it is broken the panel does not stop: the problem is written down (the
     * tests read it from problems()) and it goes on with what there is, showing the keys in place
     * of the missing texts.
     */
    private static Map<String, String> load(String lang) {
        String path = "/lang/" + lang + ".json";
        Map<String, String> bundle = new TreeMap<>();
        int before = PROBLEMS.size();
        try (InputStream in = I18n.class.getResourceAsStream(path)) {
            if (in == null) {
                PROBLEMS.add(path + ": missing from the jar");
                return Collections.unmodifiableMap(bundle);
            }
            JSONObject json = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            for (String key : json.keySet()) {
                Object value = json.get(key);
                if (!KEY.matcher(key).matches()) PROBLEMS.add(path + ": invalid key \"" + key + "\"");
                else if (!(value instanceof String text)) PROBLEMS.add(path + ": \"" + key + "\" is not a string");
                else bundle.put(key, text);
            }
        } catch (Exception e) {
            PROBLEMS.add(path + ": " + e.getMessage());
        }
        for (String p : PROBLEMS.subList(before, PROBLEMS.size())) LOGGER.warning("[i18n] " + p);
        return Collections.unmodifiableMap(bundle);
    }

    /** The problems found reading the language files: empty if everything is fine. */
    public static List<String> problems() {
        return List.copyOf(PROBLEMS);
    }

    /** The dictionary of a language, only the texts it really has (for the tests). */
    public static Map<String, String> bundle(String lang) {
        return BUNDLES.getOrDefault(lang, Map.of());
    }

    /** The language if it is one of the panel's, otherwise the one it is written in. */
    public static String normalize(String lang) {
        return lang != null && LANGUAGES.contains(lang) ? lang : SOURCE_LANGUAGE;
    }

    /** A text in the requested language; if missing, in Italian; if missing there too, the key itself. */
    public static String t(String lang, String key) {
        String text = BUNDLES.get(normalize(lang)).get(key);
        if (text == null) text = BUNDLES.get(SOURCE_LANGUAGE).get(key);
        return text != null ? text : key;
    }

    /** A text with its values: {name} becomes params.get("name"). The result is not HTML. */
    public static String t(String lang, String key, Map<String, ?> params) {
        return format(t(lang, key), params);
    }

    static String format(String text, Map<String, ?> params) {
        if (params == null || params.isEmpty()) return text;
        Matcher m = PARAM.matcher(text);
        StringBuilder out = new StringBuilder(text.length() + 32);
        while (m.find()) {
            Object value = params.get(m.group(1));
            m.appendReplacement(out, Matcher.quoteReplacement(value == null ? m.group(0) : String.valueOf(value)));
        }
        m.appendTail(out);
        return out.toString();
    }

    /**
     * The substitutions of every page: {{t:key}} with the text already as safe HTML (it also works
     * inside an attribute), {{lang}} with the language, {{i18nVersion}} with the fingerprint of the
     * dictionary (for the address of /i18n/(language).js: when a text changes the address changes,
     * and the browser does not use the old one in cache). In scripts {{t:...}} is not used: there
     * t('key').
     *
     * Keys that end in ".html" go in as they are: they are sentences with some bold text or a
     * command inside (strong, em, code, kbd, br), which cannot be split into pieces because the
     * word order changes from one language to another. They are in the panel's language files,
     * they never come from whoever uses the panel, and I18nTest checks that they have no
     * other tags.
     */
    public static String render(String html, String lang) {
        String l = normalize(lang);
        Matcher m = PLACEHOLDER.matcher(html);
        StringBuilder out = new StringBuilder(html.length() + 1024);
        while (m.find()) {
            String text = t(l, m.group(1));
            m.appendReplacement(out, Matcher.quoteReplacement(m.group(1).endsWith(".html") ? text : escapeHtml(text)));
        }
        m.appendTail(out);
        return out.toString().replace("{{lang}}", l).replace("{{i18nVersion}}", VERSIONS.get(l));
    }

    /** The dictionary for the page scripts, with t() and tn(): it is what /i18n/(language).js serves. */
    public static String script(String lang) {
        return SCRIPTS.get(normalize(lang));
    }

    public static String version(String lang) {
        return VERSIONS.get(normalize(lang));
    }

    private static String buildScript(String lang) {
        // Complete: what English does not have yet it takes from Italian, like t() above.
        Map<String, String> all = new TreeMap<>(BUNDLES.get(SOURCE_LANGUAGE));
        all.putAll(BUNDLES.get(lang));
        return "window.I18N_LANG=" + JSONObject.quote(lang) + ";\n"
             + "window.I18N=" + new JSONObject(all) + ";\n"
             + T_FUNCTIONS;
    }

    /**
     * t(key, values) and tn(key, number, values) for the scripts. tn picks key.one or
     * key.other: Italian and English have the same rule (one, otherwise many), and the number
     * is already among the values as {n}. The values go in as they are: the result is text, to
     * be set with textContent or passed through escHtml() before innerHTML.
     */
    private static final String T_FUNCTIONS = """
        function t(key, params) {
            var text = Object.prototype.hasOwnProperty.call(window.I18N, key) ? window.I18N[key] : key;
            if (!params) return text;
            return text.replace(/\\{([A-Za-z0-9_]{1,40})\\}/g, function (all, name) {
                return Object.prototype.hasOwnProperty.call(params, name) && params[name] != null ? String(params[name]) : all;
            });
        }
        // A text inside hand-built HTML (innerHTML, an attribute in either kind of quotes): the one escaper of every page
        // (OneHtmlEscaperTest). null and undefined are no text.
        function escHtml(text) {
            return String(text == null ? '' : text).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
                .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
        }
        // A count the panel read, or "-" when it did not read it (null, missing): never a 0 in its place (MAIL-PARITY.md
        // stage 6, from DaemoxCP Mail's pull request 354).
        function shownCount(value) {
            return typeof value === 'number' ? String(value) : '-';
        }
        function tn(key, count, params) {
            var values = Object.assign({ n: count }, params || {});
            return t(key + (count === 1 ? '.one' : '.other'), values);
        }
        // A count in its sentence: as tn when read, the "other" form with "-" when not (shownCount).
        function tnShown(key, count, params) {
            return typeof count === 'number' ? tn(key, count, params) : t(key + '.other', Object.assign({}, params || {}, { n: '-' }));
        }
        // The phrase translated as nodes: where there is {name} and params.name is an element (a <code>
        // with a path, a badge), that element goes there; the rest is text. This way the phrase stays
        // whole in its language and nothing becomes HTML: el.append(...tNodes('key', { file: code })).
        function tNodes(key, params) {
            var text = Object.prototype.hasOwnProperty.call(window.I18N, key) ? window.I18N[key] : key;
            var nodes = [], re = /\\{([A-Za-z0-9_]{1,40})\\}/g, last = 0, m;
            while ((m = re.exec(text)) !== null) {
                if (m.index > last) nodes.push(document.createTextNode(text.slice(last, m.index)));
                var v = params && Object.prototype.hasOwnProperty.call(params, m[1]) ? params[m[1]] : m[0];
                nodes.push(v instanceof Node ? v : document.createTextNode(String(v)));
                last = re.lastIndex;
            }
            if (last < text.length) nodes.push(document.createTextNode(text.slice(last)));
            return nodes;
        }
        """;

    // ---------- the language of the current request, for the server's messages ----------

    /**
     * The language of the request this thread is serving: SSLWebServer sets it at the entry of
     * every handler (addContext) and removes it at the exit. So the server code translates its
     * messages with tr() without passing the language from function to function. A job that
     * continues on another thread carries it along: current() at the start, setCurrent() in the
     * new thread.
     */
    public static void setCurrent(String lang) {
        CURRENT.set(normalize(lang));
    }

    public static void clearCurrent() {
        CURRENT.remove();
    }

    /** What the code says with this language as the current one; the current one of before put back after. */
    public static <T> T inLanguage(String lang, java.util.function.Supplier<T> code) {
        String before = CURRENT.get();
        CURRENT.set(normalize(lang));
        try {
            return code.get();
        } finally {
            if (before == null) CURRENT.remove();
            else CURRENT.set(before);
        }
    }

    /** The language of the current request; outside a request (startup, tests), Italian. */
    public static String current() {
        String lang = CURRENT.get();
        return lang != null ? lang : processLanguage != null ? processLanguage : SOURCE_LANGUAGE;
    }

    /**
     * A day in the current language, as the pages write it (panel.js panelDate): "Sep 29, 2026", "29 set 2026". Before
     * 21/12/2026 the server wrote "29/09/2026" in every language, which an English reader takes for the 9th of a 29th
     * month at best.
     */
    public static String date(java.time.LocalDate day) {
        return day.format(java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
                .withLocale(Locale.forLanguageTag(current())));
    }

    /** A moment in the current language, as the pages write it (panelDateTime); with the seconds for a job's log. */
    public static String dateTime(java.time.ZonedDateTime when, boolean seconds) {
        return when.format(java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM,
                seconds ? java.time.format.FormatStyle.MEDIUM : java.time.format.FormatStyle.SHORT).withLocale(Locale.forLanguageTag(current())));
    }

    /** The language of the process outside a request: the console's (ConsoleCommands.chooseConsoleLanguage), or null. */
    private static volatile String processLanguage = null;

    /** The console sets it once (ConsoleLanguage): every console text follows it without passing it around. */
    public static void setProcessLanguage(String lang) {
        processLanguage = normalize(lang);
    }

    /** A text in the language of the current request. */
    public static String tr(String key) {
        return t(current(), key);
    }

    /** A text with its values in the language of the current request. The result is not HTML. */
    public static String tr(String key, Map<String, ?> params) {
        return t(current(), key, params);
    }

    /** Like tn() in the scripts: key.one or key.other depending on the number, which goes in as {n}. */
    public static String trn(String key, long count, Map<String, ?> params) {
        Map<String, Object> values = new java.util.HashMap<>(params);
        values.put("n", count);
        return t(current(), key + (count == 1 ? ".one" : ".other"), values);
    }

    /**
     * The job with the language of whoever requested it, for a thread that starts now and ends later
     * (the jobs on the package queue, the long jobs): its messages come out in that language.
     */
    public static Runnable withCurrent(Runnable job) {
        String lang = current();
        return () -> {
            setCurrent(lang);
            try {
                job.run();
            } finally {
                clearCurrent();
            }
        };
    }

    // ---------- the language of a request ----------

    /**
     * The language of this request. saved is the account's one (null before logging in or if it
     * was never chosen): it wins over everything, so the choice follows the administrator on
     * every browser.
     */
    public static String languageOf(HttpExchange exchange, String saved) {
        if (saved != null && LANGUAGES.contains(saved)) return saved;
        String fromCookie = fromCookie(exchange.getRequestHeaders().get("Cookie"));
        if (fromCookie != null) return fromCookie;
        return fromAcceptLanguage(exchange.getRequestHeaders().getFirst("Accept-Language"));
    }

    /** The value of the language cookie, if it is a panel language. */
    public static String fromCookie(List<String> cookieHeaders) {
        if (cookieHeaders == null) return null;
        for (String header : cookieHeaders) {
            for (String pair : header.split(";")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && pair.substring(0, eq).trim().equals(COOKIE)) {
                    String value = pair.substring(eq + 1).trim();
                    if (LANGUAGES.contains(value)) return value;
                }
            }
        }
        return null;
    }

    /**
     * The language the browser prefers among the panel's ones, by the q weights ("it-IT,it;q=0.9,
     * en;q=0.8"); on a tie the one written first wins. Neither of the two: English.
     */
    public static String fromAcceptLanguage(String header) {
        if (header == null || header.isBlank()) return FALLBACK_LANGUAGE;
        if (header.length() > 1000) header = header.substring(0, 1000);
        String best = null;
        double bestWeight = 0;
        for (String part : header.split(",")) {
            String[] bits = part.trim().split(";");
            String primary = bits[0].trim().toLowerCase(Locale.ROOT).split("-")[0];
            double weight = 1.0;
            for (int i = 1; i < bits.length; i++) {
                String param = bits[i].trim();
                if (param.startsWith("q=")) {
                    try {
                        weight = Double.parseDouble(param.substring(2));
                    } catch (NumberFormatException e) {
                        weight = 0;
                    }
                }
            }
            if (LANGUAGES.contains(primary) && weight > bestWeight) {
                best = primary;
                bestWeight = weight;
            }
        }
        return best != null ? best : FALLBACK_LANGUAGE;
    }

    /** The language cookie: one year, only over HTTPS, never readable by scripts. */
    public static String cookieHeader(String lang) {
        return COOKIE + "=" + normalize(lang) + "; Path=/; Max-Age=31536000; Secure; HttpOnly; SameSite=Lax";
    }

    // ---------- small tools ----------

    /**
     * A text inside HTML the server builds (an element's text, an attribute in either kind of quotes): the panel's one
     * escaper on the Java side, as escHtml is the pages' (OneHtmlEscaperTest). null is no text.
     */
    public static String escapeHtml(String text) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "000000000000";
        }
    }
}
