package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.content.PanelContent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.daemoxcp.web.handlers.account.Login;
import org.daemoxcp.web.handlers.account.Logout;
import org.daemoxcp.web.handlers.account.ThemeApi;
import org.daemoxcp.web.handlers.cloudflare.CloudflareApi;
import org.daemoxcp.web.handlers.files.FilesApi;
import org.daemoxcp.web.handlers.files.WebsiteBackupsApi;
import org.daemoxcp.web.handlers.kafka.KafkaApi;
import org.daemoxcp.web.handlers.kafka.KafkaEventStream;
import org.daemoxcp.web.handlers.mysql.ChangeMysqlUserPassword;
import org.daemoxcp.web.handlers.mysql.CreateMysqlUserDatabase;
import org.daemoxcp.web.handlers.mysql.DeleteMysqlUser;
import org.daemoxcp.web.handlers.mysql.ListMysqlUsersDatabases;
import org.daemoxcp.web.handlers.mysql.MysqlConfigApi;
import org.daemoxcp.web.handlers.mysql.PrimaryKeysApi;
import org.daemoxcp.web.handlers.mysql.TruncateDatabaseApi;
import org.daemoxcp.web.handlers.mysql.UpdateMysqlDescription;
import org.daemoxcp.web.handlers.php.PhpConfigApi;
import org.daemoxcp.web.handlers.services.ServiceAction;
import org.daemoxcp.web.handlers.services.ServiceStatus;
import org.daemoxcp.web.handlers.sql.SqlDatabasesList;
import org.daemoxcp.web.handlers.sql.SqlExportDelete;
import org.daemoxcp.web.handlers.sql.SqlExportDownload;
import org.daemoxcp.web.handlers.sql.SqlExportStart;
import org.daemoxcp.web.handlers.sql.SqlExportStatus;
import org.daemoxcp.web.handlers.sql.SqlExportsList;
import org.daemoxcp.web.handlers.sql.SqlFilesList;
import org.daemoxcp.web.handlers.sql.SqlImportCancel;
import org.daemoxcp.web.handlers.sql.SqlImportPrerequisites;
import org.daemoxcp.web.handlers.sql.SqlImportStart;
import org.daemoxcp.web.handlers.sql.SqlImportStatus;
import org.daemoxcp.web.handlers.ssl.FixAllSslPermissionsApi;
import org.daemoxcp.web.handlers.ssl.SslDiagnosticsApi;
import org.daemoxcp.web.handlers.system.PanelCard;
import org.daemoxcp.web.handlers.system.CronApi;
import org.daemoxcp.web.handlers.system.Stats;
import org.daemoxcp.web.handlers.system.SystemApi;
import org.daemoxcp.web.handlers.vhost.CreateVhost;
import org.daemoxcp.web.handlers.vhost.DeleteVhost;
import org.daemoxcp.web.handlers.vhost.EditVhostPage;
import org.daemoxcp.web.handlers.vhost.FixPermissionsApi;
import org.daemoxcp.web.handlers.vhost.FtpApi;
import org.daemoxcp.web.handlers.vhost.ListVhosts;
import org.daemoxcp.web.handlers.vhost.NginxHealthApi;
import org.daemoxcp.web.handlers.vhost.UpdateVhost;
import org.daemoxcp.web.handlers.vhost.VhostCachingApi;
import org.daemoxcp.web.handlers.vhost.VhostHttpsApi;
import org.daemoxcp.web.handlers.vhost.VhostKeyApi;
import org.daemoxcp.web.handlers.vhost.VhostCertificateApi;
import org.daemoxcp.web.handlers.vhost.VhostCheckerApi;
import org.daemoxcp.web.handlers.vhost.VhostCloudflareSync;
import org.daemoxcp.web.handlers.vhost.VhostParentCertificates;
import org.daemoxcp.web.handlers.vhost.VhostPhpSettingsApi;
import org.daemoxcp.web.handlers.vhost.VhostRegenerateApi;
import org.daemoxcp.web.handlers.vhost.VhostUsers;

/**
 * The panel's routes, each with who can use it (Access). Main registers them all from here; the
 * tests check that each one has an access rule and that the menu asks for the same permissions.
 *
 * To add a page: one line here, with the right permission (AuthStore.PERMISSIONS says
 * which roles have it), and one line in Layout.MENU if it goes in the menu.
 */
