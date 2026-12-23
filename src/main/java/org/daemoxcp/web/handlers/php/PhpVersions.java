package org.daemoxcp.web.handlers.php;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.PhpJails;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Path;
import java.util.Map;

/**
 * The PHP page's versions (PHP-JAILS.md stage 1, 30/11/2026): the versions a site may choose, each with its jail made
 * or removed from here (PhpJails, as root).
 *
 * <p>Making a jail downloads FreeBSD's base and installs packages, minutes: a job the page follows, with the package
 * turn (PackageQueue: one pkg at a time) and the restart waiting for it (RunningWork). Its log also goes to a file of
 * root's ({@code /var/db/daemoxcp-web/php-jails/<job>.log}), which outlives the panel's memory.
 */
public final class PhpVersions {

    private PhpVersions() {}

    /** The jobs, followed by the page. */
    static final Map<String, KafkaJob> jobs = new java.util.concurrent.ConcurrentHashMap<>();
    static { org.daemoxcp.web.system.RunningWork.watch(() -> KafkaJob.firstRunning(jobs.values())); }

    static String defaultVersion() { return PhpJails.defaultVersion(); }

    /** The action "versions" (GET): the versions, and where the sites' PHP runs (stage 3's step). */
    static JSONObject list() {
        java.util.List<String> onHost = org.daemoxcp.web.system.SitesToJails.onHost(), inJails = org.daemoxcp.web.system.SitesToJails.inJails();
        JSONArray a = new JSONArray();
        for (Map<String, Object> m : PhpJails.status()) a.put(new JSONObject(m));
        return new JSONObject().put("success", true).put("versions", a).put("default", defaultVersion())
                // Null when the sites' folder could not be read: the page says so, never "no site on this PHP".
                .put("sitesOnHost", onHost == null ? JSONObject.NULL : new JSONArray(onHost))
                .put("sitesInJails", inJails == null ? JSONObject.NULL : inJails.size())
                .put("moved", org.daemoxcp.web.system.SitesToJails.moved()).put("hostPhp", PhpJails.hostVersion())
                // The server's own PHP once every site runs in a jail (stage 7): removable, or its way back.
                .put("hostPhpState", new JSONObject(org.daemoxcp.web.system.HostPhp.state()))
                .put("hostFpmOn", !PhpJails.hostVersion().isEmpty() && org.daemoxcp.web.system.SitesToJails.hostFpmOn())
                // The PHPs the page's controls act on (stage 4), and the one it opens on: the one the sites use.
                .put("targets", new JSONArray(org.daemoxcp.web.system.PhpTarget.all()))
                .put("preferred", preferred());
    }

    /**
     * The actions "host_php_remove" and "host_php_reinstall" (PHP-JAILS.md stage 7): the server's own PHP removed once
     * every site runs in a jail, or installed again; a job the page follows, with the package turn.
     */
    static JSONObject hostPhp(boolean remove, String who, String ip) {
        JSONObject r = new JSONObject();
        String id = "php-host-" + System.currentTimeMillis();
        String label = I18n.tr(remove ? "server.php.host.removeLabel" : "server.php.host.reinstallLabel");
        String busy = org.daemoxcp.web.system.PackageQueue.take(id, label);
        if (busy != null) return refused(409, busy);
        KafkaJob j = new KafkaJob(id, remove ? "host_php_remove" : "host_php_reinstall", label);
        jobs.put(id, j);
        Path file = logFile(id);
        String version = PhpJails.hostVersion();
        org.daemoxcp.web.system.PackageQueue.start(id, id, I18n.withCurrent(() -> {
            j.status = "running";
            PhpJails.Log log = line -> { j.appendLog(shortened(line, file)); toDisk(file, line); };
            String why;
            try {
                why = remove ? org.daemoxcp.web.system.HostPhp.remove(log) : org.daemoxcp.web.system.HostPhp.reinstall(log);
            } catch (Exception e) {
                why = PhpConfigApi.failed("The server's PHP " + (remove ? "removal" : "reinstall"), e);
            }
            j.status = why == null ? "completed" : "error";
            j.result = new JSONObject().put("success", why == null).put("message", why == null
                    ? I18n.tr(remove ? "server.php.host.removed" : "server.php.host.reinstalled")
                    : I18n.tr("server.php.host.notDone", Map.of("why", why)));
            if (why != null) j.errorMessage = j.result.getString("message");
            audit(who, remove ? "PHP_HOST_REMOVED" : "PHP_HOST_REINSTALLED", "version=" + (remove ? version : PhpJails.hostVersion()), why, ip);
            j.endTime = System.currentTimeMillis();
        }));
        return r.put("success", true).put("jobId", id).put("async", true);
    }

