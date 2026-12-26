package org.daemoxcp.web.content;

import org.daemoxcp.web.handlers.account.Login;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.webserver.Access;
import org.daemoxcp.web.webserver.Routes;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.daemoxcp.web.webserver.Responses;
import org.daemoxcp.web.webserver.SimplePage;
import org.daemoxcp.web.webserver.StaticFiles;
import org.daemoxcp.web.webserver.WebConfig;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pages that live as files of their own (CLASS-SPLIT.md, stage 2) and the files they take their code from:
 *
 * <ol>
 *   <li>a page of src/main/resources/pages, completed as the server sends it, in every language, has no script
 *       written in it (only files, or JSON data), no event attribute (onclick...), no style element or attribute, no
 *       javascript: link; every /assets/ address it names exists, with the fingerprint of its content;</li>
 *   <li>the frame every page gets (menu, top bar, windows, footer) has none of them either, and every page of the
 *       panel loads theme.js, frame.css, panel.js and touch-and-motion.css (the rules for a finger and for less motion,
 *       MAIL-PARITY.md stage 7), once, and readable.css once after every other style but the frame's and those rules
 *       (the readable colours win over the panel's and the page's own), the sign-in page as well;</li>
 *   <li>the script files build no event or style attribute, and use no eval, no new Function, no code in a string
 *       for a timer, no document.write; a password is generated in databases.js alone, for a field that shows and copies
 *       it (Pages.newPassword), on pages that say it once after the saving (Pages.newPasswordSaved);</li>
 *   <li>panel.js declares no global a page declares with let, const or class (that would stop the whole page), and
 *       never el or csrfToken;</li>
 *   <li>/assets/ is served for the names of Assets only, to the web part as well, and nothing else;</li>
 *   <li>the strict policy has no 'unsafe-inline' or 'unsafe-eval' and is the only one: every answer carries it
 *       (addSecurityHeaders), the panel's code names no other; the sign-in page (Login) is served with it, and every
 *       page route's page has nothing written in it.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && cd $D && ln -s "$OLDPWD/src" src && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.content.PageAssetsTest)
 */
