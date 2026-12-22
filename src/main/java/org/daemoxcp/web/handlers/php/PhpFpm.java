package org.daemoxcp.web.handlers.php;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.PhpTarget;
import org.json.JSONObject;

/**
 * PHP-FPM of the PHP the page shows (PHP-JAILS.md stage 4: the server's, or a version's jail's): the version, whether
 * it runs and its state, restart and reload; and the server's shared pool (www.conf) read and saved. A jail has no www
 * pool: only its sites' pools, which the panel writes (SitePhp).
 *
 * <p>Split out of {@link PhpConfigApi} (CLASS-SPLIT.md, stage 3).
 */
final class PhpFpm {

    private PhpFpm() {}

    static final String PHP_FPM_POOL_PATH = "/usr/local/etc/php-fpm.d/www.conf";
    /** PHP-FPM's pid file (the port's: rc.d php_fpm, pid = run/php-fpm.pid), in its PHP's system. */
    static final String PID_FILE = "/var/run/php-fpm.pid";

    static String getPhpVersion(PhpTarget t) {
        try {
            // As nobody (PhpCli): php loads what php.ini names before it answers.
            // The line "PHP 8.4.28 (cli) ...", not the first one: a startup warning (an extension that does not load)
            // comes before it.
            String line = null;
            for (String l : PhpCli.run(t, java.time.Duration.ofSeconds(20), "-v").output().split("\n"))
                if (l.matches("PHP [0-9]+\\.[0-9]+\\.[0-9]+.*")) { line = l; break; }
            if (line != null) {
                String[] parts = line.split(" ");
                if (parts.length >= 2) return parts[1];
            }
        } catch (Exception e) { PhpConfigApi.LOGGER.log(Level.WARNING, "Error getting PHP version", e); }
        return "Unknown";
    }

    static boolean checkPhpFpmRunning(PhpTarget t) {
        return t.fpm(java.time.Duration.ofSeconds(15), "status").success();
    }

    /**
     * PHP-FPM restarted, and running again before this returns: the master writes its pid file a moment after the
     * restart's command ends, and a reload in that moment fails (seen once in a round on 29/11/2026: "I could not reload
     * PHP-FPM" a few seconds after two restarts). Ten seconds at most for it to answer.
     */
    static boolean restartPhpFpm(PhpTarget t) {
        org.daemoxcp.web.util.Shell.Result r = t.fpm(java.time.Duration.ofSeconds(120), "restart");
        if (!r.success()) {
            PhpConfigApi.LOGGER.warning("PHP-FPM of " + t.describe() + " not restarted: " + lastLine(r.outputTrim()));
            return false;
        }
        return runningWithin(t, 10);
    }

    /** The pid the file names, or "" (in a jail read without following a link). */
    static String pidInFile(PhpTarget t) {
        try {
            return t.isFile(PID_FILE) ? t.read(PID_FILE).trim() : "";
        } catch (java.io.IOException e) {
            return "";
        }
    }

