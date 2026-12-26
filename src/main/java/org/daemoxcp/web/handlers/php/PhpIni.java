package org.daemoxcp.web.handlers.php;

import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.PhpTarget;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * php.ini of the PHP the page shows (PHP-JAILS.md stage 4: the server's, or a version's jail's): read, its quick
 * parameters, checked (syntax and the settings that weaken security) and saved. In a jail its file is read and written
 * through PhpTarget, never through a link.
 *
 * <p>Split out of {@link PhpConfigApi} (CLASS-SPLIT.md, stage 3).
 */
final class PhpIni {

    private PhpIni() {}

    static final String PHP_INI_PATH = "/usr/local/etc/php.ini";

    static String readPhpIni(PhpTarget t) {
        try {
            // If php.ini doesn't exist, it is made from PHP's template.
            if (!t.isFile(PHP_INI_PATH)) {
                String made = null;
                for (String template : new String[]{"/usr/local/etc/php.ini-production", "/usr/local/etc/php.ini-development"}) {
                    if (t.isFile(template)) {
                        t.replace(PHP_INI_PATH, t.read(template));
                        made = template;
                        break;
                    }
                }
                if (made == null) {
                    PhpConfigApi.LOGGER.warning("No php.ini template found for " + t.describe());
                    return "; " + I18n.tr("server.php.iniNotFound");
                }
                PhpConfigApi.LOGGER.info("Created php.ini of " + t.describe() + " from " + made);
            }
            return t.read(PHP_INI_PATH);
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.WARNING, "Error reading php.ini", e);
            return "";
        }
    }

    static JSONObject getQuickParams(PhpTarget t) {
        JSONObject params = new JSONObject();
        String content = readPhpIni(t);

        String[] paramNames = {
            "memory_limit", "max_execution_time", "max_input_time",
            "upload_max_filesize", "post_max_size", "max_file_uploads",
            "display_errors", "log_errors", "error_reporting",
            "session.gc_maxlifetime", "session.cookie_httponly", "expose_php",
            // OPcache parameters
            "opcache.enable", "opcache.jit", "opcache.jit_buffer_size",
            "opcache.memory_consumption", "opcache.max_accelerated_files",
            "opcache.validate_timestamps", "opcache.revalidate_freq",
            "opcache.interned_strings_buffer"
        };

        for (String param : paramNames) {
            Pattern pattern = Pattern.compile("^\\s*" + param.replace(".", "\\.") + "\\s*=\\s*(.*)$", Pattern.MULTILINE);
            Matcher matcher = pattern.matcher(content);
            if (matcher.find()) {
                params.put(param, matcher.group(1).trim());
            }
        }
        return params;
    }

    static boolean validatePhpIniSyntax(String content) {
        // Basic validation - check for common syntax errors
        try {
            String[] lines = content.split("\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                // Skip comments and empty lines
                if (line.isEmpty() || line.startsWith(";") || line.startsWith("#")) continue;
                // Skip section headers
                if (line.startsWith("[") && line.endsWith("]")) continue;
                // Check for valid key=value format
                if (!line.contains("=")) {
                    return false; // Invalid line
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * The only writer of php.ini: null when saved, otherwise what to tell. PHP-FPM's master reads it as root (in a
     * jail, the jail's): the lines that would make it load, run or open something are refused first (PhpConfigGuard,
     * decision 4a), against that PHP's own extensions. A copy of the file before is kept, root's alone; the file is
     * replaced in one step with its permissions.
     */
    static PhpRefusal savePhpIni(PhpTarget t, String content) {
        java.util.List<org.daemoxcp.web.system.PhpConfigGuard.Problem> problems =
                org.daemoxcp.web.system.PhpConfigGuard.ini(content, org.daemoxcp.web.system.PhpConfigGuard.installedExtensions(t));
        if (!problems.isEmpty()) {
            PhpConfigApi.LOGGER.warning("php.ini of " + t.describe() + " not saved: " + problems.size() + " lines PHP-FPM's master would load, run or open");
            return PhpRefusal.refused(org.daemoxcp.web.system.PhpConfigGuard.describe(problems));
        }
        try {
            if (t.isFile(PHP_INI_PATH)) t.copyNew(PHP_INI_PATH, "php.ini.backup." + System.currentTimeMillis(), "rw-------");
            t.replace(PHP_INI_PATH, content);
            return null;
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.SEVERE, "Error saving php.ini", e);
            return PhpRefusal.failed(I18n.tr("server.php.saveFailed"));
        }
    }

    /**
     * The quick parameters into php.ini, through savePhpIni: null when saved, otherwise what to tell. Each value a text
     * (a number or a boolean is refused, never turned into one: rule r4); an empty one leaves the line as it is.
     */
    static PhpRefusal saveQuickParams(PhpTarget t, JSONObject params) {
        try {
            String content = readPhpIni(t);
            StringBuilder toAppend = new StringBuilder();

            for (String key : params.keySet()) {
                if (!(params.opt(key) instanceof String value)) return PhpRefusal.refused(I18n.tr("server.php.paramsFailed"));
                if (value.isEmpty()) continue;
                // A php.ini line: a directive-like name and a value without newlines, or
                // other directives would be added (and the regex below would take the name as a pattern).
                if (!key.matches("[A-Za-z0-9_.]{1,64}") || !value.matches("[\\x20-\\x7E]{1,256}")) return PhpRefusal.refused(I18n.tr("server.php.paramsFailed"));

                String escapedKey = key.replace(".", "\\.");
                Pattern pattern = Pattern.compile("^(\\s*" + escapedKey + "\\s*=\\s*)(.*)$", Pattern.MULTILINE);
                Matcher matcher = pattern.matcher(content);
                if (matcher.find()) {
                    // Parameter exists, update it
                    content = matcher.replaceFirst("$1" + Matcher.quoteReplacement(value));
                } else {
                    // Parameter doesn't exist, add it
                    // Add OPcache params to [opcache] section if it exists, otherwise append at end
                    if (key.startsWith("opcache.")) {
                        Pattern opcacheSection = Pattern.compile("^\\[opcache\\]", Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);
                        Matcher sectionMatcher = opcacheSection.matcher(content);
                        if (sectionMatcher.find()) {
                            // Insert after [opcache] section header
                            int insertPos = sectionMatcher.end();
                            content = content.substring(0, insertPos) + "\n" + key + " = " + value + content.substring(insertPos);
                        } else {
                            // No [opcache] section, create it
                            toAppend.append("\n[opcache]\n").append(key).append(" = ").append(value).append("\n");
                        }
                    } else {
                        toAppend.append(key).append(" = ").append(value).append("\n");
                    }
                }
            }

            if (toAppend.length() > 0) {
                content = content + "\n" + toAppend.toString();
            }

            return savePhpIni(t, content);
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.SEVERE, "Error saving quick params", e);
            return PhpRefusal.failed(I18n.tr("server.php.paramsFailed"));
        }
    }

    static JSONArray performSecurityCheck(PhpTarget t) {
        String content = readPhpIni(t);
        return validateSecuritySettings(content);
    }

    static JSONArray validateSecuritySettings(String content) {
        JSONArray warnings = new JSONArray();

        // Security rules to check
        String[][] securityRules = {
            // {setting, dangerous_value, severity, message}
            {"allow_url_include", "On", "critical", I18n.tr("server.php.sec.allowUrlInclude")},
            {"allow_url_fopen", "On", "warning", I18n.tr("server.php.sec.allowUrlFopen")},
            {"display_errors", "On", "high", I18n.tr("server.php.sec.displayErrors")},
            {"display_startup_errors", "On", "medium", I18n.tr("server.php.sec.displayStartupErrors")},
            {"expose_php", "On", "low", I18n.tr("server.php.sec.exposePhp")},
            {"register_globals", "On", "critical", I18n.tr("server.php.sec.registerGlobals")},
            {"magic_quotes_gpc", "On", "warning", I18n.tr("server.php.sec.magicQuotes")},
            {"session.cookie_httponly", "0", "medium", I18n.tr("server.php.sec.cookieHttponly")},
            {"session.cookie_secure", "0", "medium", I18n.tr("server.php.sec.cookieSecure")},
            {"session.use_strict_mode", "0", "medium", I18n.tr("server.php.sec.strictMode")},
        };

        for (String[] rule : securityRules) {
            String setting = rule[0];
            String dangerousValue = rule[1];
            String severity = rule[2];
            String message = rule[3];

            Pattern pattern = Pattern.compile("^\\s*" + setting.replace(".", "\\.") + "\\s*=\\s*(.*)$", Pattern.MULTILINE);
            Matcher matcher = pattern.matcher(content);

            if (matcher.find()) {
                String currentValue = matcher.group(1).trim();
                if (currentValue.equalsIgnoreCase(dangerousValue) ||
                    (dangerousValue.equals("On") && currentValue.equals("1")) ||
                    (dangerousValue.equals("0") && currentValue.equals("Off"))) {
                    JSONObject warning = new JSONObject();
                    warning.put("setting", setting);
                    warning.put("current_value", currentValue);
                    warning.put("severity", severity);
                    warning.put("message", message);
                    warnings.put(warning);
                }
            }
        }

        // open_basedir not set: only a line in use counts, never a commented one beside it (until 27/12/2026 PHP's own
        // ";open_basedir =" left in the file gave the notice even with the setting there).
        if (!Pattern.compile("^[ \\t]*open_basedir[ \\t]*=[ \\t]*\"?[^\\s\";]", Pattern.MULTILINE).matcher(content).find()) {
            JSONObject warning = new JSONObject();
            warning.put("setting", "open_basedir");
            warning.put("current_value", I18n.tr("server.php.notSet"));
            warning.put("severity", "info");
            warning.put("message", I18n.tr("server.php.sec.openBasedir"));
            warnings.put(warning);
        }

        // Check if disable_functions is not set
        Pattern dfPattern = Pattern.compile("^\\s*disable_functions\\s*=\\s*(.*)$", Pattern.MULTILINE);
        Matcher dfMatcher = dfPattern.matcher(content);
        if (!dfMatcher.find() || dfMatcher.group(1).trim().isEmpty()) {
            JSONObject warning = new JSONObject();
            warning.put("setting", "disable_functions");
            warning.put("current_value", I18n.tr("server.php.notSet"));
            warning.put("severity", "info");
            warning.put("message", I18n.tr("server.php.sec.disableFunctions"));
            warnings.put(warning);
        }

        return warnings;
    }
}