    /**
     * The actions "sites_to_jails" and "sites_to_host" (PHP-JAILS.md stage 3): every site moved, a job the page follows,
     * with the package turn (forward may make the default version's jail).
     */
    static JSONObject sites(boolean forward, String who, String ip) {
        JSONObject r = new JSONObject();
        String id = "php-sites-" + System.currentTimeMillis();
        String busy = org.daemoxcp.web.system.PackageQueue.take(id, I18n.tr(forward ? "server.php.sites.toJailsLabel" : "server.php.sites.toHostLabel"));
        if (busy != null) return refused(409, busy);
        KafkaJob j = new KafkaJob(id, forward ? "sites_to_jails" : "sites_to_host", I18n.tr(forward ? "server.php.sites.toJailsLabel" : "server.php.sites.toHostLabel"));
        jobs.put(id, j);
        Path file = logFile(id);
        org.daemoxcp.web.system.PackageQueue.start(id, id, I18n.withCurrent(() -> {
            j.status = "running";
            PhpJails.Log log = line -> { j.appendLog(shortened(line, file)); toDisk(file, line); };
            String why;
            try {
                why = forward ? org.daemoxcp.web.system.SitesToJails.forward(log) : org.daemoxcp.web.system.SitesToJails.back(log);
            } catch (Exception e) {
                why = PhpConfigApi.failed("Moving the sites " + (forward ? "to the jails" : "to the server's PHP"), e);
            }
            j.status = why == null ? "completed" : "error";
            j.result = new JSONObject().put("success", why == null).put("message", why == null
                    ? I18n.tr(forward ? "server.php.sites.toJailsDone" : "server.php.sites.toHostDone")
                    : I18n.tr("server.php.sites.notDone", Map.of("why", why)));
            if (why != null) j.errorMessage = j.result.getString("message");
            audit(who, forward ? "PHP_SITES_TO_JAILS" : "PHP_SITES_TO_HOST", "default=" + defaultVersion(), why, ip);
            j.endTime = System.currentTimeMillis();
        }));
        return r.put("success", true).put("jobId", id).put("async", true);
    }

    /** The PHP the page opens on, or "" when there is none. */
    static String preferred() {
        org.daemoxcp.web.system.PhpTarget t = org.daemoxcp.web.system.PhpTarget.preferred();
        return t == null ? "" : t.id();
    }

    /**
     * The action "set_default" (PHP-JAILS.md stage 4): the default version chosen, and the sites on "Default" moved to
     * it, a job the page follows, with the package turn (no install or other move of every site at the same time).
     */
    static JSONObject setDefault(String version, String who, String ip) {
        JSONObject r = new JSONObject();
        if (version == null || !version.matches("[0-9]\\.[0-9]{1,2}") || org.daemoxcp.web.system.PhpTarget.of(version) == null)
            return refused(404, I18n.tr("server.php.default.notThere", Map.of("v", String.valueOf(version))));
        String id = "php-default-" + System.currentTimeMillis();
        String busy = org.daemoxcp.web.system.PackageQueue.take(id, I18n.tr("server.php.default.jobLabel", Map.of("v", version)));
        if (busy != null) return refused(409, busy);
        KafkaJob j = new KafkaJob(id, "set_default", I18n.tr("server.php.default.jobLabel", Map.of("v", version)));
        jobs.put(id, j);
        Path file = logFile(id);
        String before = defaultVersion();
        org.daemoxcp.web.system.PackageQueue.start(id, id, I18n.withCurrent(() -> {
            j.status = "running";
            PhpJails.Log log = line -> { j.appendLog(shortened(line, file)); toDisk(file, line); };
            String why;
            try {
                why = org.daemoxcp.web.system.SitesToJails.changeDefault(version, log);
            } catch (Exception e) {
                why = PhpConfigApi.failed("Changing the default PHP to " + version, e);
            }
            j.status = why == null ? "completed" : "error";
            j.result = new JSONObject().put("success", why == null).put("message", why == null
                    ? I18n.tr("server.php.default.done", Map.of("v", version))
                    : I18n.tr("server.php.default.notDone", Map.of("v", version, "why", why)));
            if (why != null) j.errorMessage = j.result.getString("message");
            audit(who, "PHP_DEFAULT_CHANGED", "from=" + before + " to=" + version, why, ip);
            j.endTime = System.currentTimeMillis();
        }));
        return r.put("success", true).put("jobId", id).put("async", true);
    }

    /** Each action of this card in the audit log (r22), with its outcome; the reason cut short. */
    static void audit(String who, String action, String what, String why, String ip) {
        org.daemoxcp.web.security.AuthStore.audit(who == null ? "" : who, action, what + " success=" + (why == null)
                + (why == null ? "" : " why=" + (why.length() > 160 ? why.substring(0, 160) : why)), ip == null ? "" : ip);
    }

