package org.daemoxcp.web.system;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.util.Map;

/**
 * A site's PHP version from its page (PHP-JAILS.md stage 2): its state, and the move to another version as a job the
 * page follows. The first move into a jail also moves MySQL's socket, which restarts MySQL: more than Cloudflare waits
 * for one request, so a job; the restart of the panel waits for it (RunningWork). Root's: the page (VhostUsers) runs in the
 * work part and asks root (SiteOps, SITES-OUT-OF-ROOT.md stage 6c), the job runs here in the request's language.
 */
final class SitePhpVersion {

    private SitePhpVersion() {}

    static final Map<String, KafkaJob> jobs = new java.util.concurrent.ConcurrentHashMap<>();
    static { RunningWork.watch(() -> KafkaJob.firstRunning(jobs.values())); }

    /** The site's choice, where its PHP runs, the options (the page's GET ?action=php&site=...). */
    static JSONObject state(String site) {
        return new JSONObject(SitePhp.state(site)).put("success", true);
    }

    /** The job started (the page's POST {action: "php_version", vhost, phpChoice}), its line written by the job with who asked. */
    static JSONObject start(String site, String choice, String who, String ip) {
        JSONObject r = new JSONObject();
        if (!SitePhp.validChoice(choice)) return r.put("success", false).put("error", I18n.tr("server.sitePhp.badChoice"));
        String id = "site-php-" + System.currentTimeMillis();
        KafkaJob j = new KafkaJob(id, "php_version", I18n.tr("server.sitePhp.jobTitle", Map.of("site", site)));
        jobs.put(id, j);
        Thread t = new Thread(I18n.withCurrent(() -> {
            j.status = "running";
            String why;
            try {
                why = SitePhp.place(site, choice, j::appendLog);
            } catch (Exception e) {
                // The kind of error on the page, its text in the log (rule r19).
                java.util.logging.Logger.getLogger(SitePhpVersion.class.getName()).log(java.util.logging.Level.WARNING,
                        "PHP of " + site + " not moved", e);
                why = e.getClass().getSimpleName();
            }
            j.status = why == null ? "completed" : "error";
            j.result = new JSONObject().put("success", why == null).put("message", why == null
                    ? I18n.tr("server.sitePhp.moved", Map.of("site", site))
                    : I18n.tr("server.sitePhp.notMoved", Map.of("site", site, "why", org.daemoxcp.web.webserver.SSLWebServer.withoutPaths(why))));
            if (why != null) j.errorMessage = j.result.getString("message");
            org.daemoxcp.web.security.AuthStore.audit(who == null ? "" : who, "SITE_PHP_VERSION",
                    "vhost=" + site + " choice=" + choice + " success=" + (why == null), ip == null ? "" : ip);
            j.endTime = System.currentTimeMillis();
        }), "site-php-" + site);
        t.start();
        return r.put("success", true).put("jobId", id).put("async", true);
    }

    /** A job's state (the page's POST {action: "php_version_status", jobId}). */
    static JSONObject status(String id) {
        KafkaJob j = jobs.get(id == null ? "" : id);
        return j == null ? new JSONObject().put("success", false).put("error", I18n.tr("server.php.ext.noJob"))
                : new JSONObject().put("success", true).put("job", j.toJson());
    }
}
