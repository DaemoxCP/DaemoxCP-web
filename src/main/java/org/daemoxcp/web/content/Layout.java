package org.daemoxcp.web.content;

import org.daemoxcp.web.i18n.I18n;

import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The frame of every page: the sidebar with sections and the top bar.
 *
 * Pages put {{LAYOUT:page}} where the frame goes (pages/name.html) and the server completes
 * it on every request with expand(): the items of services not installed are not there, the
 * page you are on is highlighted, and the texts stay {{t:key}} for the language step.
 * From 992px the sidebar is fixed on the left; below that it opens from the button at the top
 * (Bootstrap offcanvas, which closes with Esc and keeps the focus inside while it is open).
 *
 * Every item says which permission is needed to see it and which one to change something (the
 * same as its route in Routes): the menu shows only the items the viewer's role can open, and
 * in the top bar a page the role can only view carries "Read only".
 *
 * To add a page to the menu: one line in MENU, in the right section, with the key of the
 * name in lang/it.json and lang/en.json.
 */
public final class Layout {

    /**
     * An item: the page (the name in its {{LAYOUT:page}}), the address, the icon, the key of the name,
     * the service it needs (or null), the permission to see it and the one to change (or null if the
     * page changes nothing).
     */
    public record Item(String page, String href, String icon, String key, String requires, String view, String manage) {}

    /** Who is viewing the page: the name, the role and the role's permissions. */
    public record Viewer(String username, String role, Set<String> permissions) {
        public static final Viewer NOBODY = new Viewer(null, null, Set.of());

        public boolean may(String permission) {
            return permission == null || permissions.contains(permission);
        }
    }

    /** A section of the menu, with the key of the title (null: the items sit at the top, without a title). */
    public record Section(String key, List<Item> items) {}

    public static final List<Section> MENU = List.of(
        new Section(null, List.of(
            new Item("home", "/home", "fas fa-gauge-high", "nav.home", null, "home.view", null))),
        new Section("nav.section.sites", List.of(
            new Item("vhosts", "/virtualhosts", "fas fa-globe", "nav.vhosts", "nginx", "sites.view", "sites.manage"),
            new Item("files", "/files", "fas fa-folder-open", "nav.files", null, "files.manage", "files.manage"),
            new Item("backups", "/website_backups", "fas fa-box-archive", "nav.backups", "nginx", "files.manage", "files.manage"),
            new Item("ftp", "/ftp", "fas fa-right-left", "nav.ftp", "nginx", "files.manage", "files.manage"),
            new Item("cloudflare", "/cloudflare", "fas fa-cloud cloudflare-icon", "nav.cloudflare", null, "sites.view", "sites.manage"))),
        new Section("nav.section.databases", List.of(
            new Item("mysql", "/list_mysql_user_db", "fas fa-database", "nav.databases", "mysql", "databases.view", "databases.manage"),
            new Item("sql_import", "/sql_import", "fas fa-file-import", "nav.sqlImport", "mysql", "databases.manage", "databases.manage"),
            new Item("sql_export", "/sql_export", "fas fa-file-export", "nav.sqlExport", "mysql", "databases.manage", "databases.manage"),
            new Item("primary_keys", "/primary_keys", "fas fa-key", "nav.primaryKeys", "mysql", "databases.view", null),
            new Item("truncate_db", "/truncate_db", "fas fa-eraser", "nav.truncateDb", "mysql", "databases.manage", "databases.manage"))),
        // The server configuration (PHP, MySQL, its TLS, Kafka) is under the services; under
        // the databases stays the data: databases and users, import, export, keys, emptying.
        new Section("nav.section.services", List.of(
            new Item("php", "/php_config", "fas fa-code", "nav.php", "php", "services.view", "services.manage"),
            new Item("mysql_config", "/mysql_config", "fas fa-sliders", "nav.mysqlConfig", "mysql", "services.view", "services.manage"),
            new Item("mysql_ssl", "/mysql_ssl", "fas fa-lock", "nav.mysqlSsl", "mysql", "services.view", "services.manage"),
            new Item("kafka", "/kafka", "fas fa-tower-broadcast", "nav.kafka", "kafka", "services.view", "services.manage"))),
        new Section("nav.section.system", List.of(
            new Item("updates", "/updates", "fas fa-arrow-up-right-dots", "nav.updates", null, "system.view", "system.manage"),
            new Item("server", "/server", "fas fa-server", "nav.server", null, "system.view", "system.manage"),
            new Item("security", "/security", "fas fa-shield-halved", "nav.security", null, "system.view", "system.manage"),
            new Item("cron", "/cron", "fas fa-clock", "nav.cron", null, "system.view", "system.manage"),
            new Item("admins", "/admins", "fas fa-users-gear", "nav.admins", null, "admins.manage", "admins.manage"),
            new Item("settings", "/settings", "fas fa-gear", "nav.settings", null, "settings.manage", "settings.manage")))
    );