public class PageAssetsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final Set<String> ALL_SERVICES = Set.of("nginx", "php", "mysql", "kafka");
    static final Layout.Viewer SUPERADMIN = new Layout.Viewer("admin", "superadmin",
            org.daemoxcp.web.security.AuthStore.permissionsOf("superadmin"));

    static final Pattern INLINE_SCRIPT = Pattern.compile("<script(?![^>]*\\bsrc=)(?![^>]*type=\"application/json\")[^>]*>", Pattern.CASE_INSENSITIVE);
    static final Pattern EVENT_ATTRIBUTE = Pattern.compile("<[^>]*\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    static final Pattern STYLE = Pattern.compile("<style\\b|<[^>]*\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    static final Pattern ASSET_REF = Pattern.compile("/assets/([^\"'?\\s]+)(\\?v=([0-9a-f]+))?");

    /** What a page must not have to run under the strict policy: the reasons, empty if none. */
    static List<String> inline(String html) {
        List<String> why = new ArrayList<>();
        Matcher m = INLINE_SCRIPT.matcher(html);
        if (m.find()) why.add("script written in the page at " + m.start());
        m = EVENT_ATTRIBUTE.matcher(html);
        if (m.find()) why.add("event attribute: " + html.substring(m.start(), Math.min(html.length(), m.end() + 20)));
        m = STYLE.matcher(html);
        if (m.find()) why.add("style: " + html.substring(m.start(), Math.min(html.length(), m.end() + 20)));
        if (html.toLowerCase().contains("javascript:")) why.add("javascript: link");
        return why;
    }

    /** The /assets/ addresses a page names that are missing or without the right fingerprint. */
    static List<String> badAssets(String html) throws Exception {
        List<String> bad = new ArrayList<>();
        Matcher m = ASSET_REF.matcher(html);
        while (m.find()) {
            String name = m.group(1);
            if (!Assets.exists(name)) { bad.add(name + " (not in the jar)"); continue; }
            String want = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Assets.bytes(name))).substring(0, 16);
            if (!want.equals(m.group(3))) bad.add(name + " (fingerprint " + m.group(3) + ", content " + want + ")");
        }
        return bad;
    }

    static final Pattern ACTION_NAMED = Pattern.compile("data-(?:action|on-change|on-input|on-submit|on-keydown)=\\\\?\"([A-Za-z_][A-Za-z0-9_]*)\\\\?\"");
    static final Pattern SCRIPT_SRC = Pattern.compile("<script src=\"/assets/([^\"?]+)\\?v=[0-9a-f]+\"");

    /**
     * The windows not named by a title of the page (aria-labelledby) and the close buttons with no name (aria-label):
     * a screen reader said "dialog" and "button" and nothing else (rule r9). Until 06/12/2026, fourteen windows and
     * seven close buttons of five pages.
     */
    static List<String> unnamedWindows(String html) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("<div\\b[^>]*\\bclass=\"modal(?: [^\"]*)?\"[^>]*>").matcher(html);
        while (m.find()) {
            Matcher id = Pattern.compile("\\bid=\"([^\"]+)\"").matcher(m.group());
            Matcher by = Pattern.compile("\\baria-labelledby=\"([^\"]+)\"").matcher(m.group());
            if (!by.find() || !html.contains("id=\"" + by.group(1) + "\"")) out.add(id.find() ? id.group(1) : m.group());
        }
        Matcher c = Pattern.compile("<button\\b[^>]*\\bclass=\"btn-close\\b[^>]*>").matcher(html);
        while (c.find()) if (!Pattern.compile("\\baria-label=\"[^\"]+\"").matcher(c.group()).find()) out.add(c.group());
        return out;
    }

    /**
     * The actions a page names (data-action and data-on-..., in its HTML and in the HTML its scripts build, when the
     * name is written out) that no file it loads registers with panelActions: a click on one does nothing.
     */
    static List<String> unregisteredActions(String html) {
        StringBuilder code = new StringBuilder();
        Matcher src = SCRIPT_SRC.matcher(html);
        while (src.find()) if (Assets.exists(src.group(1))) code.append(Assets.text(src.group(1))).append('\n');
        Set<String> registered = new java.util.TreeSet<>();
        for (int i = code.indexOf("panelActions({"); i >= 0; i = code.indexOf("panelActions({", i + 1)) {
            int depth = 0, j = i + "panelActions(".length();
            do {
                char c = code.charAt(j);
                if (c == '{') depth++;
                else if (c == '}') depth--;
                else if (depth == 1) {
                    // A key of the map: "name: function (...) {...}" or "name: aFunction".
                    Matcher key = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)\\s*:").matcher(code.subSequence(j, Math.min(code.length(), j + 80)));
                    char before = code.charAt(j - 1);
                    if ((Character.isWhitespace(before) || before == ',' || before == '{') && key.find()) registered.add(key.group(1));
                }
                j++;
            } while (depth > 0 && j < code.length());
        }
        Set<String> missing = new java.util.TreeSet<>();
        Matcher named = ACTION_NAMED.matcher(html + "\n" + code);
        while (named.find()) if (!registered.contains(named.group(1))) missing.add(named.group(1));
        return new ArrayList<>(missing);
    }

    /** The status StaticFiles answers for a path. */
    static int served(String path) throws Exception {
        return FakeExchange.run(new StaticFiles(), new FakeExchange("GET", path, null)).status;
    }

    /**
     * readable.css comes right before frame.css, so after Bootstrap, panel.css and the page's own styles. What a page
     * adds after the frame's (the file manager's editor, CodeMirror, styles only its own editor) is not the panel's.
     */
    static boolean readableLast(String html) {
        Matcher m = Pattern.compile("<link href=\"([^\"?]+\\.css)[^\"]*\" rel=\"stylesheet\">").matcher(html);
        List<String> order = new ArrayList<>();
        while (m.find()) order.add(m.group(1));
        int readable = order.indexOf("/assets/readable.css");
        return readable > 0 && order.indexOf("/assets/frame.css") == readable + 1;
    }

    static int count(String text, String what) {
        int n = 0;
        for (int i = text.indexOf(what); i >= 0; i = text.indexOf(what, i + 1)) n++;
        return n;
    }

    public static void main(String[] args) throws Exception {
        Path pages = Path.of("src/main/resources/pages"), assets = Path.of("src/main/resources/assets");
        if (!Files.isDirectory(pages) || !Files.isDirectory(assets)) {
            check("the sources are here (run from the folder with src/)", false);
            System.exit(1);
        }
        WebConfig.useSource(() -> new JSONObject().put("cookie_name", "Web_View").put("panel_host", "panel.example.net").put("panel_port", "2096"));

        System.out.println("== 1. The pages that live as files ==");
        List<String> filePages = new ArrayList<>();
        try (var list = Files.list(pages)) {
            for (Path p : list.filter(x -> x.toString().endsWith(".html")).sorted().toList()) {
                String f = p.getFileName().toString();
                filePages.add(f.substring(0, f.length() - 5));
            }
        }
        check("the pages as files: " + filePages, filePages.containsAll(List.of("sign-in", "account")));
        for (String name : filePages) {
            // As the panel serves it: the Administrators page gets its roles' table from PanelContent ({{ROLE_...}}).
            String raw = name.equals("admins") ? PanelContent.getAdminsHtml() : Pages.html(name);
            for (String lang : I18n.LANGUAGES) {
                String ready = I18n.render(Layout.expand(raw.replace("{{CSRF_TOKEN}}", "token").replace("{{SERVER_LINE}}", "a server"), lang, ALL_SERVICES, SUPERADMIN), lang);
                List<String> why = inline(ready);
                check(name + " (" + lang + "): nothing written in it to run or to style" + (why.isEmpty() ? "" : " " + why), why.isEmpty());
                List<String> bad = badAssets(ready);
                check("  its files are there, each with the fingerprint of its content" + (bad.isEmpty() ? "" : " " + bad),
                        bad.isEmpty() && ASSET_REF.matcher(ready).find());
                Matcher left = Pattern.compile("\\{\\{[^}]*\\}\\}").matcher(ready);
                check("  no placeholder left", !left.find());
                // Its own script and styles, when it has them, are the ones it loads (a page without them does nothing).
                List<String> own = new ArrayList<>();
                for (String kind : List.of(".js", ".css"))
                    if (Assets.exists("pages/" + name + kind) && !ready.contains(Assets.url("pages/" + name + kind))) own.add("pages/" + name + kind);
                check("  it loads its own files" + (own.isEmpty() ? "" : ", not " + own), own.isEmpty());
                List<String> actions = unregisteredActions(ready);
                check("  every action it names is registered by a file it loads" + (actions.isEmpty() ? "" : ", not " + actions), actions.isEmpty());
                List<String> unnamed = unnamedWindows(ready);
                check("  every window named by its title, every close button by its text" + (unnamed.isEmpty() ? "" : ", not " + unnamed),
                        unnamed.isEmpty());
            }
        }

        System.out.println("\n== 2. The frame of every page ==");
        for (Layout.Viewer v : List.of(SUPERADMIN, Layout.Viewer.NOBODY,
                new Layout.Viewer("guest", "viewer", org.daemoxcp.web.security.AuthStore.permissionsOf("viewer")))) {
            for (String page : List.of("home", "account", "cron", "forbidden")) {
                String frame = Layout.expand(Layout.placeholder(page), "en", ALL_SERVICES, v);
                List<String> why = inline(frame);
                if (!why.isEmpty()) check("the frame of " + page + " for " + v.role() + ": " + why, false);
            }
        }
        String signInFrame = Layout.expand(Layout.LANGUAGE_SWITCH, "en", ALL_SERVICES, Layout.Viewer.NOBODY);
        check("the frame: menu, top bar, windows, nothing written in it to run or to style (three roles, four pages)",
                inline(Layout.expand(Layout.placeholder("home"), "en", ALL_SERVICES, SUPERADMIN)).isEmpty());
        check("  the language buttons and the windows of a page without a frame (the sign-in page)", inline(signInFrame).isEmpty()
                && signInFrame.contains("data-set-lang") && signInFrame.contains("panelAskModal"));
        check("  the theme button with an action, no onclick", Layout.expand(Layout.placeholder("home"), "en", ALL_SERVICES, SUPERADMIN)
                .contains("data-action=\"toggleTheme\""));
        check("  the footer: no script, the year written by the server", inline(Pages.footer()).isEmpty()
                && Pages.footer().contains(String.valueOf(java.time.Year.now(java.time.ZoneOffset.UTC))));
        List<String> withoutShared = new ArrayList<>();
        List<String> readableNotLast = new ArrayList<>();
        int all = 0;
        for (Method m : PanelContent.class.getDeclaredMethods()) {
            if (!m.getName().startsWith("get") || !m.getName().endsWith("Html") || m.getParameterCount() != 0
                    || !Modifier.isStatic(m.getModifiers())) continue;
            m.setAccessible(true);
            String html = (String) m.invoke(null);
            all++;
            for (String asset : List.of("theme.js", "frame.css", "panel.js", "readable.css", "touch-and-motion.css"))
                if (count(html, Assets.url(asset)) != 1) withoutShared.add(m.getName() + " " + asset + " x" + count(html, Assets.url(asset)));
            if (!readableLast(html)) readableNotLast.add(m.getName());
        }
        check(all + " pages: each loads theme.js, frame.css, panel.js, readable.css and touch-and-motion.css once" + (withoutShared.isEmpty() ? "" : " " + withoutShared),
                withoutShared.isEmpty() && all > 20);
        check("  readable.css after the panel's and the page's own styles, right before the frame's" + (readableNotLast.isEmpty() ? "" : " " + readableNotLast),
                readableNotLast.isEmpty());

        System.out.println("\n== 3. The script files ==");
        Map<String, String> scripts = new TreeMap<>();
        try (var walk = Files.walk(assets)) {
            for (Path p : walk.filter(x -> x.toString().endsWith(".js")).toList())
                scripts.put(assets.relativize(p).toString(), Files.readString(p));
        }
        // 28/12/2026: a MySQL user's new password was generated into a field of dots and lost with the saving.
        List<String> lost = new ArrayList<>(), withField = new ArrayList<>();
        for (Map.Entry<String, String> s : scripts.entrySet())
            // file-upload.js draws the number of an upload, not a password.
            if (!Set.of("databases.js", "file-upload.js").contains(s.getKey()) && (s.getValue().contains("databasePassword(") || s.getValue().contains("getRandomValues")))
                lost.add(s.getKey() + " generates one of its own");
        for (String name : filePages) {
            String raw = Pages.template(name), script = scripts.getOrDefault("pages/" + name + ".js", "");
            if (!raw.contains("{{NEW_PASSWORD:")) continue;
            withField.add(name);
            if (!raw.contains("{{NEW_PASSWORD_SAVED}}")) lost.add(name + " has no card after the saving");
            if (!script.contains("newPasswordSaid(") || script.contains("location.href") || script.contains("panelSayNext(")) lost.add(name + " leaves with the password");
        }
        String field = Pages.newPassword("x");
        for (String action : List.of("newPasswordShow", "newPasswordGenerate", "newPasswordCopy")) if (!field.contains("data-action=\"" + action + "\"")) lost.add("the field has no " + action);
        check("a password the panel generates can be seen and copied, before and after the saving " + withField + (lost.isEmpty() ? "" : ", not: " + lost),
                lost.isEmpty() && withField.equals(List.of("database-add", "database-password")));

        Pattern builds = Pattern.compile("\\son[a-z]+\\s*=\\s*\\\\?[\"']|\\bstyle\\s*=\\s*\\\\?[\"']|setAttribute\\(\\s*['\"](?:style|on[a-z]+)['\"]"
                + "|\\beval\\s*\\(|new\\s+Function\\s*\\(|set(?:Timeout|Interval)\\s*\\(\\s*['\"`]|document\\.write|javascript:");
        List<String> bad = new ArrayList<>();
        for (Map.Entry<String, String> s : scripts.entrySet()) {
            int n = 0;
            for (String line : s.getValue().split("\n")) {
                n++;
                String t = line.trim();
                if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) continue;
                Matcher m = builds.matcher(line);
                if (m.find()) bad.add(s.getKey() + ":" + n + " " + m.group().trim());
            }
        }
        check(scripts.size() + " files " + scripts.keySet() + ": no event or style attribute built, no eval, no code in a string"
                + (bad.isEmpty() ? "" : " " + bad), bad.isEmpty() && scripts.containsKey("panel.js"));

        System.out.println("\n== 4. panel.js's globals and the pages' ==");
        String panel = scripts.get("panel.js");
        Set<String> globals = new TreeSet<>();
        Matcher g = Pattern.compile("(?m)^(?:async\\s+)?(?:function\\s+([A-Za-z_$][A-Za-z0-9_$]*)|(?:var|let|const|class)\\s+([A-Za-z_$][A-Za-z0-9_$]*))").matcher(panel);
        while (g.find()) globals.add(g.group(1) != null ? g.group(1) : g.group(2));
        check("its globals: " + globals.size() + " " + globals, globals.contains("panelToken") && globals.contains("panelSay")
                && globals.contains("panelActions") && !globals.contains("el") && !globals.contains("csrfToken"));
        Map<String, String> pageScripts = new TreeMap<>();
        for (Method m : PanelContent.class.getDeclaredMethods()) {
            if (!m.getName().startsWith("get") || !m.getName().endsWith("Html") || m.getParameterCount() != 0
                    || !Modifier.isStatic(m.getModifiers())) continue;
            m.setAccessible(true);
            Matcher s = Pattern.compile("<script>(.*?)</script>", Pattern.DOTALL).matcher((String) m.invoke(null));
            StringBuilder sb = new StringBuilder();
            while (s.find()) sb.append(s.group(1)).append('\n');
            pageScripts.put(m.getName(), sb.toString());
        }
        for (Map.Entry<String, String> s : scripts.entrySet()) if (!s.getKey().equals("panel.js")) pageScripts.put(s.getKey(), s.getValue());
        List<String> clashes = new ArrayList<>();
        for (Map.Entry<String, String> p : pageScripts.entrySet()) {
            Matcher d = Pattern.compile("\\b(?:let|const|class)\\s+([A-Za-z_$][A-Za-z0-9_$]*)").matcher(p.getValue());
            while (d.find()) if (globals.contains(d.group(1))) clashes.add(p.getKey() + ": " + d.group());
        }
        check(pageScripts.size() + " pages and page files: none declares with let, const or class a global of panel.js"
                + (clashes.isEmpty() ? "" : " " + clashes), clashes.isEmpty() && pageScripts.size() > 20);

        System.out.println("\n== 5. /assets/ ==");
        check("a panel file and a page's file are served", served("/assets/panel.js") == 200 && served("/assets/pages/account.css") == 200);
        boolean none = true;
        for (String p : List.of("/assets/../lang/it.json", "/assets/pages/../../x.js", "/assets/pages/a/b.js", "/assets/Panel.js",
                "/assets/panel.html", "/assets/", "/assets/.hidden.js", "/assets/other/x.js", "/assets/missing.js")) none &= served(p) == 404;
        check("  nothing else: 404 (another folder, another type, upper case, .., a missing file)", none);
        String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(assets.resolve("panel.js")))).substring(0, 16);
        check("the address carries the SHA-256 of the content: " + Assets.url("panel.js"), Assets.url("panel.js").equals("/assets/panel.js?v=" + fingerprint));
        FakeExchange versioned = FakeExchange.run(new StaticFiles(), new FakeExchange("GET", Assets.url("panel.js"), null));
        FakeExchange bare = FakeExchange.run(new StaticFiles(), new FakeExchange("GET", "/assets/panel.js", null));
        check("  with it kept for a year, without it asked again every time",
                versioned.status == 200 && "public, max-age=31536000, immutable".equals(versioned.responseHeaders.getFirst("Cache-Control"))
                        && bare.status == 200 && "no-cache".equals(bare.responseHeaders.getFirst("Cache-Control"))
                        && versioned.responseHeaders.getFirst("Content-Type").startsWith("application/javascript"));
        Routes.Route assetsRoute = Routes.all().stream().filter(r -> r.path().equals("/assets/")).findFirst().orElse(null);
        check("the route: public, StaticFiles, and the web part serves it", assetsRoute != null && assetsRoute.access() == Access.PUBLIC
                && assetsRoute.handler().get() instanceof StaticFiles && SSLWebServer.WEB_PART_ROUTES.contains("/assets/"));

        System.out.println("\n== 6. The strict policy ==");
        check("script-src and style-src 'self' only: no 'unsafe-inline', no 'unsafe-eval'", Responses.STRICT_CSP.contains("script-src 'self';")
                && Responses.STRICT_CSP.contains("style-src 'self';") && !Responses.STRICT_CSP.contains("unsafe")
                && Responses.STRICT_CSP.contains("object-src 'none'") && Responses.STRICT_CSP.contains("base-uri 'none'"));
        FakeExchange signIn = new FakeExchange("GET", "/index", null);
        signIn.requestHeaders.set("Host", "panel.example.net:2096");
        FakeExchange.run(new Login(), signIn);
        check("the sign-in page: drawn from its file, served with it, not kept by the browser", signIn.status == 200
                && Responses.STRICT_CSP.equals(signIn.responseHeaders.getFirst("Content-Security-Policy"))
                && "no-store".equals(signIn.responseHeaders.getFirst("Cache-Control"))
                && signIn.text().contains("id=\"btnPasskey\"") && inline(signIn.text()).isEmpty());
        check("the sign-in page: the readable colours once, after its own styles, right before the frame's", count(signIn.text(), Assets.url("readable.css")) == 1
                && readableLast(signIn.text()));
        // The only policy: every answer gets it from addSecurityHeaders, and no other is written anywhere in the code.
        FakeExchange any = new FakeExchange("GET", "/whatever", null);
        Responses.addSecurityHeaders(any);
        check("every answer carries it (addSecurityHeaders)", Responses.STRICT_CSP.equals(any.responseHeaders.getFirst("Content-Security-Policy")));
        List<String> others = new ArrayList<>();
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList())
                for (String line : Files.readAllLines(f)) {
                    String code = line.trim();   // comments may name what is refused; code may not
                    if (code.startsWith("*") || code.startsWith("/*") || code.startsWith("//")) continue;
                    if (code.contains("unsafe-inline") || code.contains("unsafe-eval")) others.add(f.getFileName() + ": " + code);
                }
        }
        check("  no other policy in the panel's code" + (others.isEmpty() ? "" : " " + others), others.isEmpty());
        // Every page route: nothing written in its page, which the policy would refuse in the browser.
        java.lang.reflect.Field page = SimplePage.class.getDeclaredField("page");
        page.setAccessible(true);
        Set<String> routes = new TreeSet<>(), dirty = new TreeSet<>();
        for (Routes.Route r : Routes.all()) {
            if (!(r.handler().get() instanceof SimplePage sp)) continue;
            routes.add(r.path());
            String html = (String) ((java.util.function.Supplier<?>) page.get(sp)).get();
            if (!inline(I18n.render(Layout.expand(html, "en", ALL_SERVICES, SUPERADMIN), "en")).isEmpty()) dirty.add(r.path());
        }
        check(routes.size() + " page routes, nothing written in their pages" + (dirty.isEmpty() ? "" : ", but in " + dirty),
                dirty.isEmpty() && routes.size() > 20 && routes.containsAll(Set.of("/home", "/cron", "/admins", "/php_config")));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
