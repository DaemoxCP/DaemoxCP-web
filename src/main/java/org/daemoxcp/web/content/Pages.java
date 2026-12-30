package org.daemoxcp.web.content;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Year;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pages that live as files of their own (CLASS-SPLIT.md, stage 2): their HTML in src/main/resources/pages/, their
 * script and style in /assets/ (Assets), nothing written inside the HTML. They are served with the strict
 * Content-Security-Policy (SSLWebServer.STRICT_CSP); PageAssetsTest fails on any script, event attribute or style
 * attribute left in one.
 *
 * Expanded here:
 * <ul>
 *   <li>{{HEAD:page}}: the head every panel page shares (the texts, the theme before drawing, Bootstrap, Font
 *       Awesome, the panel's styles, the page's own if it has them, panel.js); the page writes its own title after
 *       it;</li>
 *   <li>{{SCRIPTS:page}}: Bootstrap's script and the page's own. The CSRF token's field the page writes where it
 *       has it (inside a form, or before this). {{SCRIPTS:page:a.js,b.js}} loads the shared files a.js and b.js
 *       between the two, in that order: a page's script can call what they define as soon as it runs;</li>
 *   <li>{{NEW_PASSWORD:id}}: the field of a new password, to be seen, generated and copied, and {{NEW_PASSWORD_SAVED}}:
 *       the card that says it once after it is saved. The page loads databases.js, which has their actions;</li>
 *   <li>{{FOOTER}}: the footer, with this year;</li>
 *   <li>{{ASSET:name}}: the address of an asset, with its fingerprint.</li>
 * </ul>
 * The rest ({{LAYOUT:page}}, {{LANGUAGE_SWITCH}}, {{t:key}}, {{lang}}, {{CSRF_TOKEN}}) is completed on every request,
 * as for every page (PageRenderer).
 */
public final class Pages {

    private Pages() {}

    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final Pattern HEAD = Pattern.compile("\\{\\{HEAD:([a-z0-9-]+)\\}\\}");
    private static final Pattern SCRIPTS = Pattern.compile("\\{\\{SCRIPTS:([a-z0-9-]+)(?::([a-z0-9.,-]+))?\\}\\}");
    private static final Pattern ASSET = Pattern.compile("\\{\\{ASSET:([a-z0-9/.-]+)\\}\\}");
    private static final Pattern NEW_PASSWORD = Pattern.compile("\\{\\{NEW_PASSWORD:([A-Za-z]{1,40})\\}\\}");
    private static final Map<String, String> TEMPLATES = new ConcurrentHashMap<>();

    /** The page, ready for the request's step (PageRenderer). */
    public static String html(String name) {
        String page = template(name);
        page = replace(HEAD, page, m -> head(m.group(1)));
        page = replace(SCRIPTS, page, m -> scripts(m.group(1), m.group(2)));
        page = replace(NEW_PASSWORD, page, m -> newPassword(m.group(1)));
        page = page.replace("{{NEW_PASSWORD_SAVED}}", newPasswordSaved());
        page = page.replace("{{FOOTER}}", footer());
        return replace(ASSET, page, m -> Assets.url(m.group(1)));
    }

    /**
     * The field of a new password: shown or hidden, generated (and then shown), copied. Until 28/12/2026 the page that
     * changes a MySQL user's password generated one into a field of dots, with no way to see it or copy it: once saved,
     * nobody knew it.
     */
    static String newPassword(String id) {
        return "<div class=\"input-group\">\n"
             + "                    <input type=\"password\" class=\"form-control font-monospace new-password\" id=\"" + id + "\" name=\"" + id
             + "\" required autocomplete=\"new-password\" autocapitalize=\"off\" spellcheck=\"false\">\n"
             + passwordButton("newPasswordShow", id, "newPassword.show", "fa-eye", " aria-pressed=\"false\"")
             + "                    <button class=\"btn btn-outline-secondary\" type=\"button\" data-action=\"newPasswordGenerate\" data-field=\"" + id
             + "\" title=\"{{t:newPassword.generate}}\" aria-label=\"{{t:newPassword.generate}}\"><i class=\"fas fa-wand-magic-sparkles\" aria-hidden=\"true\"></i>"
             + "<span class=\"d-none d-sm-inline ms-1\">{{t:dbAdd.generate}}</span></button>\n"
             + passwordButton("newPasswordCopy", id, "newPassword.copy", "fa-copy", "")
             + "                </div>";
    }

