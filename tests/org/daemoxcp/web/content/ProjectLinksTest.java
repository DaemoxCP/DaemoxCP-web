package org.daemoxcp.web.content;

import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The project's and its author's links at the foot of every page of the panel, the sign-in page included (18/12/2026,
 * as in the mail panel): the project's website (28/12/2026), the panel's repository, the DaemoxCP organisation, the author's website, the three ways to
 * donate ("Buy me a coffee", and since 28/12/2026 PayPal and Patreon, the same as the READMEs'), the FreeBSD operating system's site and our trademark notices.
 *
 *  1. The footer (Pages.footer) has exactly those eleven links, in that order, https, each in a new tab without a Referer
 *     (rel="noopener noreferrer": the panel's address stays private), the new tab said to a screen reader, the icon
 *     decorative, inside a navigation landmark with its name; then the notices the trademark owners ask for, word for
 *     word and marked as English; then the copyright line.
 *  2. Every page has the footer once, the sign-in page among them.
 *  3. Their texts are in every language file, English and Italian each in its own words; the line after the copyright
 *     sign names its holder first (until 18/12/2026 it read "(c) 2026 FreeBSD 15 ...", as if the copyright were
 *     FreeBSD's, a trademark of The FreeBSD Foundation); now "for the FreeBSD® 15 operating system", the form the
 *     Foundation's trademark terms ask for (the mark as an adjective before the generic noun, ® at its first use).
 *  4. No other file of the panel writes one of the links; their style is underlined (colour is not the only sign) and
 *     44 px high.
 *  5. No text the project ships (the READMEs, TRADEMARKS.md, the panel's resources) claims a permission or a licence
 *     from a trademark owner: DaemoxCP has none (20/12/2026: the FreeBSD notice claimed one, and was wrong).
 *
 * Anywhere (it reads the sources): java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.ProjectLinksTest
 */
public class ProjectLinksTest {

    static final String[] URLS = {"https://daemoxcp.github.io", "https://github.com/DaemoxCP/DaemoxCP-web", "https://github.com/DaemoxCP",
            "https://t.me/DaemoxCP", "https://t.me/DaemoxCPchat", "https://www.pietrogdamico.com", "https://buymeacoffee.com/pietrogdamico", "https://www.paypal.com/paypalme/pietrogdamico28",
            "https://www.patreon.com/cw/pietrogdamico", "https://www.freebsd.org",
            "https://github.com/DaemoxCP/DaemoxCP-web/blob/main/TRADEMARKS.md"};
    static final String[] KEYS = {"footer.site", "footer.repo", "footer.org", "footer.news", "footer.chat", "footer.author", "footer.coffee", "footer.paypal", "footer.patreon",
            "footer.freebsd",
            "footer.trademarks"};
    /**
     * The sentences the owners ask for on the pages that name them (TRADEMARKS.md, read on their own pages 18/12/2026):
     * the FreeBSD Foundation's mark notice with the first use of its mark (never the sentence its trademark page gives to
     * those it has given permission: DaemoxCP has none, from any owner, section 5), Cloudflare's at the bottom of the first page that names
     * it, the Apache Software Foundation's attribution for Apache Kafka. Word for word, in English in every language.
     */
    static final List<String> NOTICES = List.of(
            "FreeBSD is a registered trademark of The FreeBSD Foundation.",
            "Cloudflare, the Cloudflare logo, and Cloudflare Workers are trademarks and/or registered trademarks of Cloudflare, Inc. in the United States and other jurisdictions.",
            "Apache, Apache Kafka and Kafka are either registered trademarks or trademarks of The Apache Software Foundation in the United States and/or other countries; no endorsement by The Apache Software Foundation is implied by the use of these marks.",
            "DaemoxCP is not affiliated with, sponsored or endorsed by any of them.");
    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The footer ==");
        String footer = Pages.footer();
        Matcher a = Pattern.compile("<a ([^>]*)>(.*?)</a>").matcher(footer);
        List<String[]> links = new ArrayList<>();
        while (a.find()) links.add(new String[]{a.group(1), a.group(2)});
        check("eleven links: " + links.size(), links.size() == URLS.length);
        boolean each = links.size() == URLS.length;
        for (int i = 0; i < links.size() && i < URLS.length; i++) {
            String attrs = links.get(i)[0], inner = links.get(i)[1];
            each &= attrs.contains("href=\"" + URLS[i] + "\"") && attrs.contains("target=\"_blank\"")
                    && attrs.contains("rel=\"noopener noreferrer\"") && inner.contains("{{t:" + KEYS[i] + "}}")
                    && inner.contains("<span class=\"visually-hidden\"> {{t:footer.newTab}}</span>")
                    && inner.matches("<i class=\"fa[bs] fa-[a-z-]+ me-1\" aria-hidden=\"true\"></i>.*");
        }
        check("in this order: the project's website, the repository, the organisation, the Telegram channel and group, the author's website, the coffee, PayPal, Patreon, FreeBSD, the trademarks; https, new tab, "
                + "noopener noreferrer, the new tab said, the icon decorative", each);
        check("the mail panel's footer: dark ground, white text, centred in a container", footer.startsWith(
                "    <footer class=\"footer bg-dark text-white py-3 mt-4\">\n        <div class=\"container text-center\">\n"));
        check("inside a named navigation landmark", footer.contains(
                "<nav class=\"footer-links\" aria-label=\"{{t:footer.links}}\">\n                <ul class=\"list-inline mb-1\">"));
        int nav = footer.indexOf("</nav>"), copy = footer.indexOf("&copy;");
        check("right after the links the owners' notices, marked as English", footer.contains(
                "            </nav>\n            <p class=\"footer-notice mb-2\" lang=\"en\">{{t:footer.notice}}</p>\n"
                + "            <small>&copy; "));
        check("then the copyright line in small type, as in the mail panel, with this year and the text after it",
                nav > 0 && copy > nav && footer.substring(copy).matches(
                        "(?s)&copy; \\d{4} \\{\\{FOOTER_TEXT}}</small>\n        </div>\n    </footer>\n"));
        check("the brand icon only for GitHub, the brand it points at", footer.split("fab ", -1).length - 1 == 1
                && footer.contains("<i class=\"fab fa-github me-1\""));

        System.out.println("\n== 2. Every page ==");
        List<String> without = new ArrayList<>();
        int pages = 0;
        boolean signIn = false;
        try (Stream<Path> s = Files.list(Path.of("src/main/resources/pages"))) {
            for (Path p : s.filter(x -> x.toString().endsWith(".html")).sorted().toList()) {
                pages++;
                String html = Files.readString(p);
                int n = html.split("\\{\\{FOOTER}}", -1).length - 1;
                if (n != 1) without.add(p.getFileName() + " (" + n + ")");
                if (p.getFileName().toString().equals("sign-in.html")) signIn = n == 1;
            }
        }
        check(pages + " pages, each with the footer once" + (without.isEmpty() ? "" : ": not " + without), pages > 20 && without.isEmpty());
        check("the sign-in page among them", signIn);

        // 30/12/2026: the version that runs, said at the bottom of every page after the sign-in; on the sign-in page, which
        // anybody can open, never.
        String version = org.daemoxcp.web.system.PanelInfo.build().version();
        Layout.Viewer someone = new Layout.Viewer("owner", "superadmin", java.util.Set.of());
        boolean said = !version.isEmpty(), kept = true;
        for (String lang : List.of("en", "it")) {
            String signedIn = Layout.expand("{{FOOTER_TEXT}}", lang, java.util.Set.of(), someone), before = Layout.expand("{{FOOTER_TEXT}}", lang, java.util.Set.of(), Layout.Viewer.NOBODY);
            said &= signedIn.contains("DaemoxCP Web " + version + ",");
            kept &= !before.contains(version) && before.contains("DaemoxCP Web,") && !before.contains("{{");
        }
        check("after the sign-in the footer says the version that runs (" + version + ")", said);
        check("  before it, no version", kept);

        System.out.println("\n== 3. The texts ==");
        List<String> missing = new ArrayList<>();
        try (Stream<Path> s = Files.list(Path.of("src/main/resources/lang"))) {
            for (Path p : s.filter(x -> x.toString().endsWith(".json")).sorted().toList()) {
                JSONObject t = new JSONObject(Files.readString(p));
                for (String k : List.of("footer.links", "footer.repo", "footer.org", "footer.news", "footer.chat", "footer.author", "footer.coffee", "footer.paypal", "footer.patreon", "footer.newTab", "footer.text",
                        "footer.freebsd", "footer.trademarks", "footer.notice"))
                    if (t.optString(k).isBlank()) missing.add(p.getFileName() + ":" + k);
                if (!t.optString("footer.text").startsWith("Pietro Giuseppe D'Amico")) missing.add(p.getFileName() + ": footer.text not by its holder first");
                if (!t.optString("footer.textVersion").replace(" {version}", "").equals(t.optString("footer.text"))) missing.add(p.getFileName() + ": footer.textVersion is not footer.text with the version");
            }
        }
        check("in every language file, the line after the copyright sign by its holder first" + (missing.isEmpty() ? "" : ": " + missing), missing.isEmpty());
        JSONObject en = new JSONObject(Files.readString(Path.of("src/main/resources/lang/en.json")));
        JSONObject it = new JSONObject(Files.readString(Path.of("src/main/resources/lang/it.json")));
        boolean own = true;
        for (String k : List.of("footer.links", "footer.repo", "footer.news", "footer.chat", "footer.author", "footer.coffee", "footer.paypal", "footer.patreon", "footer.newTab", "footer.freebsd", "footer.trademarks"))
            own &= !en.getString(k).equals(it.getString(k));
        check("English and Italian each in their own words", own);
        for (String readme : List.of("README.md", "README.it.md")) {
            String text = Files.readString(Path.of(readme));
            check(readme + ": the same three ways to donate as the footer",
                    text.contains("](" + URLS[6] + ")") && text.contains("](" + URLS[7] + ")") && text.contains("](" + URLS[8] + ")"));
            check(readme + ": the Telegram channel and group, as in the footer", text.contains("](" + URLS[3] + ")") && text.contains("](" + URLS[4] + ")"));
        }
        // Italian puts the generic noun first, so there the mark ends the text; only the English words are written here
        // (no Italian in the tests: it.json is read by key).
        check("the copyright line names \"the FreeBSD® 15 operating system\" in English, and ends with the mark in Italian",
                en.getString("footer.text").endsWith(", for the FreeBSD® 15 operating system")
                        && it.getString("footer.text").endsWith(" FreeBSD® 15")
                        && !it.getString("footer.text").equals(en.getString("footer.text")));
        check("the link to the FreeBSD site says the FreeBSD® operating system, the mark last in Italian",
                en.getString("footer.freebsd").equals("The FreeBSD® operating system")
                        && it.getString("footer.freebsd").endsWith(" FreeBSD®")
                        && !it.getString("footer.freebsd").equals(en.getString("footer.freebsd")));
        boolean notices = true;
        for (JSONObject t : List.of(en, it)) for (String n : NOTICES) notices &= t.optString("footer.notice").contains(n);
        check("the owners' notices word for word, in English, in both languages", notices);

        System.out.println("\n== 4. One place, and their style ==");
        List<String> copies = new ArrayList<>();
        try (Stream<Path> s = Files.walk(Path.of("src/main"))) {
            for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
                String name = p.toString();
                if (!(name.endsWith(".java") || name.endsWith(".html") || name.endsWith(".js") || name.endsWith(".json")) ) continue;
                if (name.endsWith("content/Pages.java")) continue;
                String text = Files.readString(p);
                for (String u : URLS) if (text.contains("\"" + u + "\"")) copies.add(p.getFileName() + ": " + u);
            }
        }
        check("no other file writes one of the links (one place, never a copy)" + (copies.isEmpty() ? "" : ": " + copies), copies.isEmpty());
        String css = Files.readString(Path.of("src/main/resources/assets/frame.css"));
        check("GitHub's icon in white only on the footer's dark ground (both themes, as in the mail panel), as GitHub's logo "
                + "terms ask", css.contains(".footer-links .fa-github { color: #fff; }") && !css.contains("fa-github { color: #000; }")
                && !css.contains(".panel-footer"));
        check("underlined, the footer's own colour, 44 px high, the focus seen",
                css.contains(".footer-links a { color: inherit; text-decoration: underline;") && css.contains("min-height: 44px")
                        && css.contains(".footer-links a:focus-visible { outline: 2px solid currentColor;"));

        System.out.println("\n== 5. No permission claimed ==");
        // 20/12/2026: the README, TRADEMARKS.md and the panel's footer said that The FreeBSD Foundation had given its
        // permission for the mark, the sentence the Foundation gives only to those it has given permission. DaemoxCP has
        // no permission, licence or endorsement from any owner: it only installs and configures their software. No text
        // the project ships may say otherwise.
        Pattern claim = Pattern.compile("(?i)with (the )?permission of|used with (the )?permission|is used by [^.]{0,80}"
                + " with|under (a )?licen[cs]e from|licensed by (the )?(FreeBSD|Cloudflare|Apache|Redis|Oracle|F5)");
        List<Path> shipped = new ArrayList<>();
        for (String f : List.of("README.md", "README.it.md", "TRADEMARKS.md", "THIRD-PARTY-NOTICES.md"))
            if (Files.isRegularFile(Path.of(f))) shipped.add(Path.of(f));
        try (java.util.stream.Stream<Path> w = Files.walk(Path.of("src/main/resources"))) {
            w.filter(Files::isRegularFile).filter(f -> f.toString().matches(".*\\.(json|html|js|css|txt|md|properties)"))
                    .forEach(shipped::add);
        }
        List<String> claims = new ArrayList<>();
        for (Path f : shipped) {
            String text = String.join(" ", Files.readString(f).split("\\s+"));
            Matcher c = claim.matcher(text);
            while (c.find()) claims.add(f + ": ..." + text.substring(Math.max(0, c.start() - 40), Math.min(text.length(), c.end() + 40)));
        }
        check("no shipped text claims a permission or a licence from a trademark owner (" + shipped.size() + " files): "
                + claims, claims.isEmpty() && shipped.size() > 10);
        String readme = Files.readString(Path.of("README.md")), marks = Files.readString(Path.of("TRADEMARKS.md"));
        check("the README says under its title that DaemoxCP is not affiliated with The FreeBSD Foundation", readme.contains(
                "FreeBSD is a registered trademark of The FreeBSD Foundation. DaemoxCP is not affiliated with, sponsored or"
                + " endorsed by The FreeBSD Foundation."));
        check("TRADEMARKS.md says it holds no permission, licence or endorsement from any owner",
                String.join(" ", marks.split("\\s+")).contains("It holds no permission, licence or endorsement from any of these owners"));

        System.out.println("\n" + (failed == 0 ? "ALL PASSED" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