    /** The pages outside the menu that still have a name in the top bar. */
    private static final List<Item> OTHER_PAGES = List.of(
        new Item("account", "/account", "fas fa-user-gear", "nav.account", null, "account.self", null),
        new Item("forbidden", "/home", "fas fa-ban", "access.title", null, null, null));

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{LAYOUT:([a-z_]{1,40})\\}\\}");
    /** A page's title: {{TITLE}}, or {{TITLE:key|icon}} for a page the menu does not have (see titles). */
    private static final Pattern TITLE = Pattern.compile("\\{\\{TITLE(?::([A-Za-z0-9.]{1,60})\\|([a-z -]{1,60}))?\\}\\}");
    /** What a page says only on a server that has a service, or only on one that has not (see onlyInstalled). */
    private static final Pattern ONLY = Pattern.compile("\\{\\{(WITH|WITHOUT):([a-z]{1,20})\\}\\}(.*?)\\{\\{END\\}\\}", Pattern.DOTALL);
    /** Pages without a frame (the login) put only the language buttons here. */
    public static final String LANGUAGE_SWITCH = "{{LANGUAGE_SWITCH}}";

    /** The words beside the copyright sign, at the bottom of a page (see footerText). */
    static final String FOOTER_TEXT = "{{FOOTER_TEXT}}";

    private Layout() {}

    /**
     * Whose the panel is and its name, with the version that runs for who has signed in (30/12/2026: it was said only
     * in Home's card, once opened, and on the Updates page). The sign-in page says no version: anybody can open it.
     */
    static String footerText(String lang, Viewer viewer) {
        String version = org.daemoxcp.web.system.PanelInfo.build().version();
        return text(viewer == null || Viewer.NOBODY.equals(viewer) || version.isEmpty() ? I18n.t(lang, "footer.text")
                : I18n.t(lang, "footer.textVersion", java.util.Map.of("version", version)));
    }

    /** The placeholder a page puts in place of the frame. */
    public static String placeholder(String page) {
        return "{{LAYOUT:" + page + "}}";
    }

    /** The frame in place of the placeholder, for the installed services, the viewer and the language of this request. */
    public static String expand(String html, String lang, Set<String> installed, Viewer viewer) {
        html = html.replace(FOOTER_TEXT, footerText(lang, viewer));
        html = onlyInstalled(html, installed);
        // Each field's rule from its profile (rule r4): the same the server checks (InputProfiles).
        html = org.daemoxcp.web.security.InputProfiles.expand(html);
        // The panel's windows and notices go with the frame, or with the language buttons on a page without a
        // frame (the login): every page that can ask or say something has them, once.
        // With them the profiles of rule r4, for the fields a page's script makes (panelInputAttrs in panel.js).
        String shared = DIALOGS + org.daemoxcp.web.security.InputProfiles.template();
        if (html.contains(LANGUAGE_SWITCH)) html = html.replace(LANGUAGE_SWITCH, languageSwitch(lang) + shared);
        Matcher m = PLACEHOLDER.matcher(html);
        if (!m.find()) return html;
        // The warning before the session ends for inactivity: only with the frame, where someone is signed in.
        String frame = sidebar(m.group(1), installed, viewer) + topbar(m.group(1), lang, viewer) + rebootFrame(viewer)
                + shared + SESSION_DIALOG;
        return html.substring(0, m.start()) + frame + titles(html.substring(m.end()), m.group(1));
    }

    /**
     * A page's parts about a service that this server may not have (26/12/2026: Kafka was not in the menu of a server
     * without it, and MySQL's page had its card, the keys' page spoke of Debezium). {{WITH:kafka}}...{{END}} is there
     * only when the service is installed, {{WITHOUT:kafka}}...{{END}} only when it is not. A script asks panelHas(service).
     */
    static String onlyInstalled(String html, Set<String> installed) {
        return ONLY.matcher(html).replaceAll(m -> Matcher.quoteReplacement(
                installed.contains(m.group(2)) == m.group(1).equals("WITH") ? m.group(3) : ""));
    }

    /** The service a page of the menu is for, by its address: a server without it does not have the page. Null: none. */
    public static String serviceOf(String href) {
        for (Section s : MENU) for (Item i : s.items()) if (i.href().equals(href)) return i.requires();
        return null;
    }

    /** The menu's item, or one of the other pages', for a page; null when there is none. */
    private static Item item(String page) {
        for (Section s : MENU) for (Item i : s.items()) if (i.page().equals(page)) return i;
        for (Item i : OTHER_PAGES) if (i.page().equals(page)) return i;
        return null;
    }

    /**
     * The page's title, made here and not in each page, as in DaemoxCP Mail (23/12/2026: the same page had one name in
     * the menu and another as its title, and a different icon). {{TITLE}} is the menu's own name and icon for the page
     * the frame is for; {{TITLE:key|icon}} names a page the menu does not have, or Home, whose title is the panel's.
     */
    static String titles(String html, String page) {
        Matcher m = TITLE.matcher(html);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            Item item = item(page);
            if (m.group(1) == null && item == null) throw new IllegalStateException("no title for the page " + page);
            m.appendReplacement(out, Matcher.quoteReplacement("<h1 class=\"h2 page-title\"><i class=\""
                    + (m.group(1) == null ? item.icon() : m.group(2)) + " me-2\" aria-hidden=\"true\"></i>{{t:"
                    + (m.group(1) == null ? item.key() : m.group(1)) + "}}</h1>"));
        }
        return m.appendTail(out).toString();
    }

    /**
     * The panel's question window and its notices, in place of the browser's confirm(), prompt() and alert(), as in
     * DaemoxCP Mail (panel-reboot.js). The browser's windows stop the page, cannot be read in the panel's language
     * and theme, and with confirm() the button already pressed is OK: Enter says yes. Here:
     * <ul>
     *   <li>panelConfirm(text) and panelConfirmDanger(text): one question, Cancel first and focused, so Enter and
     *       Esc say no; the button that goes ahead says what it does, red when something is removed or stopped;</li>
     *   <li>panelPrompt(label, value): a name to write, in the window;</li>
     *   <li>panelSay(kind, text): a notice that does not stop the page, read by screen readers (role alert for errors
     *       and warnings, status for outcomes); outcomes go away after 10 s, errors stay until closed.
     *       panelSayNext(kind, text) keeps it for the next page, when the page changes at once (saved, then back to
     *       the list).</li>
     * </ul>
     * Focus goes back to where it was when a window closes (r9), also when it opened on top of another window.
     * Here only the windows' HTML: their script is in /assets/panel.js and their style in /assets/frame.css
     * (CLASS-SPLIT.md, stage 2), with the confirmation of who you are (panelConfirmIdentity: the server answers 403
     * with X-Panel-Confirmation: needed, the wrapped fetch opens the second window and sends the request again).
     */
    static final String DIALOGS = """
<div class="modal fade" id="panelAskModal" tabindex="-1" aria-labelledby="panelAskTitle" aria-hidden="true">
    <div class="modal-dialog modal-dialog-centered">
        <div class="modal-content">
            <div class="modal-header">
                <h2 class="modal-title h5" id="panelAskTitle"></h2>
                <button type="button" class="btn-close" data-bs-dismiss="modal" aria-label="{{t:common.close}}"></button>
            </div>
            <div class="modal-body">
                <div id="panelAskText"></div>
                <div id="panelAskField" hidden>
                    <label for="panelAskInput" class="form-label" id="panelAskLabel"></label>
                    <input type="text" class="form-control" id="panelAskInput" autocomplete="off" autocorrect="off" spellcheck="false">
                </div>
            </div>
            <div class="modal-footer">
                <button type="button" class="btn btn-outline-secondary" id="panelAskCancel" data-bs-dismiss="modal"><i class="fas fa-xmark me-1" aria-hidden="true"></i>{{t:common.cancel}}</button>
                <button type="button" class="btn btn-primary" id="panelAskGo"><i class="fas fa-check me-1" aria-hidden="true"></i>{{t:dialog.confirmGo}}</button>
            </div>
        </div>
    </div>
</div>
<div class="modal fade" id="panelConfirmModal" tabindex="-1" aria-labelledby="panelConfirmTitle" aria-hidden="true">
    <div class="modal-dialog modal-dialog-centered">
        <div class="modal-content">
            <div class="modal-header">
                <h2 class="modal-title h5" id="panelConfirmTitle"><i class="fas fa-user-shield me-2" aria-hidden="true"></i>{{t:stepUp.title}}</h2>
                <button type="button" class="btn-close" data-bs-dismiss="modal" aria-label="{{t:common.close}}"></button>
            </div>
            <div class="modal-body">
                <p class="text-muted" data-confirm="choose">{{t:stepUp.intro}}</p>
                <p class="text-muted" data-confirm="passkey-only" hidden>{{t:stepUp.passkeyOnly}}</p>
                <p class="text-muted" data-confirm="email-only" hidden>{{t:stepUp.emailOnly}}</p>
                <p class="text-muted" data-confirm="none" hidden>{{t:stepUp.noMethod}}</p>
                <div class="d-grid gap-2">
                    <button type="button" class="btn btn-primary" data-confirm="passkey"><i class="fas fa-fingerprint me-2" aria-hidden="true"></i>{{t:stepUp.passkey}}</button>
                    <button type="button" class="btn btn-outline-secondary" data-confirm="email"><i class="fas fa-paper-plane me-2" aria-hidden="true"></i>{{t:stepUp.email}}</button>
                    <button type="button" class="btn btn-outline-secondary" data-confirm="console" aria-expanded="false" aria-controls="panelConfirmConsoleBox"><i class="fas fa-terminal me-2" aria-hidden="true"></i>{{t:stepUp.console}}</button>
                </div>
                <div class="mt-3" id="panelConfirmConsoleBox" data-confirm="console-code" hidden>
                    <label class="form-label" for="panelConfirmConsoleCode">{{t:login.console.label}}</label>
                    <p class="small text-muted mb-2" id="panelConfirmConsoleHint">{{t:stepUp.consoleHint}} <code id="panelConfirmConsoleCommand"></code></p>
                    <div class="input-group">
                        <input type="text" class="form-control" id="panelConfirmConsoleCode" maxlength="14" minlength="12" inputmode="numeric" autocomplete="off" placeholder="0000 0000 0000" required aria-describedby="panelConfirmConsoleHint panelConfirmMsg">
                        <button type="button" class="btn btn-primary" data-confirm="console-verify"><i class="fas fa-check me-1" aria-hidden="true"></i>{{t:login.verify}}</button>
                    </div>
                </div>
                <div class="mt-3" data-confirm="code" hidden>
                    <label class="form-label" for="panelConfirmCode">{{t:login.code.label}}</label>
                    <div class="input-group">
                        <input type="text" class="form-control" id="panelConfirmCode" maxlength="6" minlength="6" pattern="[0-9]{6}" inputmode="numeric" autocomplete="one-time-code" required aria-describedby="panelConfirmMsg">
                        <button type="button" class="btn btn-primary" data-confirm="verify"><i class="fas fa-check me-1" aria-hidden="true"></i>{{t:login.verify}}</button>
                    </div>
                </div>
                <div id="panelConfirmMsg" class="small mt-2" role="status" aria-live="polite"></div>
            </div>
            <div class="modal-footer">
                <button type="button" class="btn btn-outline-secondary" data-bs-dismiss="modal"><i class="fas fa-xmark me-1" aria-hidden="true"></i>{{t:common.cancel}}</button>
            </div>
        </div>
    </div>
</div>
""";


    /**
     * The restart strip's place under the top bar, for whoever sees the system (UPDATES-LIKE-MAIL.md, stage 5, as
     * DaemoxCP Mail's Layout.rebootFrame): assets/panel-reboot.js fills it only when a restart is needed, advised or
     * scheduled. Its button and its window only for whoever can change the system; the others read who can do it. The
     * window is a template the script puts at the end of the page, so its h2 does not come before the page's h1.
     */
    static String rebootFrame(Viewer viewer) {
        if (!viewer.may("system.view")) return "";
        boolean manage = viewer.may("system.manage");
        return "<div class=\"container mt-3 restart-strip\" id=\"panelRebootBanner\" hidden data-can-reboot=\"" + manage + "\"></div>\n"
                + (manage ? REBOOT_DIALOG : "");
    }

    /** The restart window: why, what stops, when (in 1, 5 or 15 minutes), and the button. */
    static final String REBOOT_DIALOG = """
<template id="panelRebootTemplates">
<div class="modal fade" id="panelRebootModal" tabindex="-1" aria-labelledby="panelRebootTitle" aria-hidden="true">
    <div class="modal-dialog modal-dialog-scrollable">
        <div class="modal-content">
            <div class="modal-header">
                <h2 class="modal-title h5" id="panelRebootTitle"><i class="fas fa-rotate-right me-2" aria-hidden="true"></i>{{t:rb.title}}</h2>
                <button type="button" class="btn-close" data-bs-dismiss="modal" aria-label="{{t:common.close}}"></button>
            </div>
            <div class="modal-body">
                <div id="panelRebootBody" role="status" aria-live="polite"></div>
                <fieldset class="mt-2" id="panelRebootWhen">
                    <legend class="fs-6 fw-semibold">{{t:rb.when}}</legend>
                    <div class="form-check"><input class="form-check-input" type="radio" name="panelRebootMinutes" id="panelRebootIn1" value="1" checked>
                        <label class="form-check-label" for="panelRebootIn1">{{t:rb.in1}}</label></div>
                    <div class="form-check"><input class="form-check-input" type="radio" name="panelRebootMinutes" id="panelRebootIn5" value="5">
                        <label class="form-check-label" for="panelRebootIn5">{{t:rb.in5}}</label></div>
                    <div class="form-check"><input class="form-check-input" type="radio" name="panelRebootMinutes" id="panelRebootIn15" value="15">
                        <label class="form-check-label" for="panelRebootIn15">{{t:rb.in15}}</label></div>
                </fieldset>
            </div>
            <div class="modal-footer">
                <button type="button" class="btn btn-outline-secondary" data-bs-dismiss="modal"><i class="fas fa-xmark me-1" aria-hidden="true"></i>{{t:common.close}}</button>
                <button type="button" class="btn btn-danger" id="panelRebootGo" data-action="panelRebootGo"><i class="fas fa-rotate-right me-1" aria-hidden="true"></i>{{t:rb.go}}</button>
            </div>
        </div>
    </div>
</div>
</template>
""";

    /**
     * The warning before the session ends for inactivity, on every page with the frame (assets/panel-session.js), as a
     * template the script puts in the page: the half hour of WebSessions.IDLE_SECONDS, two minutes before its end, with
     * the focus on "Stay signed in"; staying, closing it or Esc is one request of the administrator's, "Log out" ends
     * the session at once. The title is a heading of its own level under the page's h1 (r9).
     */
    static final String SESSION_DIALOG = """
<template id="panelSessionTemplate">
<div class="modal fade" id="panelSessionModal" tabindex="-1" aria-labelledby="panelSessionTitle" aria-describedby="panelSessionText"
        aria-hidden="true" data-session-seconds="SECONDS">
    <div class="modal-dialog modal-dialog-centered">
        <div class="modal-content">
            <div class="modal-header">
                <h2 class="modal-title h5" id="panelSessionTitle"><i class="fas fa-hourglass-half me-2" aria-hidden="true"></i>{{t:session.idleTitle}}</h2>
                <button type="button" class="btn-close" data-bs-dismiss="modal" aria-label="{{t:session.stay}}"></button>
            </div>
            <div class="modal-body">
                <p class="mb-0" id="panelSessionText"></p>
            </div>
            <div class="modal-footer">
                <button type="button" class="btn btn-outline-secondary" id="panelSessionLeave"><i class="fas fa-right-from-bracket me-1" aria-hidden="true"></i>{{t:nav.logout}}</button>
                <button type="button" class="btn btn-primary" id="panelSessionStay"><i class="fas fa-check me-1" aria-hidden="true"></i>{{t:session.stay}}</button>
            </div>
        </div>
    </div>
</div>
</template>
""".replace("SECONDS", String.valueOf(org.daemoxcp.web.webserver.WebSessions.IDLE_SECONDS));

    /** A text in the HTML: no tags and no {{ that the language step would read as a key. */
    private static String text(String s) {
        return org.daemoxcp.web.i18n.I18n.escapeHtml(s == null ? "" : s).replace("{", "&#123;").replace("}", "&#125;");
    }

    /** The language selector with the panel's languages. */
    static String languageSwitch(String lang) {
        return languageSwitch(lang, org.daemoxcp.web.i18n.I18n.LANGUAGES);
    }

    /**
     * The language selector: a button with a globe and the language in use, and behind it the list of the panel's
     * languages with that one ticked. The same with two languages and with twenty. Each name is written in its own
     * language, with lang= so that a screen reader pronounces it right; on a phone the button shows the code alone, the
     * name staying for a screen reader (frame.css).
     */
    public static String languageSwitch(String lang, java.util.List<String> languages) {
        StringBuilder choices = new StringBuilder();
        for (String l : languages) {
            choices.append("<li><button type=\"button\" class=\"dropdown-item").append(l.equals(lang) ? " active\" aria-current=\"true" : "")
                   .append("\" data-set-lang=\"").append(l).append("\" lang=\"").append(l)
                   .append("\"><i class=\"fas fa-check\" aria-hidden=\"true\"></i>").append(text(org.daemoxcp.web.i18n.I18n.nativeName(l))).append("</button></li>");
        }
        return "<div class=\"dropdown lang-switch\"><button type=\"button\" class=\"btn btn-sm btn-outline-secondary dropdown-toggle\""
                + " data-bs-toggle=\"dropdown\" aria-expanded=\"false\" title=\"{{t:layout.language}}\"><i class=\"fas fa-globe\" aria-hidden=\"true\"></i>"
                + "<span class=\"visually-hidden\">{{t:layout.language}}: </span><span class=\"lang-name\" lang=\"" + lang + "\">" + text(org.daemoxcp.web.i18n.I18n.nativeName(lang))
                + "</span><span class=\"lang-code\" aria-hidden=\"true\">" + lang.toUpperCase(java.util.Locale.ROOT) + "</span></button>"
                + "<ul class=\"dropdown-menu dropdown-menu-end\">" + choices + "</ul></div>";
    }

    static String sidebar(String page, Set<String> installed, Viewer viewer) {
        StringBuilder menu = new StringBuilder();
        int n = 0;
        for (Section section : MENU) {
            StringBuilder links = new StringBuilder();
            for (Item item : section.items()) {
                if (item.requires() != null && !installed.contains(item.requires())) continue;
                if (item.view() == null || !viewer.may(item.view())) continue;
                boolean active = item.page().equals(page);
                links.append("<li><a class=\"sidebar-link").append(active ? " active\" aria-current=\"page" : "")
                     .append("\" href=\"").append(item.href()).append("\"><i class=\"").append(item.icon())
                     .append("\" aria-hidden=\"true\"></i><span>{{t:").append(item.key()).append("}}</span></a></li>\n");
            }
            if (links.isEmpty()) continue;
            if (section.key() == null) {
                menu.append(links);
            } else {
                String id = "sidebar-section-" + (++n);
                menu.append("<li class=\"sidebar-section\"><span class=\"sidebar-section-title\" id=\"").append(id)
                    .append("\">{{t:").append(section.key()).append("}}</span>\n<ul aria-labelledby=\"").append(id)
                    .append("\">\n").append(links).append("</ul></li>\n");
            }
        }
        return """
<a class="visually-hidden-focusable skip-link" href="#main">{{t:layout.skipToContent}}</a>
<aside class="offcanvas-lg offcanvas-start sidebar" tabindex="-1" id="sidebar" aria-labelledby="sidebarTitle" data-installed="\
""" + String.join(" ", new java.util.TreeSet<>(installed)) + """
">
    <div class="offcanvas-header">
        <span class="offcanvas-title sidebar-brand p-0" id="sidebarTitle"><img src="/vendor/mark.svg" alt="" class="sidebar-mark" width="28" height="28">{{t:brand.name}}</span>
        <button type="button" class="btn-close btn-close-white" data-bs-dismiss="offcanvas" data-bs-target="#sidebar" aria-label="{{t:layout.closeMenu}}"></button>
    </div>
    <div class="offcanvas-body">
        <a class="sidebar-brand d-none d-lg-flex" href="/home"><img src="/vendor/mark.svg" alt="" class="sidebar-mark" width="28" height="28">{{t:brand.name}}</a>
        <nav aria-label="{{t:layout.mainMenu}}">
            <ul class="sidebar-menu">
""" + menu + """
            </ul>
        </nav>
    </div>
</aside>
""";
    }

    static String topbar(String page, String lang, Viewer viewer) {
        String section = null;
        Item current = null;
        for (Section s : MENU) {
            for (Item item : s.items()) {
                if (item.page().equals(page)) {
                    section = s.key();
                    current = item;
                }
            }
        }
        for (Item item : OTHER_PAGES) if (item.page().equals(page)) current = item;
        String where = (section == null ? "" : "<span class=\"topbar-section\">{{t:" + section + "}}</span> "
                + "<span class=\"topbar-sep\" aria-hidden=\"true\">&rsaquo;</span> ")
                + (current == null ? "" : "<span class=\"topbar-page\">{{t:" + current.key() + "}}</span>");
        // The page can be seen but not changed: say so at once, instead of letting each button reveal the ban.
        if (current != null && current.manage() != null && viewer.may(current.view()) && !viewer.may(current.manage())) {
            where += " <span class=\"badge rounded-pill text-bg-secondary topbar-readonly\" title=\"{{t:layout.readOnlyHint}}\">"
                    + "<i class=\"fas fa-eye me-1\" aria-hidden=\"true\"></i>{{t:layout.readOnly}}</span>";
        }
        boolean account = page.equals("account");
        // Who is logged in and with which role, on the button of one's own account.
        String who = viewer.username() == null ? "{{t:nav.account}}" : text(viewer.username());
        String role = viewer.role() == null || !org.daemoxcp.web.security.AuthStore.ROLES.contains(viewer.role()) ? ""
                : "<span class=\"badge role-badge role-" + viewer.role() + " ms-1 d-none d-lg-inline-block\">{{t:role." + viewer.role() + "}}</span>";
        return """
<header class="topbar">
    <button type="button" class="btn topbar-toggle d-lg-none" data-bs-toggle="offcanvas" data-bs-target="#sidebar" aria-controls="sidebar" aria-label="{{t:layout.openMenu}}"><i class="fas fa-bars" aria-hidden="true"></i></button>
    <div class="topbar-title">""" + where + """
</div>
    <div class="topbar-actions">
        """ + languageSwitch(lang) + """
        <button type="button" class="theme-toggle" data-action="toggleTheme" title="{{t:layout.theme}}" aria-label="{{t:layout.theme}}"><i class="fas fa-sun" id="themeIcon" aria-hidden="true"></i></button>
        <a class="btn btn-sm btn-outline-secondary""" + (account ? " active\" aria-current=\"page" : "") + """
" href="/account" title="{{t:nav.account}}"><i class="fas fa-user-gear" aria-hidden="true"></i><span class="d-none d-md-inline ms-1">""" + who + "</span>" + role + """
</a>
        <button type="button" class="btn btn-sm btn-outline-secondary" id="logoutButton" title="{{t:nav.logout}}" aria-label="{{t:nav.logout}}"><i class="fas fa-right-from-bracket" aria-hidden="true"></i><span class="d-none d-md-inline ms-1">{{t:nav.logout}}</span></button>
    </div>
</header>
""";
    }
}
