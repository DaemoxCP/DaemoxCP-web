package org.daemoxcp.web.content;

/**
 * The panel's pages, one method each: every page lives as files of its own (CLASS-SPLIT.md, stage 2), and these
 * methods draw them (Pages.html) for the routes, PageGenerator and the tests.
 *
 * <p>How to add a page:
 * <ol>
 *   <li>THE PAGE: src/main/resources/pages/name.html, starting from one that exists: {{HEAD:name}} and its own
 *       title in the head, {{LAYOUT:name}} first in the body (the frame: sidebar and top bar), {{FOOTER}}, the hidden
 *       csrf_token field with value="{{CSRF_TOKEN}}" where it needs one, {{SCRIPTS:name}} at the end (or
 *       {{SCRIPTS:name:shared.js}} to load shared scripts before its own). Nothing written in it to run or to style:
 *       its script in assets/pages/name.js, its styles in assets/pages/name.css, the buttons with data-action and
 *       their functions registered with panelActions (panel.js). The strict policy refuses anything else, and
 *       PageAssetsTest fails on it.</li>
 *   <li>TEXTS: never written in the page. {{t:key}} in the HTML, t('key') in scripts; the key goes in
 *       src/main/resources/lang/it.json and lang/en.json (the tests check it is in both).</li>
 *   <li>THE METHOD here: public static String getNameHtml() returning Pages.html("name").</li>
 *   <li>THE MENU: one row in Layout.MENU, in the right section, with the required service (mysql, nginx, php,
 *       kafka) or null and the permissions to see it and to change things. Items of services that are not
 *       installed, and those the role cannot see, do not appear: the server decides on every request.</li>
 *   <li>THE ROUTE in Routes.all(), with who may use it: Access.page("permission") and
 *       {@code () -> new SimplePage(PanelContent::getNameHtml)}, which checks the session and sends the page through
 *       PageRenderer.render (token, menu and language). No handler class of its own.</li>
 *   <li>WHO DRAWS IT: its path in SSLWebServer.WEB_PART_PAGES, so that the web part (daemoxcp_web) draws it, not
 *       root (PRIVILEGE-SEPARATION.md, stage 2). A page must need nothing but the session: its data comes from its
 *       APIs. SeparationTest fails for a page route that is in neither list.</li>
 *   <li>ITS APIS in Routes.all() with Access.api(...): Access checks them before the handler. They stay the root
 *       part's when they touch the system.</li>
 * </ol>
 */
public final class PanelContent {

    private PanelContent() {}

    // ============== SIGN-IN ==============
    public static String getIndexHtml() {
        return Pages.html("sign-in");
    }

    // ============== HOME ==============
    /** The Home: the services, their versions and the server's figures. */
    public static String getHomeHtml() {
        return Pages.html("home");
    }

    // ============== SYSTEM ==============
    /**
     * System > Updates: system status, package updates, protection, branch, move to a new FreeBSD release and MySQL
     * migration.
     */
    public static String getUpdatesHtml() {
        return Pages.html("updates");
    }

    /**
     * System > Server: restart and automatic start of the panel, that is, what acts on the machine; periodic report
     * and trusted proxy are in Settings.
     */
    public static String getSecurityHtml() {
        return Pages.html("security");
    }

    public static String getServerHtml() {
        return Pages.html("server");
    }

    /** System > Settings: the panel's choices, in one place (the periodic report, the trusted proxy, the addresses). */
    public static String getSettingsHtml() {
        return Pages.html("settings");
    }

    /**
     * The Cron page: the users' crontabs (create them, edit them, turn them off, delete them, run them now, go back
     * to an earlier version) and the system ones, to read. The server decides everything (CronManagement,
     * /cron_api); the page shows and asks.
     */
    public static String getCronHtml() {
        return Pages.html("cron");
    }

    // ============== ADMINISTRATORS ==============
    /**
     * The areas of the panel in the roles table: the key of the name, the permission to view and the one to change
     * ("" if there is nothing to change in the area).
     */
    private static final String[][] ROLE_AREAS = {
        {"adminsPage.area.home", "home.view", ""},
        {"adminsPage.area.sites", "sites.view", "sites.manage"},
        {"adminsPage.area.files", "files.manage", "files.manage"},
        {"adminsPage.area.databases", "databases.view", "databases.manage"},
        {"adminsPage.area.services", "services.view", "services.manage"},
        {"adminsPage.area.system", "system.view", "system.manage"},
        {"adminsPage.area.settings", "settings.manage", "settings.manage"},
        {"adminsPage.area.admins", "admins.manage", "admins.manage"},
    };

    /**
     * System > Administrators: who logs into the panel, with which role. Only for holders of admins.manage. The page
     * is a file; the roles' cards, the "who can do what" table and the roles' choices are built here from the real
     * roles and permissions (AuthStore), so that they cannot say anything different from what the server enforces.
     */
    public static String getAdminsHtml() {
        return Pages.html("admins")
                .replace("{{ROLE_CARDS}}", roleCards())
                .replace("{{ROLE_MATRIX}}", roleMatrix())
                .replace("{{ROLE_OPTIONS}}", roleOptions());
    }

    /** One card per role: its name and what it is for. */
    static String roleCards() {
        StringBuilder cards = new StringBuilder();
        for (String role : org.daemoxcp.web.security.AuthStore.ROLES)
            cards.append("<div class=\"col-sm-6 col-xl-3\"><span class=\"badge role-badge role-").append(role).append("\">{{t:role.")
                 .append(role).append("}}</span><small class=\"d-block text-muted mt-1\">{{t:role.").append(role).append(".desc}}</small></div>");
        return cards.toString();
    }

