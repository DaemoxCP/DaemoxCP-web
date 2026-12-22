package org.daemoxcp.web.handlers.php;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.PhpTarget;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * The PHP page's API (/php_config_api): its readings (GET) and its changes (POST), on the server's PHP or a version's
 * jail (PhpTarget).
 *
 * <p>In the pages' shape since PAGES-SHAPE.md section 13 (06/12/2026): until then another method got no answer at all,
 * a session that was not valid an English "Unauthorized", the token came in the body and went back in every answer,
 * the body was read whole whatever its size, an unknown action was written back into the answer as it came and was a
 * 200, a refusal was a 200 with {@code success: false}, an extension's name was trimmed (rule r4), a number was taken for
 * a text, a save without its text wrote an empty php.ini, a save whose PHP-FPM did not restart said it had, and an
 * extension's job that failed put the exception's text on the page (rule r19).
 */
public class PhpConfigApi implements HttpHandler {
    static final Logger LOGGER = Logger.getLogger(PhpConfigApi.class.getName());

    /** php.ini or the pool's file with a few values: the longest body. Beyond it 413, never read further. */
    static final int MAX_BODY = 1_000_000;

    /** The readings (GET). */
    static final Set<String> READS = Set.of("info", "get_ini", "get_params", "extensions", "versions", "get_www_conf",
            "opcache", "error_log", "fpm_status", "security_check", "backups");

    /** The changes and the questions about a text or a job (POST). */
    static final Set<String> CHANGES = Set.of("validate", "validate_security", "save_ini", "save_params", "save_www_conf",
            "restart_fpm", "reload_fpm", "install_extension", "install_extension_status", "jail_install", "jail_remove",
            "sites_to_jails", "sites_to_host", "host_php_remove", "host_php_reinstall", "set_default", "jail_job_status",
            "reset_opcache", "clear_error_log", "restore_backup");

