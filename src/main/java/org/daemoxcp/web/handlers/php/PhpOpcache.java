package org.daemoxcp.web.handlers.php;

import java.util.logging.Level;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.PhpTarget;
import org.json.JSONObject;

/**
 * OPcache of the PHP the page shows (PHP-JAILS.md stage 4): whether it is on, its settings, and its reset. Its
 * statistics are not read: the cache lives in PHP-FPM's processes, and a php command run by the panel has a cache of its
 * own, born and gone with it. Until 18/12/2026 the page showed that one's (0 scripts cached, 0 hits, started that very
 * second, measured on the VM) as if they were PHP-FPM's (DaemoxCP Mail's pull request 354: no counts nobody makes).
 *
 * <p>Split out of {@link PhpConfigApi} (CLASS-SPLIT.md, stage 3).
 */
final class PhpOpcache {

    private PhpOpcache() {}

    static JSONObject getOpcacheStatus(PhpTarget t) {
        JSONObject opcache = new JSONObject();
        try {
            // Create PHP code to get OPcache status (no <?php tags for -r mode)
            // Use -d opcache.enable_cli=1 to enable OPcache for CLI mode
            String phpScript =
                "if (function_exists('opcache_get_status')) { " +
                "  if (opcache_get_status(false)) { " +
                "    echo json_encode(['enabled' => true, 'config' => opcache_get_configuration()['directives']]); " +
                "  } else { echo json_encode(['enabled' => false, 'reason' => 'OPcache not active']); } " +
                "} else { echo json_encode(['enabled' => false, 'reason' => 'OPcache extension not loaded']); }";

            // As nobody (PhpCli): php loads what php.ini names before it runs the script.
            String result = PhpCli.run(t, java.time.Duration.ofSeconds(20), "-d", "opcache.enable_cli=1", "-d", "opcache.restrict_api=", "-r", phpScript)
                    .output().replace("\n", "").trim();
            if (!result.isEmpty() && result.startsWith("{")) {
                JSONObject o = new JSONObject(result);
                if (o.optBoolean("enabled")) return new JSONObject().put("enabled", true).put("config", settings(o.optJSONObject("config")));
                // PHP writes the reason in English: here it is in the language of whoever asks.
                String reason = o.optString("reason", "");
                if ("OPcache not active".equals(reason)) o.put("reason", I18n.tr("server.php.opcache.notActive"));
                else if ("OPcache extension not loaded".equals(reason)) o.put("reason", I18n.tr("server.php.opcache.notLoaded"));
                return o;
            }
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.WARNING, "Error getting OPcache status", e);
        }
        opcache.put("enabled", false);
        opcache.put("reason", I18n.tr("server.php.opcache.unavailable"));
        return opcache;
    }

    /**
     * The settings the page shows, out of opcache_get_configuration()'s directives: each a number, a yes or no or a
     * short word, or left out (the page shows -). A jail's php is the jail's root's (security review 01/12/2026, F60).
     */
    static JSONObject settings(JSONObject directives) {
        JSONObject c = new JSONObject();
        if (directives == null) return c;
        long memory = whole(directives.opt("opcache.memory_consumption")), interned = whole(directives.opt("opcache.interned_strings_buffer"));
        long files = whole(directives.opt("opcache.max_accelerated_files")), revalidate = whole(directives.opt("opcache.revalidate_freq"));
        long jitBuffer = whole(directives.opt("opcache.jit_buffer_size"));
        if (memory >= 0) c.put("memoryMb", memory / 1048576);
        if (interned >= 0) c.put("internedStringsMb", interned);
        if (files >= 0) c.put("maxFiles", files);
        if (directives.opt("opcache.validate_timestamps") instanceof Boolean b) c.put("validateTimestamps", b);
        if (revalidate >= 0) c.put("revalidateSeconds", revalidate);
        if (directives.opt("opcache.jit") instanceof String jit && jit.matches("[A-Za-z0-9]{1,16}")) c.put("jit", jit);
        if (jitBuffer >= 0) c.put("jitBufferMb", jitBuffer / 1048576);
        return c;
    }

    /** A whole number of 0 or more as PHP gave it, -1 for anything else. */
    static long whole(Object v) {
        return v instanceof Integer || v instanceof Long ? Math.max(-1, ((Number) v).longValue()) : -1;
    }

    /**
     * Empties PHP-FPM's OPcache: a graceful reload of PHP-FPM (service php_fpm reload), the requests running finish and
     * the new workers start with an empty cache. Until 28/11/2026 this ran {@code php -r 'opcache_reset()'} as root:
     * that empties the cache of that one php command, which has none, and loaded php.ini's extensions as root.
     */
    static boolean resetOpcache(PhpTarget t) {
        return PhpFpm.reloadPhpFpm(t);
    }
}