public final class Routes {

    private Routes() {}

    public record Route(String path, Access access, Supplier<HttpHandler> handler) {}

    // The permissions, by name: the same strings as AuthStore.
    static final String HOME = "home.view";
    static final String SITES_VIEW = "sites.view", SITES_MANAGE = "sites.manage";
    static final String FILES = "files.manage";
    static final String DB_VIEW = "databases.view", DB_MANAGE = "databases.manage";
    static final String SERVICES_VIEW = "services.view", SERVICES_MANAGE = "services.manage";
    static final String SYSTEM_VIEW = "system.view", SYSTEM_MANAGE = "system.manage";
    static final String SETTINGS = "settings.manage";
    static final String ADMINS = "admins.manage";
    static final String ACCOUNT = "account.self";

    /** /system_api: the actions that read and the settings ones; all the others change the system. */
    static final Map<String, String> SYSTEM_ACTIONS = actions(
        SYSTEM_VIEW, "packages_status", "packages_overview", "updates_status", "mycnf_validate", "mysql84_preflight", "mysql84_backups",
            "package_preflight", "update_job_status", "versions", "branch_status", "branch_preview",
            "os_versions", "os_instructions", "os_verify", "be_list", "jump_status",
            "jump_libraries", "reboot_preview", "site_limits_status", "os_preflight", "rc_status", "rc_preview",
            "rc_remove_preview", "f2b_status", "f2b_preview", "bans_status", "panel_release", "panel_release_check", "jails_updates_status",
            "panel_update_status", "package_turn", "reboot_state", "interruption_status", "os_patch_status", "install_check", "time_status", "dns_status", "dns_check", "hand_status", "panel_name_status",
        SETTINGS, "panel_release_auto", "report_status", "report_save", "report_password_clear", "report_test",
            "report_preview", "report_send", "proxy_status", "proxy_check", "proxy_accept", "panel_port_from",
            "http_redirect_status", "http_redirect", "addresses_status", "addresses_step", "ip_family", "panel_door_status", "panel_door_check");

    /** /kafka_api: the actions that read (including those of the MySQL SSL page); all the others change things. */
    static final Map<String, String> KAFKA_ACTIONS = actions(
        SERVICES_VIEW, "status", "diagnostics", "health_check", "migration_preflight", "migration_sizing", "migration_verify",
            "snapshot_progress", "snapshot_phase", "orphan_topics", "list_topics",
            "list_connectors_with_status", "connector_status", "get_mysql_users",
            "get_mysql_host", "list_presets", "export_presets", "get_broker_config", "get_memory_config", "kafka_job_status",
            "get_mysql_ssl_config", "mysql_ssl_diagnostics",
            "mysql_ssl_client_cert_info", "mysql_hand_accounts", "kafka_uninstall_preview");

    /** An action -> permission table: a permission, then its actions, then the next permission. */
    static Map<String, String> actions(String... permissionsAndActions) {
        Map<String, String> m = new HashMap<>();
        String permission = null;
        for (String s : permissionsAndActions) {
            if (s.contains(".")) permission = s;
            else if (m.put(s, permission) != null) throw new IllegalArgumentException("Action listed twice: " + s);
        }
        return m;
    }