    /** The "who can do what" table, built from the real permissions (AuthStore). */
    static String roleMatrix() {
        StringBuilder head = new StringBuilder();
        for (String role : org.daemoxcp.web.security.AuthStore.ROLES)
            head.append("<th scope=\"col\" class=\"text-center\"><span class=\"badge role-badge role-").append(role)
                .append("\">{{t:role.").append(role).append("}}</span></th>");
        StringBuilder rows = new StringBuilder();
        for (String[] area : ROLE_AREAS) {
            rows.append("<tr><th scope=\"row\">{{t:").append(area[0]).append("}}</th>");
            for (String role : org.daemoxcp.web.security.AuthStore.ROLES) {
                java.util.Set<String> p = org.daemoxcp.web.security.AuthStore.permissionsOf(role);
                String cell = !area[2].isEmpty() && p.contains(area[2])
                        ? "<i class=\"fas fa-pen text-success\" aria-hidden=\"true\"></i><span class=\"ms-1 matrix-label\">{{t:adminsPage.can.manage}}</span>"
                        : p.contains(area[1])
                        ? "<i class=\"fas fa-eye text-primary\" aria-hidden=\"true\"></i><span class=\"ms-1 matrix-label\">{{t:adminsPage.can.view}}</span>"
                        : "<i class=\"fas fa-minus text-muted\" aria-hidden=\"true\"></i><span class=\"ms-1 text-muted matrix-label\">{{t:adminsPage.can.none}}</span>";
                rows.append("<td class=\"text-center\" data-role=\"").append(role).append("\">").append(cell).append("</td>");
            }
            rows.append("</tr>\n");
        }
        // On a phone five columns of words do not fit: the icons stay, screen readers read
        // the text, and below there is the legend.
        return "<div class=\"table-responsive\"><table class=\"table table-sm align-middle mb-0\" id=\"roleMatrix\">"
             + "<caption class=\"visually-hidden\">{{t:adminsPage.roles}}</caption><thead class=\"table-light\"><tr><th scope=\"col\">{{t:adminsPage.area}}</th>" + head + "</tr></thead><tbody>" + rows + "</tbody></table></div>"
             + "<p class=\"small text-muted mt-2 mb-0 d-sm-none\" aria-hidden=\"true\">"
             + "<i class=\"fas fa-pen text-success\" aria-hidden=\"true\"></i> {{t:adminsPage.can.manage}} &middot; "
             + "<i class=\"fas fa-eye text-primary\" aria-hidden=\"true\"></i> {{t:adminsPage.can.view}} &middot; "
             + "<i class=\"fas fa-minus\" aria-hidden=\"true\"></i> {{t:adminsPage.can.none}}</p>";
    }

    /** The roles to choose from, the most restricted first: the default is the first. */
    static String roleOptions() {
        StringBuilder o = new StringBuilder();
        java.util.List<String> roles = new java.util.ArrayList<>(org.daemoxcp.web.security.AuthStore.ROLES);
        java.util.Collections.reverse(roles);
        for (String role : roles) o.append("<option value=\"").append(role).append("\">{{t:role.").append(role).append("}}</option>");
        return o.toString();
    }

    // ============== ACCESS DENIED ==============
    /** The page that answers, with 403, whoever opens a page their role cannot see. */
    public static String getForbiddenHtml() {
        return Pages.html("forbidden");
    }

    // ============== NOT FOUND ==============
    /**
     * The page that answers, with 404, a path the panel does not have (SSLWebServer.onlyItsPath), signed in or not:
     * no frame, no menu, the way back to the panel.
     */
    public static String getNotFoundHtml() {
        return Pages.html("not-found");
    }

    // ============== ACCOUNT ==============
    /** The account: passkeys, sessions, the language. */
    public static String getAccountHtml() {
        return Pages.html("account");
    }

    // ============== DATABASES ==============
    public static String getListMysqlUserDbHtml() {
        return Pages.html("databases");
    }

    public static String getAddMysqlUserDbHtml() {
        return Pages.html("database-add");
    }

    public static String getChangeMysqlPasswordHtml() {
        return Pages.html("database-password");
    }

    public static String getPrimaryKeysHtml() {
        return Pages.html("primary-keys");
    }

    public static String getSqlImportHtml() {
        return Pages.html("sql-import");
    }

    public static String getSqlExportHtml() {
        return Pages.html("sql-export");
    }

    public static String getTruncateDatabaseHtml() {
        return Pages.html("database-truncate");
    }

    public static String getMysqlConfigHtml() {
        return Pages.html("mysql-config");
    }

    /** Databases > MySQL SSL: the TLS status, the options, the certificates and how to connect. */
    public static String getMysqlSslHtml() {
        return Pages.html("mysql-ssl");
    }

    // ============== SITES ==============
    public static String getVirtualhostsHtml() {
        return Pages.html("vhosts");
    }

    public static String getAddVhostHtml() {
        return Pages.html("vhost-add");
    }

    /** A site's edit page: EditVhostPage fills it with the site's data. */
    public static String getModVhostHtml() {
        return Pages.html("vhost-edit");
    }

    public static String getFilesHtml() {
        return Pages.html("files");
    }

    public static String getWebsiteBackupsHtml() {
        return Pages.html("site-backups");
    }

    public static String getFtpHtml() {
        return Pages.html("ftp");
    }

    public static String getCloudflareHtml() {
        return Pages.html("cloudflare");
    }

    // ============== SERVICES ==============
    public static String getPhpConfigHtml() {
        return Pages.html("php-config");
    }

    public static String getKafkaHtml() {
        return Pages.html("kafka");
    }
}
