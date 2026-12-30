package org.daemoxcp.web.security;

import org.daemoxcp.web.i18n.I18n;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The profiles of rule r4 in one place: for each kind of value the characters allowed and its shortest and longest
 * length, which feed both the server's checks ({@link Profile#fits}) and the pages' fields ({{input:NAME}} in a page,
 * replaced by {@link Profile#attributes}: pattern, minlength, maxlength, autocomplete, inputmode). The pages' scripts
 * check a value against its own field's attributes (panelFits in panel.js), never a copy of the rule of their own.
 *
 * <p>A value that does not fit is refused, never cleaned, trimmed or corrected: printable ASCII first
 * ({@code [\x20-\x7E]}), then the profile's whitelist; the lengths count code points, which for ASCII are characters.
 * Until 06/12/2026 the administrators' names were checked as {@code [a-zA-Z0-9_-]{3,50}} in two places (SecurityUtils and
 * the console's form), the addresses with every character RFC 5322 allows before the {@code @} (SmtpClient) except on
 * the Cloudflare page, which had r4's own, and each page's script kept a copy of its own.
 *
 * <p>The patterns are written so that a browser compiles them as Java does: a field's pattern is compiled with the
 * {@code v} flag, where a {@code -} in brackets must be escaped and, outside brackets, must not be (InputProfilesTest
 * compiles them as a browser does).
 */
public final class InputProfiles {

    private InputProfiles() {}

    /** Printable ASCII, every profile's first check (rule r4). */
    private static final Pattern PRINTABLE = Pattern.compile("[\\x20-\\x7E]*");

    /**
     * One kind of value: its name (as the pages write it in {{input:NAME}}), the pattern of the whole value, its
     * lengths, and how a browser fills it in and which keyboard it shows.
     */
    public record Profile(String name, String pattern, int min, int max, String autocomplete, String inputmode) {

        /** The value exactly as sent fits: printable ASCII, between min and max characters, the pattern whole. */
        public boolean fits(String value) {
            return value != null && value.length() >= min && value.length() <= max
                    && PRINTABLE.matcher(value).matches() && compiled(this).matcher(value).matches();
        }

        /**
         * The field's attributes, ready for a page's input tag: what the server checks, said to the browser (and to a
         * screen reader, through the field's own validity). Quoted and escaped for an HTML attribute.
         */
        public String attributes() {
            return attributes(autocomplete);
        }

        /** The same with another autocomplete: "off" for a value that is not the user's own (another's address). */
        public String attributes(String autocomplete) {
            return "pattern=\"" + I18n.escapeHtml(pattern) + "\" minlength=\"" + min + "\" maxlength=\"" + max
                    + "\" autocomplete=\"" + I18n.escapeHtml(autocomplete) + "\" inputmode=\"" + I18n.escapeHtml(inputmode)
                    + "\" autocapitalize=\"off\" autocorrect=\"off\" spellcheck=\"false\"";
        }
    }

    /**
     * An administrator's name (profile username): a letter, then letters, digits, {@code -} and {@code _}; 3 to 32.
     */
    public static final Profile USERNAME = new Profile("username", "[A-Za-z][A-Za-z0-9_\\-]*", 3, 32, "username", "text");

    /**
     * An address (profile email): letters, digits and {@code . _ % + -} before the {@code @}, at most 64, never a dot
     * at either end of it or two in a row; then a domain of labels of 1 to 63 letters, digits and hyphens, neither
     * starting nor ending with a hyphen, and a top-level domain of letters or an {@code xn--} label; 6 to 254 in all.
     */
    public static final Profile EMAIL = new Profile("email",
            "(?=[A-Za-z0-9._%+\\-]{1,64}@)[A-Za-z0-9_%+\\-]+(\\.[A-Za-z0-9_%+\\-]+)*@"
                    + "([A-Za-z0-9]([A-Za-z0-9\\-]{0,61}[A-Za-z0-9])?\\.)+([A-Za-z]{2,63}|xn--[A-Za-z0-9\\-]{1,59})",
            6, 254, "email", "email");

    /**
     * A passkey's name (profile passkey_name): letters, digits, {@code . _ -}, words separated by a single space; 1 to
     * 32. A name not given is "Passkey" (AuthHandlers.PasskeyRegister).
     */
    public static final Profile PASSKEY_NAME = new Profile("passkey_name", "[A-Za-z0-9._\\-]+( [A-Za-z0-9._\\-]+)*", 1, 32, "off", "text");

    /** An FTP user's name (24/12/2026): lowercase, it never needs quoting in a client or in a file; 3 to 32. */
    public static final Profile FTP_NAME = new Profile("ftp_name", "[a-z][a-z0-9_\\-]*", 3, 32, "off", "text");

    /**
     * The folder an FTP user is kept in, below the site's public_html: up to eight names of letters, digits and
     * {@code . _ -}, none starting with a dot (never "..", never a hidden folder) nor with a hyphen.
     */
    public static final Profile FTP_FOLDER = new Profile("ftp_folder",
            "[A-Za-z0-9_][A-Za-z0-9._\\-]{0,63}(/[A-Za-z0-9_][A-Za-z0-9._\\-]{0,63}){0,7}", 1, 255, "off", "text");

    /** An IPv4 or IPv6 address, or a network with its prefix (28/12/2026): BanList.read says what of it is right. */
    public static final Profile IP_ADDRESS = new Profile("ip_address", BanList.ADDRESS_PATTERN, 2, BanList.LONGEST_ADDRESS, "off", "text");

    /** Why an address is banned by hand, for who reads the list later. */
    public static final Profile BAN_NOTE = new Profile("ban_note", BanList.NOTE_PATTERN, 1, BanList.LONGEST_NOTE, "off", "text");

    private static final Map<String, Profile> ALL = new LinkedHashMap<>();
    private static final Map<String, Pattern> COMPILED = new java.util.concurrent.ConcurrentHashMap<>();
    static {
        for (Profile p : new Profile[] { USERNAME, EMAIL, PASSKEY_NAME, FTP_NAME, FTP_FOLDER, IP_ADDRESS, BAN_NOTE }) ALL.put(p.name(), p);
    }

    /** The profile of that name, or null. */
    public static Profile named(String name) {
        return name == null ? null : ALL.get(name);
    }

    /** Every profile, in the order above. */
    public static java.util.Collection<Profile> all() {
        return java.util.Collections.unmodifiableCollection(ALL.values());
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{input:([a-z_]{1,40})(?::(off))?\\}\\}");

    /**
     * A page with each {{input:NAME}} replaced by that profile's attributes, {{input:NAME:off}} with autocomplete off
     * (a value that is not the user's own: the browser offers none of theirs). A name that is no profile is a mistake
     * in the page: it stays as written, and InputProfilesTest finds it in every page.
     */
    public static String expand(String page) {
        if (page == null || !page.contains("{{input:")) return page;
        return PLACEHOLDER.matcher(page).replaceAll(m -> {
            Profile p = named(m.group(1));
            String a = p == null ? m.group() : m.group(2) != null ? p.attributes(m.group(2)) : p.attributes();
            return java.util.regex.Matcher.quoteReplacement(a);
        });
    }

    /**
     * Every profile as a field of a template, once in each page (Layout): a field a page's script makes takes its
     * attributes from there (panelInputAttrs in panel.js), as a field written in the page takes them from
     * {{input:NAME}}. Never shown, never sent.
     */
    public static String template() {
        StringBuilder b = new StringBuilder("<template id=\"panelInputProfiles\">");
        for (Profile p : ALL.values()) b.append("<input data-profile=\"").append(p.name()).append("\" ").append(p.attributes()).append('>');
        return b.append("</template>\n").toString();
    }

    private static Pattern compiled(Profile p) {
        return COMPILED.computeIfAbsent(p.pattern(), Pattern::compile);
    }
}
