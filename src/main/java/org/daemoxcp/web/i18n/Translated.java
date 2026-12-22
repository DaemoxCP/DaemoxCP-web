package org.daemoxcp.web.i18n;

import org.json.JSONObject;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * A text in every language of the panel, made when it is said and kept as such (a site's last request, saved): whoever
 * reads it later gets it in their own language, whatever the language of the one who caused it (or none, a renewal of
 * the panel's own), and the panel's logs in English. Words from elsewhere (a program's output, an exception's message)
 * are the same in each language. Immutable.
 */
public final class Translated {

    private final Map<String, String> texts;

    private Translated(Map<String, String> texts) {
        this.texts = Collections.unmodifiableMap(texts);
    }

    /** A text of the panel's. */
    public static Translated of(String key) {
        return of(key, Map.of());
    }

    /** A text of the panel's with its values, each said in the same language (a value may itself be a Translated). */
    public static Translated of(String key, Map<String, ?> values) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String lang : I18n.LANGUAGES) {
            Map<String, String> v = new LinkedHashMap<>();
            for (Map.Entry<String, ?> e : values.entrySet())
                v.put(e.getKey(), e.getValue() instanceof Translated t ? t.in(lang) : String.valueOf(e.getValue()));
            out.put(lang, I18n.t(lang, key, v));
        }
        return new Translated(out);
    }

    /** Words from elsewhere: the same in every language. */
    public static Translated words(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String lang : I18n.LANGUAGES) out.put(lang, text == null ? "" : text);
        return new Translated(out);
    }

    /**
     * What a code that translates with {@link I18n#tr} says, run once in each language; null when it says nothing (null)
     * in the first. It must say the same thing in each, only in its words.
     */
    public static Translated each(Supplier<String> said) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String lang : I18n.LANGUAGES) {
            String s = I18n.inLanguage(lang, said);
            if (s == null) return null;
            out.put(lang, s);
        }
        return new Translated(out);
    }

    /** In this language; in the panel's fallback language when it has none. */
    public String in(String lang) {
        String s = texts.get(lang);
        if (s == null) s = texts.get(I18n.FALLBACK_LANGUAGE);
        return s == null ? texts.values().stream().findFirst().orElse("") : s;
    }

    /** In the language of the current request (of the process, outside a request). */
    public String here() {
        return in(I18n.current());
    }

    /** For the panel's logs, journals and audit log: English. */
    public String english() {
        return in("en");
    }

    /** Each language's text changed the same way. */
    public Translated map(UnaryOperator<String> f) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : texts.entrySet()) out.put(e.getKey(), f.apply(e.getValue()));
        return new Translated(out);
    }

    /** As kept: {"it": "...", "en": "..."}. */
    public JSONObject json() {
        return new JSONObject(texts);
    }

    /**
     * As kept back: an object of the languages' texts (only the panel's languages, each a string); a plain string, as
     * written before the texts were kept in each language, is words. Null for nothing.
     */
    public static Translated kept(Object kept) {
        if (kept instanceof String s) return s.isEmpty() ? null : words(s);
        if (!(kept instanceof JSONObject o) || o.isEmpty()) return null;
        Map<String, String> out = new LinkedHashMap<>();
        for (String lang : I18n.LANGUAGES) if (o.opt(lang) instanceof String s) out.put(lang, s);
        return out.isEmpty() ? null : new Translated(out);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Translated t && texts.equals(t.texts);
    }

    @Override
    public int hashCode() {
        return Objects.hash(texts);
    }

    /** English, as in the logs. */
    @Override
    public String toString() {
        return english();
    }
}
