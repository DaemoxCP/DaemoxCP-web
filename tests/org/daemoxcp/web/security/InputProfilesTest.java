package org.daemoxcp.web.security;

import org.daemoxcp.web.system.SmtpClient;
import org.daemoxcp.web.webserver.SecurityUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The profiles of rule r4 in one place (InputProfiles, PAGES-SHAPE.md section 16): each profile takes what r4 allows
 * and refuses the rest exactly as sent, never trimmed; the server's checks are the profiles (an administrator's name, an
 * address wherever the panel takes one); the pages' fields get their attributes from them and no page names a profile
 * that is not there; no field is an email field, whose value the browser trims before a script reads it. The bounds
 * and the cases are written here, never read from the class checked. The browser's side (the patterns compiled as a
 * field's, panelFits) is tests/input-profiles-browser-test.js.
 *
 * From a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.security.InputProfilesTest
 */
public class InputProfilesTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String show(String v) {
        if (v == null) return "null";
        String s = v.length() > 40 ? v.substring(0, 12) + "...(" + v.length() + ")" : v;
        return "\"" + s.replace("\n", "\\n").replace("\t", "\\t") + "\"";
    }

    static final String[] GOOD_NAMES = { "abc", "admin", "Ab1", "a_b-c", "nina2", "A" + "b".repeat(31) };
    static final String[] BAD_NAMES = { "ab", "1abc", "-abc", "_abc", " admin", "admin ", "ad min", "\u00e0dmin", "a".repeat(33),
            "admin\n", "ad.min", "ad@min", "" };
    static final String[] GOOD_ADDRESSES = { "a@b.co", "admin@example.com", "a.b+report@mail.example.co.uk", "x_y%z-1@ex-ample.org",
            "admin@example.xn--p1ai", "l".repeat(64) + "@example.com", "ADMIN@Example.ORG" };
    static final String[] BAD_ADDRESSES = { "a@b.c", ".a@example.com", "a.@example.com", "a..b@example.com", "a!b@example.com",
            "a'b@example.com", "a/b@example.com", " a@example.com", "a@example.com ", "a b@example.com", "a@example", "a@-example.com",
            "a@example-.com", "a@exa_mple.com", "a@example.c0m", "l".repeat(65) + "@example.com",
            "a@" + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(63) + "." + "e".repeat(57) + ".com",
            "\u00e0b@example.com", "a@example.com\n", "a@@example.com", "@example.com", "", null };
    static final String[] GOOD_PASSKEYS = { "Laptop", "My laptop 2", "work-phone_1.b", "L".repeat(32), "a" };
    static final String[] BAD_PASSKEYS = { " Laptop", "Laptop ", "My  laptop", "Laptop (work)", "L".repeat(33), "Lap\ttop", "L\u00e4ptop", "" };

    public static void main(String[] args) throws Exception {
        System.out.println("== The profiles ==");
        InputProfiles.Profile u = InputProfiles.USERNAME, e = InputProfiles.EMAIL, p = InputProfiles.PASSKEY_NAME;
        check("username: 3 to 32, a letter first", u.min() == 3 && u.max() == 32);
        for (String v : GOOD_NAMES) check("  " + show(v) + " taken", u.fits(v));
        for (String v : BAD_NAMES) check("  " + show(v) + " refused, never trimmed", !u.fits(v));
        check("email: 6 to 254", e.min() == 6 && e.max() == 254);
        String longest = "a".repeat(64) + "@" + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(57) + ".com";
        check("  an address of 254 characters taken, " + longest.length(), longest.length() == 254 && e.fits(longest));
        check("  one of 255 refused", !e.fits("a" + longest));
        for (String v : GOOD_ADDRESSES) check("  " + show(v) + " taken", e.fits(v));
        for (String v : BAD_ADDRESSES) check("  " + show(v) + " refused, never trimmed", !e.fits(v));
        check("passkey_name: 1 to 32", p.min() == 1 && p.max() == 32);
        for (String v : GOOD_PASSKEYS) check("  " + show(v) + " taken", p.fits(v));
        for (String v : BAD_PASSKEYS) check("  " + show(v) + " refused, never trimmed", !p.fits(v));
        // A profile whose own pattern takes anything: r4's first check still refuses what is not printable ASCII, and a
        // pattern that needs a quote or an angle bracket still lands in its attribute escaped.
        InputProfiles.Profile any = new InputProfiles.Profile("any", ".*", 0, 10, "off", "text");
        check("printable ASCII first, whatever the pattern: a tab, an accent, a control character refused; a space taken",
                !any.fits("a\tb") && !any.fits("\u00e0") && !any.fits("a\u0007") && !any.fits("a\u007f") && any.fits("a b~"));
        InputProfiles.Profile quoted = new InputProfiles.Profile("quoted", "a\"<b>&", 1, 5, "x\"y", "text");
        check("  a pattern's \" < > & escaped in its attribute, the autocomplete's too (" + quoted.attributes().substring(0, 40) + "...)",
                quoted.attributes().startsWith("pattern=\"a&quot;&lt;b&gt;&amp;\" ") && quoted.attributes().contains("autocomplete=\"x&quot;y\""));
        check("the names the pages write", InputProfiles.named("username") == u && InputProfiles.named("email") == e
                && InputProfiles.named("passkey_name") == p && InputProfiles.named("nothing") == null && InputProfiles.named(null) == null);

        System.out.println("\n== The server's checks are the profiles ==");
        boolean same = true;
        for (String[] set : new String[][] { GOOD_NAMES, BAD_NAMES }) for (String v : set) same &= SecurityUtils.isValidUsername(v) == u.fits(v);
        check("an administrator's name (SecurityUtils.isValidUsername, RootGate's check too): the profile username", same);
        same = true;
        for (String[] set : new String[][] { GOOD_ADDRESSES, BAD_ADDRESSES }) for (String v : set) same &= SmtpClient.isValidEmail(v) == e.fits(v);
        check("an address (SmtpClient.isValidEmail: the sign-in, the account, the administrators, the mail, the reports): the profile email", same);
        check("  until 06/12/2026 the local part took ! ' / = ? and more: refused now", !SmtpClient.isValidEmail("a!b@example.com")
                && !SmtpClient.isValidEmail("a'b@example.com") && !SmtpClient.isValidEmail("a=b@example.com"));

        System.out.println("\n== The pages' fields ==");
        String a = e.attributes();
        check("the attributes: the pattern, the lengths, how it is filled in, the keyboard (" + a.length() + " characters)",
                a.contains("pattern=\"" + e.pattern() + "\"") && a.contains("minlength=\"6\"") && a.contains("maxlength=\"254\"")
                && a.contains("autocomplete=\"email\"") && a.contains("inputmode=\"email\"") && a.contains("spellcheck=\"false\"")
                && a.contains("autocapitalize=\"off\"") && a.contains("autocorrect=\"off\""));
        String page = "<input id=\"a\" {{input:email}}><input id=\"b\" {{input:email:off}}><input id=\"c\" {{input:nothing}}>"
                + "<input id=\"d\" {{input:username:on}}>";
        String out = InputProfiles.expand(page);
        check("{{input:email}} the profile's attributes", out.contains("<input id=\"a\" " + e.attributes() + ">"));
        check("{{input:email:off}} the same with autocomplete off", out.contains("<input id=\"b\" " + e.attributes("off") + ">")
                && e.attributes("off").contains("autocomplete=\"off\""));
        check("a name that is no profile, or another autocomplete, left as written", out.contains("{{input:nothing}}")
                && out.contains("{{input:username:on}}"));
        String t = InputProfiles.template();
        check("the template for the fields a script makes: every profile once, with its attributes, never shown",
                t.startsWith("<template id=\"panelInputProfiles\">") && t.contains("<input data-profile=\"username\" " + u.attributes() + ">")
                && t.contains("<input data-profile=\"email\" " + e.attributes() + ">")
                && t.contains("<input data-profile=\"passkey_name\" " + p.attributes() + ">") && t.contains("<input data-profile=\"ftp_name\" ")
                && t.contains("<input data-profile=\"ftp_folder\" ") && t.contains("<input data-profile=\"ip_address\" ")
                && t.contains("<input data-profile=\"ban_note\" ") && t.split("<input ", -1).length - 1 == 7);
        String framed = org.daemoxcp.web.content.Layout.expand("<body>{{LAYOUT:home}}<main></main></body>", "en", java.util.Set.of(),
                org.daemoxcp.web.content.Layout.Viewer.NOBODY);
        check("  in every page with the frame, once", framed.split("id=\"panelInputProfiles\"", -1).length - 1 == 1);
        String withField = org.daemoxcp.web.content.Layout.expand("<body>{{LAYOUT:home}}<main><input id=\"x\" {{input:email:off}}></main></body>",
                "en", java.util.Set.of(), org.daemoxcp.web.content.Layout.Viewer.NOBODY);
        check("  a page's {{input:email:off}} through the frame (as PageRenderer and PageGenerator send it): the profile's attributes",
                withField.contains("<input id=\"x\" " + e.attributes("off") + ">") && !withField.contains("{{input:"));
        Path pages = Path.of("src/main/resources/pages");
        if (!Files.isDirectory(pages)) {
            check("the pages are here (run from the folder with src/)", false);
        } else {
            int fields = 0;
            StringBuilder unknown = new StringBuilder(), email = new StringBuilder();
            try (Stream<Path> all = Files.list(pages)) {
                for (Path f : all.filter(x -> x.toString().endsWith(".html")).sorted().toList()) {
                    String html = Files.readString(f);
                    Matcher m = Pattern.compile("\\{\\{input:([^}]*)\\}\\}").matcher(html);
                    while (m.find()) {
                        fields++;
                        String[] parts = m.group(1).split(":", -1);
                        if (InputProfiles.named(parts[0]) == null || parts.length > 2 || parts.length == 2 && !parts[1].equals("off"))
                            unknown.append(' ').append(f.getFileName()).append(':').append(m.group(1));
                    }
                    if (html.contains("type=\"email\"")) email.append(' ').append(f.getFileName());
                    if (InputProfiles.expand(html).contains("{{input:")) unknown.append(' ').append(f.getFileName()).append(" (left)");
                }
            }
            check(fields + " fields with a profile, each a profile that is there" + unknown, fields >= 7 && unknown.isEmpty());
            try (Stream<Path> all = Files.walk(Path.of("src/main/resources/assets"))) {
                for (Path f : all.filter(x -> x.toString().endsWith(".js")).sorted().toList())
                    if (Files.readString(f).contains("type=\"email\"")) email.append(' ').append(f.getFileName());
            }
            check("no email field, in a page or made by a script: the browser trims its value before a script reads it, and r4"
                    + " refuses what has a space" + email, email.isEmpty());
        }

        System.out.println("\n== No copy of the rules ==");
        Path src = Path.of("src/main/java");
        if (Files.isDirectory(src)) {
            StringBuilder copies = new StringBuilder();
            try (Stream<Path> all = Files.walk(src)) {
                for (Path f : all.filter(x -> x.toString().endsWith(".java")).toList()) {
                    if (f.getFileName().toString().equals("InputProfiles.java")) continue;
                    String java = Files.readString(f);
                    if (java.contains("{3,50}") || java.contains("[A-Za-z0-9._%+") || java.contains("[a-zA-Z0-9_-]{3"))
                        copies.append(' ').append(f.getFileName());
                }
            }
            check("no class keeps a rule of its own for a name or an address" + copies, copies.isEmpty());
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