    /** A button of the field with an icon alone: its words for screen readers and in its title. */
    private static String passwordButton(String action, String id, String key, String icon, String more) {
        return "                    <button class=\"btn btn-outline-secondary\" type=\"button\" data-action=\"" + action + "\" data-field=\"" + id
             + "\" title=\"{{t:" + key + "}}\" aria-label=\"{{t:" + key + "}}\"" + more + "><i class=\"fas " + icon + "\" aria-hidden=\"true\"></i></button>\n";
    }

    /** After the saving, in the form's place: the account and its password once, to be copied, and the way to the list. */
    static String newPasswordSaved() {
        return "<div class=\"card mb-4\" id=\"newPasswordSaved\" tabindex=\"-1\" role=\"region\" aria-labelledby=\"newPasswordSavedTitle\" hidden>\n"
             + "            <div class=\"card-header\"><h2 class=\"card-heading\" id=\"newPasswordSavedTitle\"><i class=\"fas fa-key me-2\" aria-hidden=\"true\"></i>{{t:newPassword.saved.title}}</h2></div>\n"
             + "            <div class=\"card-body\">\n"
             + "                <p class=\"fw-bold\"><i class=\"fas fa-circle-check me-1\" aria-hidden=\"true\"></i><span id=\"savedDone\"></span></p>\n"
             + "                <p>{{t:newPassword.saved.intro}}</p>\n"
             + "                <dl class=\"row mb-3\">\n"
             + "                    <dt class=\"col-sm-3\">{{t:dbList.col.database}}</dt><dd class=\"col-sm-9 text-long\"><code id=\"savedDatabase\"></code></dd>\n"
             + "                    <dt class=\"col-sm-3\">{{t:dbAdd.username}}</dt><dd class=\"col-sm-9 text-long\"><code id=\"savedUser\"></code></dd>\n"
             + "                    <dt class=\"col-sm-3\">{{t:dbList.col.password}}</dt><dd class=\"col-sm-9 text-long\"><code id=\"savedPassword\"></code></dd>\n"
             + "                </dl>\n"
             + "                <div class=\"d-flex flex-wrap gap-2\">\n"
             + "                    <button type=\"button\" class=\"btn btn-primary\" data-action=\"newPasswordCopyAll\"><i class=\"fas fa-copy me-1\" aria-hidden=\"true\"></i>{{t:newPassword.saved.copy}}</button>\n"
             + "                    <a href=\"/list_mysql_user_db\" class=\"btn btn-outline-secondary\"><i class=\"fas fa-check me-1\" aria-hidden=\"true\"></i>{{t:newPassword.saved.done}}</a>\n"
             + "                </div>\n"
             + "            </div>\n"
             + "        </div>";
    }

