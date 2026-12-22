package org.daemoxcp.web.handlers.php;

import java.util.logging.Level;
import org.daemoxcp.web.system.PhpTarget;
import org.json.JSONArray;

/**
 * PHP's error log, of the PHP the page shows (PHP-JAILS.md stage 4: in a jail, its own /var/log, read without
 * following a link): its last lines, and emptied.
 *
 * <p>Split out of {@link PhpConfigApi} (CLASS-SPLIT.md, stage 3).
 */
final class PhpErrorLog {

    private PhpErrorLog() {}

    static final String PHP_ERROR_LOG_PATH = "/var/log/php_errors.log";
    static final int ERROR_LOG_MAX_LINES = 500;

    static JSONArray readErrorLog(PhpTarget t, int lines) {
        JSONArray logLines = new JSONArray();
        try {
            if (!t.isFile(PHP_ERROR_LOG_PATH)) return logLines;
            String[] all = t.read(PHP_ERROR_LOG_PATH).split("\n", -1);
            int end = all.length > 0 && all[all.length - 1].isEmpty() ? all.length - 1 : all.length;
            for (int i = Math.max(0, end - lines); i < end; i++) logLines.put(all[i]);
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.WARNING, "Error reading error log of " + t.describe(), e);
        }
        return logLines;
    }

    static boolean clearErrorLog(PhpTarget t) {
        try {
            t.empty(PHP_ERROR_LOG_PATH);
            return true;
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.SEVERE, "Error clearing error log of " + t.describe(), e);
            return false;
        }
    }
}
