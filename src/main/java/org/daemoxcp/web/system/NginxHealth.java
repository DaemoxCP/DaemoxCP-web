package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * nginx's health, root's side (SITES-OUT-OF-ROOT.md stage 6c): the diagnosis (nginx's main file, nginx -t, the service,
 * the ports, the sites' folder, mime.types) and its repair, asked by the work part's /api/nginx_health with the
 * request's token (SiteOps "nginx_state", "nginx_repair"). Until 05/12/2026 both ran in the page's handler, as root.
 *
 * <p>The repair of the file is NginxRepair's: one step, the file of before kept beside it, put back when nginx refuses
 * the result.
 */
public final class NginxHealth {

    private NginxHealth() {}

    private static final String NGINX_CONF      = NginxRepair.NGINX_CONF;
    private static final String MIME_TYPES_PATH = "/usr/local/etc/nginx/mime.types";

    // ── DIAGNOSIS ───────────────────────────────────────────
    /** The diagnosis, the texts in the current language (the request's: WorkOps runs an operation in it). */
    public static JSONObject diagnose() {
        JSONObject r = new JSONObject();
        JSONArray issues = new JSONArray();
        JSONArray checks = new JSONArray();

        // 1. Does nginx.conf exist (a regular file, or a link to one)?
        boolean confExists = NginxRepair.present();
        checks.put(check(I18n.tr("server.health.confExists"), confExists));
        if (!confExists) issues.put(I18n.tr("server.health.confMissing", java.util.Map.of("path", NGINX_CONF)));

        // 2. Is nginx.conf not empty?
        String confContent = confExists ? NginxRepair.text() : null;
        if (confContent == null) confContent = "";
        boolean confNotEmpty = !confContent.trim().isEmpty();
        checks.put(check(I18n.tr("server.health.confNotEmpty"), confNotEmpty));
        if (!confNotEmpty) issues.put(I18n.tr("server.health.confEmpty"));

        // 3. Is the vhosts include present with the CORRECT path inside http {}?
        boolean hasInclude = NginxRepair.includedInHttp(confContent);
        checks.put(check(I18n.tr("server.health.includePresent"), hasInclude));
        if (confNotEmpty && !hasInclude) {
            // Checks whether there is an include but with a wrong path
            if (confContent.contains("include") && confContent.contains("/vhosts/") &&
                !confContent.contains(VirtualHost.VHOSTS + "/")) {
                issues.put(I18n.tr("server.health.includeWrongPath"));
            } else {
                issues.put(I18n.tr("server.health.includeMissing"));
            }
        }

        // 4. Does nginx -t pass?
        String nginxTError = NginxControl.test.get();
        boolean configOk = nginxTError == null;
        checks.put(check(I18n.tr("server.health.testOk"), configOk));
        if (!configOk) issues.put(I18n.tr("server.health.testFails", java.util.Map.of("error", nginxTError != null ? nginxTError : I18n.tr("common.unknownError"))));

        // 5. Is nginx running?
        boolean running = isNginxRunning();
        checks.put(check(I18n.tr("server.health.running"), running));
        if (!running) issues.put(I18n.tr("server.health.notRunning"));

        // 6. Port 80 listening? (informational only — many setups are HTTPS-only)
        boolean port80 = isPortListening(80);
        JSONObject port80Check = new JSONObject()
            .put("check", I18n.tr("server.health.port80"))
            .put("ok", true)  // never an error
            .put("status", port80 ? "OK" : I18n.tr("server.health.port80Off"))
            .put("info_only", true);
        checks.put(port80Check);
        // Not added to issues — port 80 being off is not an error

        // 7. Is port 443 listening?
        boolean port443 = isPortListening(443);
        checks.put(check(I18n.tr("server.health.port443"), port443));
        if (!port443) issues.put(I18n.tr("server.health.port443Off"));

        // 8. Does the vhosts directory exist?
        boolean vhostsDir = java.nio.file.Files.isDirectory(VirtualHost.vhostsFolder(), java.nio.file.LinkOption.NOFOLLOW_LINKS);
        checks.put(check(I18n.tr("server.health.vhostsDir"), vhostsDir));
        // The folder it looked at, said (VirtualHost.vhostsFolder, which the tests move: until 05/12/2026 a fixed path).
        if (!vhostsDir) issues.put(I18n.tr("server.vhost.check.noDir"));

        // 9. Does mime.types exist?
        boolean mimeOk = java.nio.file.Files.isRegularFile(java.nio.file.Path.of(MIME_TYPES_PATH), java.nio.file.LinkOption.NOFOLLOW_LINKS);
        checks.put(check(I18n.tr("server.health.mimeExists"), mimeOk));
        if (!mimeOk) issues.put(I18n.tr("server.health.mimeMissing", java.util.Map.of("path", MIME_TYPES_PATH)));

        // Made: "success" says the diagnosis was made, "healthy" what it found (until 06/12/2026 one field said both, and
        // a page could not tell a refusal from a problem of nginx's).
        r.put("success", true);
        r.put("healthy", issues.length() == 0);
        r.put("checks", checks);
        r.put("issues", issues);
        r.put("issues_count", issues.length());
        r.put("can_autofix", issues.length() > 0);
        return r;
    }

    // ── AUTOFIX ─────────────────────────────────────────────
    /**
     * The repair: nginx's main file from the panel's own (NginxRepair), nginx started on a file it takes, the diagnosis
     * after, the audit line with the request's administrator and address. {"repaired", "fixed", "failed", "diagnosis_after"}:
     * "repaired" when nothing failed and the diagnosis after finds nothing (the page's answer is a failure otherwise).
     */
    public static JSONObject repair(String admin, String clientIp) {
        NginxRepair.Result file = NginxRepair.fixFile();
        java.util.List<String> fixed = new java.util.ArrayList<>(file.fixed()), failed = new java.util.ArrayList<>(file.failed());
        // nginx restarted only on a file it takes: what is there now (repaired, or put back as it was) tested once more.
        if (NginxControl.test.get() == null) NginxRepair.restart.accept(fixed, failed);
        else failed.add(I18n.tr("server.health.fix.stillFails"));

        // New diagnosis after the fix
        JSONObject afterDiag = diagnose();
        boolean success = failed.isEmpty() && afterDiag.optBoolean("healthy");
        org.daemoxcp.web.security.AuthStore.audit(admin, "NGINX_REPAIRED", "changed=" + file.changed() + " put_back=" + file.putBack()
                + " fixed=" + fixed.size() + " failed=" + failed.size() + " issues_after=" + afterDiag.optInt("issues_count", -1)
                + " success=" + success, clientIp);

        JSONObject r = new JSONObject();
        r.put("repaired", success);
        r.put("fixed", new JSONArray(fixed));
        r.put("failed", new JSONArray(failed));
        r.put("diagnosis_after", afterDiag);
        return r;
    }

    // ── HELPERS ─────────────────────────────────────────────

    private static JSONObject check(String label, boolean ok) {
        return new JSONObject().put("check", label).put("ok", ok).put("status", ok ? "OK" : I18n.tr("server.w.errorUpper"));
    }

    private static boolean isNginxRunning() {
        // By its full path, never found through PATH.
        return org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(10), "/bin/pgrep", "-U", "0", "-j", "none", "-x", "nginx").success();
    }

    private static boolean isPortListening(int port) {
        return !Listening.families(port).isEmpty();
    }
}