    /** The HTML of a page as it is in the jar. */
    static String template(String name) {
        if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("not a page name: " + name);
        return TEMPLATES.computeIfAbsent(name, n -> {
            try (InputStream in = Pages.class.getResourceAsStream("/pages/" + n + ".html")) {
                if (in == null) throw new IllegalStateException("page not in the jar: " + n);
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /**
     * The head of a panel page. DaemoxCP Web's icons (the browser tab's, a home screen's). The styles: the panel's
     * (panel.css), the few only this panel has (web.css), every page's shape, the page's own, then what wins over it: the
     * readable colours, the notices and icons (frame.css), the project's look, and last the rules for a finger and for
     * less motion. Every file but web.css and the page's own is, byte for byte, DaemoxCP Mail's, in the same order
     * (PageShapeTest). The shared scripts: panel.js, the session's warning, the restart strip (panel-reboot.js, which
     * does nothing on a page without its place in the frame).
     */
    static String head(String page) {
        String own = Assets.exists("pages/" + page + ".css")
                ? "    <link href=\"" + Assets.url("pages/" + page + ".css") + "\" rel=\"stylesheet\">\n" : "";
        return "    <meta charset=\"UTF-8\">\n"
             + "    <meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n"
             + "    <link rel=\"icon\" type=\"image/svg+xml\" href=\"/vendor/favicon.svg\">\n"
             + "    <link rel=\"apple-touch-icon\" href=\"/vendor/apple-touch-icon.png\">\n"
             + "    <script src=\"/i18n/{{lang}}.js?v={{i18nVersion}}\"></script>\n"
             + "    <script src=\"" + Assets.url("theme.js") + "\"></script>\n"
             + "    <link href=\"/vendor/bootstrap.min.css\" rel=\"stylesheet\">\n"
             + "    <link href=\"/fa/css/all.min.css\" rel=\"stylesheet\">\n"
             + editor(page)
             + "    <link href=\"" + Assets.url("panel.css") + "\" rel=\"stylesheet\">\n"
             + "    <link href=\"" + Assets.url("web.css") + "\" rel=\"stylesheet\">\n"
             + "    <link href=\"" + Assets.url("page-shape.css") + "\" rel=\"stylesheet\">\n"
             + own
             + "    <link href=\"" + Assets.url("readable.css") + "\" rel=\"stylesheet\">\n"
             + "    <link href=\"" + Assets.url("frame.css") + "\" rel=\"stylesheet\">\n"
             + "    <link href=\"" + Assets.url("look.css") + "\" rel=\"stylesheet\">\n"
             + "    <link href=\"" + Assets.url("touch-and-motion.css") + "\" rel=\"stylesheet\">\n"
             + "    <script src=\"" + Assets.url("panel.js") + "\"></script>\n"
             + "    <script src=\"" + Assets.url("panel-session.js") + "\"></script>\n"
             + "    <script src=\"" + Assets.url("panel-reboot.js") + "\"></script>";
    }

    /** The pages with a text editor (CodeMirror), each with the theme its script uses in the dark. */
    static final Map<String, String> EDITORS = Map.of("files", "material-darker", "php-config", "dracula", "mysql-config", "dracula");

    /**
     * The editor's own styles, before the panel's and the page's: a page says how tall its editor is. Until 23/12/2026
     * each page wrote these links after its own styles, the editor's "height: 300px" won, and in the file manager the
     * text took the top half of its pane (editor-height-browser-test.js).
     */
    private static String editor(String page) {
        String theme = EDITORS.get(page);
        return theme == null ? "" : "    <link href=\"/cm/lib/codemirror.css\" rel=\"stylesheet\">\n"
                + "    <link href=\"/cm/theme/" + theme + ".css\" rel=\"stylesheet\">\n";
    }

    /** The end of a panel page: Bootstrap, the shared files it names (null: none), the page's script if it has one. */
    static String scripts(String page, String shared) {
        StringBuilder out = new StringBuilder("    <script src=\"/vendor/bootstrap.bundle.min.js\"></script>\n");
        if (shared != null)
            for (String name : shared.split(",")) {
                if (!name.endsWith(".js") || !Assets.exists(name)) throw new IllegalStateException("no shared script " + name + " for " + page);
                out.append("    <script src=\"").append(Assets.url(name)).append("\"></script>\n");
            }
        if (Assets.exists("pages/" + page + ".js"))
            out.append("    <script src=\"").append(Assets.url("pages/" + page + ".js")).append("\"></script>\n");
        return out.toString();
    }

    /**
     * The project's and its author's links, in this order: the project's website (since 28/12/2026: the guides are
     * there), the panel's repository, the DaemoxCP organisation, the author's website, the three ways to donate (the same
     * as the READMEs': "Buy me a coffee", since 28/12/2026 also PayPal and Patreon, by their names, without their
     * logos); since 18/12/2026 also the FreeBSD operating system's site and our trademark
     * notices (the FreeBSD Foundation asks that its mark link to www.freebsd.org on websites; TRADEMARKS.md has every
     * owner's sentence). Each one: its address, its Font Awesome icon, the key of its words. The only brand icon is
     * GitHub's, on the link to our own repository, as GitHub's logo terms allow; no other company's logo.
     */
    static final String[][] PROJECT_LINKS = {
            {"https://daemoxcp.github.io", "fas fa-house", "footer.site"},
            {"https://github.com/DaemoxCP/DaemoxCP-web", "fab fa-github", "footer.repo"},
            {"https://github.com/DaemoxCP", "fas fa-cubes", "footer.org"},
            {"https://t.me/DaemoxCP", "fas fa-bullhorn", "footer.news"},
            {"https://t.me/DaemoxCPchat", "fas fa-comments", "footer.chat"},
            {"https://www.pietrogdamico.com", "fas fa-user", "footer.author"},
            {"https://buymeacoffee.com/pietrogdamico", "fas fa-mug-hot", "footer.coffee"},
            {"https://www.paypal.com/paypalme/pietrogdamico28", "fas fa-hand-holding-heart", "footer.paypal"},
            {"https://www.patreon.com/cw/pietrogdamico", "fas fa-heart", "footer.patreon"},
            {"https://www.freebsd.org", "fas fa-server", "footer.freebsd"},
            {"https://github.com/DaemoxCP/DaemoxCP-web/blob/main/TRADEMARKS.md", "fas fa-scale-balanced", "footer.trademarks"}};

    /**
     * The footer of every page, the sign-in page included: the mail panel's footer, the same markup and classes
     * (footer-section.html and index.html there), so the two panels' footers look the same (20/12/2026: before, this
     * one had its own light ground, its own spacing and a copyright line at full size, the mail one in small type). The
     * project's links, each in a new tab without telling them where the click came from (noreferrer: the panel's
     * address stays private), the new tab said to a screen reader; the notices the trademark owners ask for, word for
     * word, in English; then the copyright line in small type, its holder first, with this year (UTC: the year changes
     * for everyone at the same moment).
     */
    public static String footer() {
        StringBuilder out = new StringBuilder("    <footer class=\"footer bg-dark text-white py-3 mt-4\">\n")
                .append("        <div class=\"container text-center\">\n")
                .append("            <nav class=\"footer-links\" aria-label=\"{{t:footer.links}}\">\n")
                .append("                <ul class=\"list-inline mb-1\">\n");
        for (String[] l : PROJECT_LINKS)
            out.append("                    <li class=\"list-inline-item\"><a href=\"").append(l[0])
               .append("\" target=\"_blank\" rel=\"noopener noreferrer\"><i class=\"").append(l[1])
               .append(" me-1\" aria-hidden=\"true\"></i>{{t:").append(l[2])
               .append("}}<span class=\"visually-hidden\"> {{t:footer.newTab}}</span></a></li>\n");
        return out.append("                </ul>\n")
                .append("            </nav>\n")
                .append("            <p class=\"footer-notice mb-2\" lang=\"en\">{{t:footer.notice}}</p>\n")
                .append("            <small>&copy; ").append(Year.now(ZoneOffset.UTC))
                .append(" {{FOOTER_TEXT}}</small>\n")
                .append("        </div>\n")
                .append("    </footer>\n").toString();
    }

    private static String replace(Pattern p, String text, java.util.function.Function<Matcher, String> with) {
        Matcher m = p.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(with.apply(m)));
        m.appendTail(sb);
        return sb.toString();
    }
}