    /** Whether the version is one of those offered. */
    static boolean offered(String version) {
        for (Map<String, Object> m : PhpJails.status()) if (version.equals(m.get("version"))) return true;
        return false;
    }

    /** The action "jail_install": the job started, or why not. */
    static JSONObject install(String version, String who, String ip) {
        JSONObject r = new JSONObject();
        if (version == null || !version.matches("[0-9]\\.[0-9]{1,2}") || !offered(version))
            return refused(400, I18n.tr("server.php.jails.notOffered", Map.of("v", String.valueOf(version))));
        String id = "php-jail-" + System.currentTimeMillis();
        String busy = org.daemoxcp.web.system.PackageQueue.take(id, I18n.tr("server.php.jails.jobLabel", Map.of("v", version)));
        if (busy != null) return refused(409, busy);
        KafkaJob j = new KafkaJob(id, "jail_install", I18n.tr("server.php.jails.jobTitle", Map.of("v", version)));
        jobs.put(id, j);
        Path file = logFile(id);
        org.daemoxcp.web.system.PackageQueue.start(id, "php-jail-" + version, I18n.withCurrent(() -> {
            j.status = "running";
            // All of it on disk; on the page a long output (freebsd-update lists thousands of files) shortened, or the
            // job's last 300 lines would hold only that and not the steps around it (measured on the VM).
            PhpJails.Log log = line -> { j.appendLog(shortened(line, file)); toDisk(file, line); };
            try {
                String why = PhpJails.make(version, log);
                audit(who, "PHP_JAIL_MADE", "version=" + version, why, ip);
                j.status = why == null ? "completed" : "error";
                j.result = new JSONObject().put("success", why == null).put("message", why == null
                        ? I18n.tr("server.php.jails.made", Map.of("v", version))
                        : I18n.tr("server.php.jails.notMade", Map.of("v", version, "why", PhpJails.said(why))));
                if (why != null) j.errorMessage = j.result.getString("message");
            } catch (Exception e) {
                String why = PhpConfigApi.failed("Making the jail of PHP " + version, e);
                j.status = "error";
                j.errorMessage = I18n.tr("server.php.jails.notMade", Map.of("v", version, "why", why));
                log.line(why);
                audit(who, "PHP_JAIL_MADE", "version=" + version, why, ip);
            }
            j.endTime = System.currentTimeMillis();
        }));
        return r.put("success", true).put("jobId", id).put("async", true);
    }

    /** The action "jail_remove": done at once (a jail stopped, a dataset destroyed: seconds). */
    static JSONObject remove(String version, String who, String ip) {
        JSONObject r = new JSONObject();
        if (version == null || !version.matches("[0-9]\\.[0-9]{1,2}"))
            return refused(400, I18n.tr("server.php.jails.notOffered", Map.of("v", String.valueOf(version))));
        StringBuilder sb = new StringBuilder();
        Path file = logFile("php-jail-remove-" + System.currentTimeMillis());
        String why = PhpJails.remove(version, defaultVersion(), line -> { sb.append(line).append('\n'); toDisk(file, line); });
        audit(who, "PHP_JAIL_REMOVED", "version=" + version, why, ip);
        // Refused by the server's state (the default, still serving sites, still mounted): 409, with what it did.
        if (why != null) return refused(409, I18n.tr("server.php.jails.notRemoved", Map.of("v", version, "why", why))).put("log", sb.toString());
        return r.put("success", true).put("log", sb.toString()).put("message", I18n.tr("server.php.jails.removed", Map.of("v", version)));
    }

    /** The action "jail_job_status". */
    static JSONObject jobStatus(String id) {
        KafkaJob j = jobs.get(id == null ? "" : id);
        return j == null ? refused(404, I18n.tr("server.php.ext.noJob")) : new JSONObject().put("success", true).put("job", j.toJson());
    }

    /**
     * A refusal in the pages' shape (PAGES-SHAPE.md): its sentence as "error", and the answer's status, which
     * PhpConfigApi takes out before sending it.
     */
    static JSONObject refused(int status, String text) {
        return new JSONObject().put("success", false).put("status", status).put("error", text);
    }

    /** A long output shortened for the page (JailJobLog). */
    static String shortened(String text, Path file) { return org.daemoxcp.web.system.JailJobLog.shortened(text, file); }

    /** The job's file in root's folder (JailJobLog). */
    static Path logFile(String id) { return org.daemoxcp.web.system.JailJobLog.file(id); }

    static void toDisk(Path file, String line) { org.daemoxcp.web.system.JailJobLog.toDisk(file, line); }
}