    /** True once the pid file names another pid than {@code before} and PHP-FPM runs, within the seconds given. */
    static boolean newMasterWithin(PhpTarget t, String before, int seconds) {
        for (int i = 0; i <= seconds * 20; i++) {
            String now = pidInFile(t);
            if (!now.isEmpty() && !now.equals(before) && checkPhpFpmRunning(t)) return true;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** True once {@code service php_fpm status} says it runs, within the seconds given. */
    static boolean runningWithin(PhpTarget t, int seconds) {
        for (int i = 0; i <= seconds * 2; i++) {
            if (checkPhpFpmRunning(t)) return true;
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** The last line of a command's output, for the log. */
    private static String lastLine(String output) {
        if (output == null || output.isBlank()) return "(no output)";
        String[] l = output.strip().split("\n");
        String last = l[l.length - 1];
        return last.length() > 300 ? last.substring(0, 300) : last;
    }

    // ============== The server's shared pool, the state, the reload ==============

    /** The server's shared pool (www.conf), or null for a jail: its PHP has only its sites' pools. */
    static String readWwwConf(PhpTarget t) {
        if (!t.host()) return null;
        try {
            Path wwwConfPath = Paths.get(PHP_FPM_POOL_PATH);
            // Check multiple possible locations for www.conf
            if (!Files.exists(wwwConfPath)) {
                // Try alternative locations
                String[] alternatives = {
                    "/usr/local/etc/php-fpm.d/www.conf.default",
                    "/usr/local/etc/php-fpm.conf",
                    "/usr/local/etc/php82-fpm.d/www.conf",
                    "/usr/local/etc/php83-fpm.d/www.conf",
                    "/usr/local/etc/php84-fpm.d/www.conf"
                };
                for (String alt : alternatives) {
                    Path altPath = Paths.get(alt);
                    if (Files.exists(altPath)) {
                        // If it's a .default file, copy it to create www.conf
                        if (alt.endsWith(".default")) {
                            Files.copy(altPath, wwwConfPath);
                            PhpConfigApi.LOGGER.info("Created www.conf from " + alt);
                        } else {
                            // Found at different location, read from there
                            return new String(Files.readAllBytes(altPath), StandardCharsets.UTF_8);
                        }
                        break;
                    }
                }
            }
            if (Files.exists(wwwConfPath)) {
                return new String(Files.readAllBytes(wwwConfPath), StandardCharsets.UTF_8);
            }
            return "; " + I18n.tr("server.php.wwwNotFound");
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.WARNING, "Error reading www.conf", e);
            return "";
        }
    }

    /**
     * The only writer of the server's shared pool: null when saved, otherwise what to tell (PhpConfigGuard, decision 4a).
     * A jail has none: refused.
     */
    static PhpRefusal saveWwwConf(PhpTarget t, String content) {
        if (!t.host()) return PhpRefusal.conflict(I18n.tr("server.php.noWwwInJail"));
        java.util.List<org.daemoxcp.web.system.PhpConfigGuard.Problem> problems = org.daemoxcp.web.system.PhpConfigGuard.pool(content);
        if (!problems.isEmpty()) {
            PhpConfigApi.LOGGER.warning("www.conf not saved: " + problems.size() + " lines PHP-FPM's master would read, open or run as");
            return PhpRefusal.refused(org.daemoxcp.web.system.PhpConfigGuard.describe(problems));
        }
        try {
            if (t.isFile(PHP_FPM_POOL_PATH)) t.copyNew(PHP_FPM_POOL_PATH, "www.conf.backup." + System.currentTimeMillis(), "rw-------");
            t.replace(PHP_FPM_POOL_PATH, content);
            return null;
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.SEVERE, "Error saving www.conf", e);
            return PhpRefusal.failed(I18n.tr("server.php.poolFailed"));
        }
    }

    /**
     * Its PHP-FPM's processes and their memory, from ps by the jail's id (the server's own: jail 0), and how its pools
     * are made: the server's from www.conf, a jail's one per site. Until 01/12/2026 this counted every php-fpm of the
     * server, the jails' too, and summed the memory of every process ({@code ps -C} is not "by name" on FreeBSD).
     */
    static JSONObject getFpmDetailedStatus(PhpTarget t) {
        JSONObject status = new JSONObject();
        try {
            // Numbers, left out when ps could not be asked: the page shows "-", never 0 (MAIL-PARITY.md stage 6).
            long[] p = t.fpmProcesses();
            if (p != null) {
                status.put("process_count", p[0]);
                status.put("memory_mb", Math.round(p[1] / 102.4) / 10.0);
            }
            status.put("running", checkPhpFpmRunning(t));
            if (t.host()) {
                String wwwConf = readWwwConf(t);
                Matcher pmMatcher = Pattern.compile("^\\s*pm\\s*=\\s*(\\w+)", Pattern.MULTILINE).matcher(wwwConf);
                status.put("pm_mode", pmMatcher.find() ? pmMatcher.group(1) : "unknown");
                Matcher maxMatcher = Pattern.compile("^\\s*pm\\.max_children\\s*=\\s*(\\d+)", Pattern.MULTILINE).matcher(wwwConf);
                status.put("max_children", maxMatcher.find() ? maxMatcher.group(1) : "unknown");
            } else {
                Integer pools = t.sitePools();
                status.put("site_pools", pools == null ? JSONObject.NULL : pools);
            }
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.WARNING, "Error getting FPM detailed status", e);
        }
        return status;
    }

    /**
     * A graceful reload, done once PHP-FPM runs again. Measured on the VM (30/11/2026): the reload makes the master run
     * itself again with a new pid, and its pid file names the new one a moment later; until then "service php_fpm
     * status" says it is not running, and a reload asked in that moment fails. So this returns once the pid file names a
     * running master again. One that fails says why in the log (until 30/11/2026 its output was thrown away), and is
     * tried once more when PHP-FPM is running again: a restart a moment before leaves no pid file for a short while.
     */
    static boolean reloadPhpFpm(PhpTarget t) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            String before = pidInFile(t);
            org.daemoxcp.web.util.Shell.Result r = t.fpm(java.time.Duration.ofSeconds(60), "reload");
            if (r.success()) return newMasterWithin(t, before, 3) || runningWithin(t, 10);
            PhpConfigApi.LOGGER.warning("PHP-FPM of " + t.describe() + " not reloaded (attempt " + attempt + "): " + lastLine(r.outputTrim()));
            if (attempt == 1 && !runningWithin(t, 10)) return false;
        }
        return false;
    }
}