    public static List<Route> all() {
        List<Route> r = new ArrayList<>();

        // Without login: health check, static files, login page and passwordless login
        r.add(new Route("/health", Access.PUBLIC, HealthCheck::new));
        // Bootstrap, Font Awesome and CodeMirror served from the jar: the login page loads them before login.
        r.add(new Route("/vendor/", Access.PUBLIC, StaticFiles::new));
        r.add(new Route("/fa/", Access.PUBLIC, StaticFiles::new));
        r.add(new Route("/cm/", Access.PUBLIC, StaticFiles::new));
        r.add(new Route("/assets/", Access.PUBLIC, StaticFiles::new));
        r.add(new Route("/", Access.PUBLIC, Login::new));
        r.add(new Route("/index", Access.PUBLIC, Login::new));
        r.add(new Route("/api/passkeys/authenticate-options", Access.PUBLIC, AuthHandlers.PasskeyLoginOptions::new));
        r.add(new Route("/api/passkeys/authenticate", Access.PUBLIC, AuthHandlers.PasskeyLogin::new));
        r.add(new Route("/api/login/code/request", Access.PUBLIC, AuthHandlers.EmailCodeRequest::new));
        r.add(new Route("/api/login/code/verify", Access.PUBLIC, AuthHandlers.EmailCodeVerify::new));
        r.add(new Route("/api/login/console/verify", Access.PUBLIC, AuthHandlers.ConsoleCodeVerify::new));
        // Closes only the session of whoever calls it.
        r.add(new Route("/logout", Access.PUBLIC, Logout::new));
        // Before and after login: it checks by itself the page token or the session one.
        r.add(new Route("/api/language", Access.PUBLIC, PageRenderer.LanguageApi::new));
        r.add(new Route("/i18n/", Access.PUBLIC, PageRenderer.Dictionary::new));

        // Home
        r.add(new Route("/home", Access.page(HOME), () -> new SimplePage(PanelContent::getHomeHtml)));
        r.add(new Route("/stats", Access.api(HOME), Stats::new));
        // The card about the panel itself: how long it has been running for whoever sees the Home, the rest with system.view.
        r.add(new Route("/api/panel_info", Access.api(HOME), PanelCard::new));
        r.add(new Route("/api/panel_details", Access.api(SYSTEM_VIEW), PanelCard.Details::new));
        // Start, restart, reload, stop: they change the system (and need a recent confirmation, Access.CONFIRMED).
        r.add(new Route("/services_action", Access.api(SERVICES_MANAGE), ServiceAction::new));
        // The status the Home shows at every opening: a read, with a GET. Before, it was a POST to /services_action,
        // with action numbers that mean status for one service and FLUSH TABLES for another (24/11/2026).
        r.add(new Route("/services_status", Access.api(HOME), ServiceStatus::new));

        // Sites
        r.add(new Route("/virtualhosts", Access.page(SITES_VIEW), () -> new SimplePage(PanelContent::getVirtualhostsHtml)));
        r.add(new Route("/get_vhosts", Access.api(SITES_VIEW), ListVhosts::new));
        // Only the page that creates a site asks it (sites.manage): the parent's certificate and DNS, never its key.
        r.add(new Route("/vhost_parent_certs", Access.api(SITES_MANAGE), VhostParentCertificates::new));
        r.add(new Route("/add_vhost", Access.page(SITES_MANAGE), () -> new SimplePage(PanelContent::getAddVhostHtml)));
        r.add(new Route("/insert_vhost", Access.api(SITES_MANAGE), CreateVhost::new));
        r.add(new Route("/mod_vhost", Access.page(SITES_MANAGE), EditVhostPage::new));
        // Deleting a site and changing its certificate or key ask who you are, as the system's operations do; the key
        // itself leaves the server only on request, to who manages sites, confirmed every time (SITES-OUT-OF-ROOT.md 6a).
        r.add(new Route("/modify_virtualhost", Access.api(SITES_MANAGE).confirmedChanges(), UpdateVhost::new));
        r.add(new Route("/delete_vhost", Access.api(SITES_MANAGE).confirmedChanges(), DeleteVhost::new));
        r.add(new Route("/api/vhost_key", Access.api(SITES_MANAGE).confirmingEvery(), VhostKeyApi::new));
        r.add(new Route("/vhost_cf_sync", Access.api(SITES_MANAGE), VhostCloudflareSync::new));
        r.add(new Route("/api/vhost_users", Access.api(SITES_VIEW, SITES_MANAGE).reading("php_version_status"), VhostUsers::new));
        r.add(new Route("/vhost_php_api", Access.api(SITES_VIEW, SITES_MANAGE), VhostPhpSettingsApi::new));
        r.add(new Route("/api/fix_permissions", Access.api(SITES_MANAGE), FixPermissionsApi::new));
        r.add(new Route("/api/vhost_caching", Access.api(SITES_VIEW, SITES_MANAGE), VhostCachingApi::new));
        r.add(new Route("/api/vhost_https", Access.api(SITES_VIEW, SITES_MANAGE), VhostHttpsApi::new));
        // Installing acme.sh is a package on the system: system.manage, with a recent confirmation (VHOST-OVERHAUL.md stage 4).
        r.add(new Route("/api/vhost_certificate", Access.apiByAction(SITES_VIEW, Map.of("install_acme", SYSTEM_MANAGE), SITES_MANAGE), VhostCertificateApi::new));
        // The FTP server is the system's; a site's FTP user writes its files as files.manage does, and outlives the session.
        r.add(new Route("/ftp", Access.page(FILES), () -> new SimplePage(PanelContent::getFtpHtml)));
        r.add(new Route("/api/ftp", Access.apiByAction(FILES, Map.of("turn_on", SYSTEM_MANAGE, "turn_off", SYSTEM_MANAGE, "start_again", SYSTEM_MANAGE), FILES).confirmedChanges(), FtpApi::new));
        r.add(new Route("/api/vhost_regenerate", Access.api(SITES_MANAGE), VhostRegenerateApi::new));
        r.add(new Route("/api/vhost_checker", Access.api(SITES_VIEW, SITES_MANAGE), VhostCheckerApi::new));
        r.add(new Route("/api/ssl_diagnostics", Access.api(SITES_VIEW), SslDiagnosticsApi::new));
        r.add(new Route("/api/fix_all_ssl_permissions", Access.api(SITES_MANAGE), FixAllSslPermissionsApi::new));
        r.add(new Route("/api/nginx_health", Access.api(SITES_VIEW, SITES_MANAGE), NginxHealthApi::new));
        r.add(new Route("/cloudflare", Access.page(SITES_VIEW), () -> new SimplePage(PanelContent::getCloudflareHtml)));
        r.add(new Route("/cloudflare_api", Access.api(SITES_VIEW, SITES_MANAGE).reading("test").confirmingChanges(), CloudflareApi::new));
        // Files and backups: reading the sites' files means reading their passwords
        r.add(new Route("/files", Access.page(FILES), () -> new SimplePage(PanelContent::getFilesHtml)));
        // The action read by root (SITES-OUT-OF-ROOT.md stage 6d): each change runs only for its own request.
        r.add(new Route("/files_api", Access.apiByAction(FILES, Map.of(), FILES), FilesApi::new));
        r.add(new Route("/website_backups", Access.page(FILES), () -> new SimplePage(PanelContent::getWebsiteBackupsHtml)));
        r.add(new Route("/api/website_backups/list", Access.api(FILES), WebsiteBackupsApi::new));
        r.add(new Route("/api/website_backups/create", Access.api(FILES), WebsiteBackupsApi::new));
        // A backup holds the site's ssl/, its key with it: deleting one and taking one away ask who you are.
        r.add(new Route("/api/website_backups/delete", Access.api(FILES).confirmedChanges(), WebsiteBackupsApi::new));
        r.add(new Route("/api/website_backups/download", Access.api(FILES).confirmingEvery(), WebsiteBackupsApi::new));

        // Database
        r.add(new Route("/list_mysql_user_db", Access.page(DB_VIEW), () -> new SimplePage(PanelContent::getListMysqlUserDbHtml)));
        r.add(new Route("/get_mysql_user_db_list", Access.api(DB_VIEW), ListMysqlUsersDatabases::new));
        r.add(new Route("/add_mysql_user_db", Access.page(DB_MANAGE), () -> new SimplePage(PanelContent::getAddMysqlUserDbHtml)));
        r.add(new Route("/insert_mysql_user_db", Access.api(DB_MANAGE), CreateMysqlUserDatabase::new));
        // A site's MySQL user to this machine only, or open from outside (only from the MySQL page's list).
        r.add(new Route("/mysql_user_remote", Access.api(DB_MANAGE), org.daemoxcp.web.handlers.mysql.MysqlUserRemote::new));
        // The site that uses an account (MYSQL-ACCOUNT-CERTS.md stage 2): the panel's sites to choose from, and the change.
        r.add(new Route("/mysql_user_site", Access.api(DB_VIEW, DB_MANAGE), org.daemoxcp.web.handlers.mysql.MysqlUserSite::new));
        r.add(new Route("/delete_mysql_user", Access.api(DB_MANAGE), DeleteMysqlUser::new));
        r.add(new Route("/change_mysql_user", Access.api(DB_MANAGE), ChangeMysqlUserPassword::new));
        // It hands out a password: confirmed first, every time the confirmation is over.
        r.add(new Route("/mysql_user_password", Access.api(DB_MANAGE).confirmingEvery(), org.daemoxcp.web.handlers.mysql.MysqlUserPassword::new));
        r.add(new Route("/change-mysql-password", Access.page(DB_MANAGE), () -> new SimplePage(PanelContent::getChangeMysqlPasswordHtml)));
        r.add(new Route("/update_mysql_description", Access.api(DB_MANAGE), UpdateMysqlDescription::new));
        r.add(new Route("/primary_keys", Access.page(DB_VIEW), () -> new SimplePage(PanelContent::getPrimaryKeysHtml)));
        // Analysis only: lists the databases and looks at the tables, changes nothing
        r.add(new Route("/primary_keys_api", Access.api(DB_VIEW), PrimaryKeysApi::new));
        // Import and export move the data: whoever sees them can also take them away
        r.add(new Route("/sql_import", Access.page(DB_MANAGE), () -> new SimplePage(PanelContent::getSqlImportHtml)));
        r.add(new Route("/api/sql/files", Access.api(DB_MANAGE), SqlFilesList::new));
        r.add(new Route("/api/sql/databases", Access.api(DB_VIEW), SqlDatabasesList::new));
        r.add(new Route("/api/sql/import/start", Access.api(DB_MANAGE), SqlImportStart::new));
        r.add(new Route("/api/sql/import/status", Access.api(DB_MANAGE), SqlImportStatus::new));
        r.add(new Route("/api/sql/import/cancel", Access.api(DB_MANAGE), SqlImportCancel::new));
        r.add(new Route("/api/sql/import/prerequisites", Access.api(DB_MANAGE), SqlImportPrerequisites::new));
        r.add(new Route("/sql_export", Access.page(DB_MANAGE), () -> new SimplePage(PanelContent::getSqlExportHtml)));
        r.add(new Route("/api/sql/export/start", Access.api(DB_MANAGE), SqlExportStart::new));
        r.add(new Route("/api/sql/export/status", Access.api(DB_MANAGE), SqlExportStatus::new));
        r.add(new Route("/api/sql/export/files", Access.api(DB_MANAGE), SqlExportsList::new));
        r.add(new Route("/api/sql/export/download", Access.api(DB_MANAGE), SqlExportDownload::new));
        r.add(new Route("/api/sql/export/delete", Access.api(DB_MANAGE), SqlExportDelete::new));
        r.add(new Route("/truncate_db", Access.page(DB_MANAGE), () -> new SimplePage(PanelContent::getTruncateDatabaseHtml)));
        r.add(new Route("/api/truncate_database", Access.api(DB_MANAGE), TruncateDatabaseApi::new));

        // Services
        r.add(new Route("/php_config", Access.page(SERVICES_VIEW), () -> new SimplePage(PanelContent::getPhpConfigHtml)));
        // validate and validate_security check a text without saving it: no confirmation
        r.add(new Route("/php_config_api", Access.api(SERVICES_VIEW, SERVICES_MANAGE).reading("validate", "validate_security", "install_extension_status", "jail_job_status"), PhpConfigApi::new));
        r.add(new Route("/mysql_config", Access.page(SERVICES_VIEW), () -> new SimplePage(PanelContent::getMysqlConfigHtml)));
        // The process list and the slow log carry the text of every site's queries, their rows included: whoever may
        // take the databases away (databases.manage), not the viewer (security review 01/12/2026, F51).
        r.add(new Route("/mysql_config_api", Access.api(SERVICES_VIEW, SERVICES_MANAGE).reading("validate_mycnf")
                .readingWith(DB_MANAGE, "processlist", "slow_log"), MysqlConfigApi::new));
        r.add(new Route("/mysql_ssl", Access.page(SERVICES_VIEW), () -> new SimplePage(PanelContent::getMysqlSslHtml)));
        r.add(new Route("/kafka", Access.page(SERVICES_VIEW), () -> new SimplePage(PanelContent::getKafkaHtml)));
        r.add(new Route("/kafka_api", Access.apiByAction(SERVICES_VIEW, KAFKA_ACTIONS, SERVICES_MANAGE), KafkaApi::new));
        // The stream only opens a job already requested with a POST "stream_start", which needs services.manage
        r.add(new Route("/kafka_sse", Access.api(SERVICES_MANAGE), KafkaEventStream::new));

        // Sistema
        // The settings actions that only read or preview: no confirmation to open the Settings page
        r.add(new Route("/system_api", Access.apiByAction(SYSTEM_VIEW, SYSTEM_ACTIONS, SYSTEM_MANAGE)
                .reading("report_status", "report_preview", "proxy_status", "http_redirect_status", "addresses_status", "panel_door_status", "panel_door_check"), SystemApi::new));
        r.add(new Route("/updates", Access.page(SYSTEM_VIEW), () -> new SimplePage(PanelContent::getUpdatesHtml)));
        r.add(new Route("/server", Access.page(SYSTEM_VIEW), () -> new SimplePage(PanelContent::getServerHtml)));
        r.add(new Route("/security", Access.page(SYSTEM_VIEW), () -> new SimplePage(PanelContent::getSecurityHtml)));
        r.add(new Route("/cron", Access.page(SYSTEM_VIEW), () -> new SimplePage(PanelContent::getCronHtml)));
        r.add(new Route("/cron_api", Access.api(SYSTEM_VIEW, SYSTEM_MANAGE), CronApi::new));
        r.add(new Route("/admins", Access.page(ADMINS), () -> new SimplePage(PanelContent::getAdminsHtml)));
        r.add(new Route("/api/admins", Access.api(ADMINS), AuthHandlers.AdminsApi::new));
        r.add(new Route("/settings", Access.page(SETTINGS), () -> new SimplePage(PanelContent::getSettingsHtml)));

        // Your own account: every role
        r.add(new Route("/account", Access.page(ACCOUNT), () -> new SimplePage(PanelContent::getAccountHtml)));
        r.add(new Route("/api/theme", Access.api(ACCOUNT), ThemeApi::new));
        r.add(new Route("/api/account", Access.api(ACCOUNT), AuthHandlers.AccountInfo::new));
        // "Stay signed in", two minutes before the half hour without activity ends the session (WebSessions).
        r.add(new Route("/api/session", Access.api(ACCOUNT), AuthHandlers.SessionStay::new));
        // What lets someone sign in as you: only with a recent confirmation of who you are (F2, F12, 01/12/2026).
        r.add(new Route("/api/account/email/request", Access.api(ACCOUNT).confirmingChanges(), AuthHandlers.EmailChangeRequest::new));
        r.add(new Route("/api/account/email/confirm", Access.api(ACCOUNT).confirmingChanges(), AuthHandlers.EmailChangeConfirm::new));
        r.add(new Route("/api/passkeys/register-options", Access.api(ACCOUNT).confirmingChanges(), AuthHandlers.PasskeyRegisterOptions::new));
        r.add(new Route("/api/passkeys/register", Access.api(ACCOUNT).confirmingChanges(), AuthHandlers.PasskeyRegister::new));
        r.add(new Route("/api/passkeys/delete", Access.api(ACCOUNT).confirmingChanges(), AuthHandlers.PasskeyDelete::new));
        // Confirming who you are before a dangerous operation (Access.CONFIRMED): every role, for its own session.
        r.add(new Route("/api/stepup", Access.api(ACCOUNT), AuthHandlers.StepUp::new));
        return r;
    }

    /**
     * The work part's handlers (ROOT-REDUCTION.md): one per work route, the same class the panel run as one process uses.
     * Who may use them was checked by the root part before it forwarded the request.
     */
    public static java.util.Map<String, HttpHandler> workRoutes() {
        java.util.Map<String, HttpHandler> m = new java.util.HashMap<>();
        for (Route r : all())
            if (org.daemoxcp.web.system.WorkPart.ROUTES.contains(r.path()) || org.daemoxcp.web.system.WorkPart.SPLIT_ROUTES.containsKey(r.path())
                    || org.daemoxcp.web.system.WorkPart.STREAM_ROUTES.contains(r.path()))
                m.put(r.path(), r.handler().get());
        return m;
    }

    /** Registers every route on the server, with its check in front. */
    public static void register(SSLWebServer server) {
        for (Route route : all()) server.addContext(route.path(), route.access(), route.handler().get());
    }
}