    /** The values a change may carry that are texts: anything else in their place is refused by its name (rule r4). */
    static final Set<String> TEXTS = Set.of("content", "ext", "jobId", "phpVersion", "confirm", "backup_file", "file_type", "phpTarget");

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if ("GET".equals(exchange.getRequestMethod())) read(exchange);
            else change(exchange, sessionId);
        }, "GET", "POST");
    }

    /** The actions that act on one PHP, the server's or a version's jail (PHP-JAILS.md stage 4): they need its target. */
    static final java.util.Set<String> TARGETED = java.util.Set.of("info", "get_ini", "get_params", "extensions", "get_www_conf",
            "opcache", "error_log", "fpm_status", "security_check", "backups", "save_ini", "save_params", "save_www_conf",
            "restart_fpm", "reload_fpm", "install_extension", "reset_opcache", "clear_error_log", "restore_backup");

    /**
     * The PHP a request acts on: its {@code phpTarget} ("host" or a version whose jail is there), or, without one, the
     * PHP the sites use (PhpTarget.preferred). Null when the one asked for is not there.
     */
    static PhpTarget target(String id) {
        return id == null || id.isEmpty() ? PhpTarget.preferred() : targets.apply(id);
    }

    /** A target by its id (PhpTarget.of); PhpConfigApiShapeTest gives one of its own, a fake jail. */
    static volatile java.util.function.Function<String, PhpTarget> targets = PhpTarget::of;

    /** A reading: an action not one of READS 400, a PHP not there 404; the token never in the answer. */
    private void read(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        String action = ExchangeHelpers.param(query, "action");
        if (action == null || !READS.contains(action)) {
            ExchangeHelpers.fail(exchange, 400, "server.common.unknownRequest");
            return;
        }
        PhpTarget t = TARGETED.contains(action) ? target(ExchangeHelpers.param(query, "phpTarget")) : null;
        if (TARGETED.contains(action) && t == null) {
            ExchangeHelpers.fail(exchange, 404, "server.php.noTarget");
            return;
        }
        JSONObject response = new JSONObject().put("success", true);
        if (t != null) response.put("phpTarget", t.id());

        switch (action) {
            case "info":
                response.put("version", PhpFpm.getPhpVersion(t));
                response.put("host", t.host());
                response.put("jail", t.host() ? "" : t.jail());
                response.put("ini_path", PhpIni.PHP_INI_PATH);
                response.put("fpm_running", PhpFpm.checkPhpFpmRunning(t));
                response.put("fpm_pool_path", t.host() ? PhpFpm.PHP_FPM_POOL_PATH : "");
                break;
            case "get_ini":
                response.put("content", PhpIni.readPhpIni(t));
                break;
            case "get_params":
                response.put("params", PhpIni.getQuickParams(t));
                break;
            case "extensions": {
                JSONArray loadedExts = PhpExtensions.getPhpExtensions(t);
                response.put("extensions", loadedExts);
                String phpPrefix = PhpExtensions.getPhpPkgPrefix(t);
                java.util.Set<String> loadedLower = new java.util.HashSet<>();
                for (int i = 0; i < loadedExts.length(); i++) loadedLower.add(loadedExts.getString(i).toLowerCase());
                response.put("phpPrefix", phpPrefix);
                response.put("managed", PhpExtensions.getManagedExtensions(t, phpPrefix, loadedLower));
                break;
            }
            // The versions a site may choose, each with its jail (PHP-JAILS.md stage 1).
            case "versions": {
                JSONObject v = PhpVersions.list();
                for (String k : v.keySet()) response.put(k, v.get(k));
                break;
            }
            case "get_www_conf": {
                // A jail has no www pool: its sites' pools are the panel's (SitePhp).
                String www = PhpFpm.readWwwConf(t);
                response.put("noPool", www == null).put("content", www == null ? "; " + I18n.tr("server.php.noWwwInJail") : www);
                break;
            }
            case "opcache":
                response.put("opcache", PhpOpcache.getOpcacheStatus(t));
                break;
            case "error_log": {
                // How many lines: digits only, at least one (a word, a sign, a space refused, never taken for 100).
                String asked = ExchangeHelpers.param(query, "lines");
                int lines = 100;
                if (asked != null) {
                    if (!asked.matches("[1-9][0-9]{0,6}")) {
                        ExchangeHelpers.fail(exchange, 400, "server.php.badLines");
                        return;
                    }
                    lines = Integer.parseInt(asked);
                }
                if (lines > PhpErrorLog.ERROR_LOG_MAX_LINES) lines = PhpErrorLog.ERROR_LOG_MAX_LINES;
                response.put("log", PhpErrorLog.readErrorLog(t, lines));
                response.put("lines_requested", lines);
                break;
            }
            case "fpm_status":
                response.put("status", PhpFpm.getFpmDetailedStatus(t));
                break;
            case "security_check":
                response.put("checks", PhpIni.performSecurityCheck(t));
                break;
            case "backups":
                response.put("backups", PhpBackups.listBackups(t));
                break;
            default:
                throw new IllegalStateException("a reading without its case: " + action);
        }
        ExchangeHelpers.json(exchange, 200, response);
    }

    /**
     * A change: the token in the header, the body up to MAX_BODY, the action one of CHANGES and its values of their type
     * (400 by name otherwise), the PHP asked for there (404). A refusal is {success: false, error} with its status; every
     * change that reached the PHP in the audit log with its outcome, an extension's at the end of its job.
     */
    private void change(HttpExchange exchange, String sessionId) throws IOException {
        if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
        JSONObject request = ExchangeHelpers.request(exchange, MAX_BODY);
        if (request == null) return;
        String action = request.opt("action") instanceof String a && CHANGES.contains(a) ? a : null;
        if (action == null) {
            ExchangeHelpers.fail(exchange, 400, "server.common.unknownRequest");
            return;
        }
        String bad = badField(action, request);
        if (bad != null) {
            ExchangeHelpers.failText(exchange, 400, I18n.tr("server.php.badField", Map.of("field", bad)));
            return;
        }
        // An empty php.ini or pool file is never saved: PHP-FPM would start on PHP's defaults, or without its pool.
        if ((action.equals("save_ini") || action.equals("save_www_conf")) && request.getString("content").isBlank()) {
            ExchangeHelpers.fail(exchange, 400, "server.php.emptyNotSaved");
            return;
        }
        String who = Main.sessionsManager.getUsername(sessionId), ip = RequestOrigin.getRealIpAddress(exchange);
        PhpTarget t = TARGETED.contains(action) ? target(request.optString("phpTarget", "")) : null;
        if (TARGETED.contains(action) && t == null) {
            ExchangeHelpers.fail(exchange, 404, "server.php.noTarget");
            return;
        }
        String content = request.optString("content", null);

        switch (action) {
            case "validate": {
                boolean valid = PhpIni.validatePhpIniSyntax(content);
                JSONObject r = new JSONObject().put("success", true).put("valid", valid);
                if (!valid) r.put("error", I18n.tr("server.php.invalidSyntax"));
                ExchangeHelpers.json(exchange, 200, r);
                return;
            }
            case "validate_security": {
                JSONArray warnings = PhpIni.validateSecuritySettings(content);
                ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("warnings", warnings)
                        .put("has_warnings", warnings.length() > 0));
                return;
            }
            case "save_ini":
                saved(exchange, t, action, who, ip, "", PhpIni.savePhpIni(t, content), true, "server.php.savedRestarted");
                return;
            case "save_params":
                saved(exchange, t, action, who, ip, "", PhpIni.saveQuickParams(t, request.getJSONObject("params")), true,
                        "server.php.paramsSaved");
                return;
            case "save_www_conf":
                saved(exchange, t, action, who, ip, "", PhpFpm.saveWwwConf(t, content), true, "server.php.poolSaved");
                return;
            case "restart_fpm":
                saved(exchange, t, action, who, ip, "", PhpFpm.restartPhpFpm(t) ? null
                        : PhpRefusal.failed(I18n.tr("server.php.restartFailed")), false, "server.php.restarted");
                return;
            case "reload_fpm":
                saved(exchange, t, action, who, ip, "", PhpFpm.reloadPhpFpm(t) ? null
                        : PhpRefusal.failed(I18n.tr("server.php.reloadFailed")), false, "server.php.reloaded");
                return;
            case "reset_opcache":
                saved(exchange, t, action, who, ip, "", PhpOpcache.resetOpcache(t) ? null
                        : PhpRefusal.failed(I18n.tr("server.php.opcacheResetFailed")), false, "server.php.opcacheReset");
                return;
            case "clear_error_log":
                saved(exchange, t, action, who, ip, "", PhpErrorLog.clearErrorLog(t) ? null
                        : PhpRefusal.failed(I18n.tr("server.php.logClearFailed")), false, "server.php.logCleared");
                return;
            case "restore_backup": {
                String backupFile = request.getString("backup_file");
                String fileType = request.optString("file_type", "ini");
                saved(exchange, t, action, who, ip, " file=" + backupFile, PhpBackups.restoreBackup(t, backupFile, fileType), true,
                        "server.php.restored");
                return;
            }
            // Installing an extension is a `pkg install`: it can take minutes and
            // sits behind Cloudflare, which stops waiting for the origin after 125 seconds
            // (Proxy Read Timeout, changeable only on Enterprise). A request that
            // times out leaves the state unknown while pkg carries on by itself, and the
            // page no longer knows what happened. So: an identifier is returned right
            // away and the page follows the log.
            case "install_extension": {
                // The name as it came, never trimmed (rule r4): one of the list or refused.
                String ext = request.getString("ext");
                boolean allowed = false;
                for (String[] e : PhpExtensions.MANAGED_EXTS) if (e[0].equals(ext)) allowed = true;
                if (!allowed) {
                    ExchangeHelpers.fail(exchange, 400, "server.php.ext.notAllowedName");
                    return;
                }
                // A pkg install can drag in dependency updates: if it starts while another
                // job has removed the protections, it changes those too. It waits its turn.
                String id = "php-ext-" + System.currentTimeMillis();
                PhpTarget target = t;
                String busy = org.daemoxcp.web.system.PackageQueue.take(id, I18n.tr("server.php.ext.jobLabel", Map.of("ext", ext)));
                if (busy != null) {
                    ExchangeHelpers.failText(exchange, 409, busy);
                    return;
                }
                KafkaJob j = new KafkaJob(id, "install_extension", I18n.tr("server.php.ext.jobTitle", Map.of("ext", ext)));
                PhpExtensions.extJobs.put(id, j);
                // Runs in another thread: with the language of whoever asked for it.
                org.daemoxcp.web.system.PackageQueue.start(id, "php-ext-" + target.id() + "-" + ext, I18n.withCurrent(() -> {
                    j.status = "running";
                    j.appendLog(I18n.tr("server.php.ext.logStart", Map.of("ext", ext)));
                    try {
                        JSONObject r = PhpExtensions.installPhpExtension(target, ext);
                        j.appendLog(r.optString("log", "").isEmpty() ? I18n.tr("server.php.ext.noOutput") : r.optString("log"));
                        j.result = r;
                        j.status = r.optBoolean("success") ? "completed" : "error";
                        if (!r.optBoolean("success")) j.errorMessage = r.optString("message", I18n.tr("server.php.ext.failed"));
                        PhpVersions.audit(who, "PHP_EXTENSION_INSTALLED", "php=" + target.id() + " ext=" + ext,
                                r.optBoolean("success") ? null : r.optString("message", "failed"), ip);
                    } catch (Exception ex) {
                        j.status = "error";
                        j.errorMessage = failed("Installing the PHP extension " + ext, ex);
                        j.appendLog(j.errorMessage);
                        PhpVersions.audit(who, "PHP_EXTENSION_INSTALLED", "php=" + target.id() + " ext=" + ext,
                                "error: " + ex.getClass().getSimpleName(), ip);
                    }
                    j.endTime = System.currentTimeMillis();
                }));
                ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("jobId", id).put("async", true));
                return;
            }
            case "install_extension_status": {
                KafkaJob j = PhpExtensions.extJobs.get(request.optString("jobId", ""));
                if (j == null) ExchangeHelpers.fail(exchange, 404, "server.php.ext.noJob");
                else ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("job", j.toJson()));
                return;
            }
            // A version's jail made (a job the page follows) or removed (PHP-JAILS.md stage 1).
            case "jail_install":
                answer(exchange, PhpVersions.install(request.optString("phpVersion", ""), who, ip));
                return;
            case "jail_remove":
                answer(exchange, PhpVersions.remove(request.optString("phpVersion", ""), who, ip));
                return;
            // Every site to the jails, or back (PHP-JAILS.md stage 3).
            case "sites_to_jails":
            case "sites_to_host":
                answer(exchange, PhpVersions.sites(action.equals("sites_to_jails"), who, ip));
                return;
            // The server's own PHP removed once every site runs in a jail, or installed again (PHP-JAILS.md stage 7).
            case "host_php_remove":
            case "host_php_reinstall":
                // Packages taken away: said in the request too, not only in the page's question.
                if (action.equals("host_php_remove") && !"REMOVE".equals(request.optString("confirm", ""))) {
                    ExchangeHelpers.fail(exchange, 400, "server.common.confirmMissing");
                    return;
                }
                answer(exchange, PhpVersions.hostPhp(action.equals("host_php_remove"), who, ip));
                return;
            // The default version chosen (PHP-JAILS.md stage 4): the sites on "Default" follow it, a job.
            case "set_default":
                answer(exchange, PhpVersions.setDefault(request.optString("phpVersion", ""), who, ip));
                return;
            case "jail_job_status":
                answer(exchange, PhpVersions.jobStatus(request.optString("jobId", "")));
                return;
            default:
                throw new IllegalStateException("a change without its case: " + action);
        }
    }

    /**
     * The first value that is not what this action takes, by its name; null when all are. A text where a text goes
     * (TEXTS), an object for the quick settings; the values an action cannot do without, there.
     */
    static String badField(String action, JSONObject request) {
        for (String name : TEXTS) if (request.has(name) && !(request.opt(name) instanceof String)) return name;
        if (request.has("params") && request.optJSONObject("params") == null) return "params";
        boolean text = Set.of("validate", "validate_security", "save_ini", "save_www_conf").contains(action);
        if (text && !request.has("content")) return "content";
        if (action.equals("save_params") && !request.has("params")) return "params";
        if (action.equals("install_extension") && !request.has("ext")) return "ext";
        if (action.equals("restore_backup") && request.optString("backup_file", "").isEmpty()) return "backup_file";
        if (action.equals("restore_backup") && request.has("file_type") && !Set.of("ini", "www_conf").contains(request.getString("file_type")))
            return "file_type";
        return null;
    }

    /**
     * A change of a PHP answered: done 200 with its sentence (PHP-FPM restarted first when restart: a restart that
     * fails is said, 500, the file saved all the same), refused with its own status; either way a line in the audit log.
     */
    private static void saved(HttpExchange exchange, PhpTarget t, String action, String who, String ip, String detail,
                              PhpRefusal refused, boolean restart, String doneKey) throws IOException {
        if (refused == null && restart && !PhpFpm.restartPhpFpm(t))
            refused = PhpRefusal.failed(I18n.tr("server.php.savedNotRestarted"));
        // Every change of a PHP in the audit log (r22), with the PHP it was made on and its outcome.
        PhpVersions.audit(who, "PHP_" + action.toUpperCase(java.util.Locale.ROOT), "php=" + t.id() + detail,
                refused == null ? null : refused.text(), ip);
        if (refused != null) ExchangeHelpers.failText(exchange, refused.status(), refused.text());
        else ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true).put("phpTarget", t.id())
                .put("message", I18n.tr(doneKey)));
    }

    /**
     * A failure said by its kind, for the page and a job's log; its words, which may hold a path or a command's own, in
     * the panel's log only (rule r19). Every job of the PHP page says its failures through here.
     */
    static String failed(String what, Exception e) {
        LOGGER.log(java.util.logging.Level.WARNING, what + " failed", e);
        return ExchangeHelpers.failure(e);
    }

    /** PhpVersions' answer: its own status when refused (taken out of the body), 200 otherwise. */
    private static void answer(HttpExchange exchange, JSONObject r) throws IOException {
        int status = r.optBoolean("success") ? 200 : r.optInt("status", 500);
        r.remove("status");
        ExchangeHelpers.json(exchange, status, r);
    }
}
