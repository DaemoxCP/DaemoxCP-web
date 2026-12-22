package org.daemoxcp.web.handlers.php;

import java.util.logging.Level;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.JailFiles;
import org.daemoxcp.web.system.PhpTarget;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The copies kept of php.ini and www.conf before each save, of the PHP the page shows (PHP-JAILS.md stage 4: a jail's
 * php.ini copies next to its php.ini; www.conf is the server's only): listed and restored.
 *
 * <p>Split out of {@link PhpConfigApi} (CLASS-SPLIT.md, stage 3).
 */
final class PhpBackups {

    private PhpBackups() {}

    /** A copy's name: the file's, ".backup.", the time in milliseconds. */
    static final java.util.regex.Pattern INI_COPY = java.util.regex.Pattern.compile("php\\.ini\\.backup\\.[0-9]{1,20}");
    static final java.util.regex.Pattern POOL_COPY = java.util.regex.Pattern.compile("www\\.conf\\.backup\\.[0-9]{1,20}");

    static JSONArray listBackups(PhpTarget t) {
        JSONArray backups = new JSONArray();
        try {
            add(backups, t, PhpIni.PHP_INI_PATH, INI_COPY, "ini");
            if (t.host()) add(backups, t, PhpFpm.PHP_FPM_POOL_PATH, POOL_COPY, "www_conf");
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.WARNING, "Error listing backups of " + t.describe(), e);
        }
        return backups;
    }

    private static void add(JSONArray out, PhpTarget t, String file, java.util.regex.Pattern copies, String type) throws java.io.IOException {
        String dir = file.substring(0, file.lastIndexOf('/'));
        for (JailFiles.Entry e : t.files(dir, n -> copies.matcher(n).matches())) {
            out.put(new JSONObject().put("file", e.name()).put("path", dir + "/" + e.name()).put("type", type)
                    .put("size", e.size()).put("modified", e.modified()));
        }
    }

    /** A backup of php.ini or of the pool put back: null when done, otherwise what to tell (the backup is checked as a save is). */
    static PhpRefusal restoreBackup(PhpTarget t, String backupFile, String fileType) {
        try {
            String target;
            if ("ini".equals(fileType) && INI_COPY.matcher(backupFile).matches()) {
                target = PhpIni.PHP_INI_PATH;
            } else if ("www_conf".equals(fileType) && t.host() && POOL_COPY.matcher(backupFile).matches()) {
                target = PhpFpm.PHP_FPM_POOL_PATH;
            } else {
                PhpConfigApi.LOGGER.log(Level.WARNING, "Not a copy of the panel's: " + backupFile + " (" + fileType + ") for " + t.describe());
                return PhpRefusal.missing(I18n.tr("server.php.restoreFailed"));
            }
            String copy = target.substring(0, target.lastIndexOf('/') + 1) + backupFile;
            if (!t.isFile(copy)) {
                PhpConfigApi.LOGGER.log(Level.WARNING, "Backup file does not exist: " + copy + " in " + t.describe());
                return PhpRefusal.missing(I18n.tr("server.php.restoreFailed"));
            }

            // The backup goes through the same check as a save: an old text is no safer than a new one. Before the
            // copy of the current file, so that a refusal leaves nothing behind.
            String text = t.read(copy);
            java.util.List<org.daemoxcp.web.system.PhpConfigGuard.Problem> problems = "ini".equals(fileType)
                    ? org.daemoxcp.web.system.PhpConfigGuard.ini(text, org.daemoxcp.web.system.PhpConfigGuard.installedExtensions(t))
                    : org.daemoxcp.web.system.PhpConfigGuard.pool(text);
            if (!problems.isEmpty()) {
                PhpConfigApi.LOGGER.warning("Backup " + backupFile + " not restored: " + problems.size() + " lines PHP-FPM's master would load, open or run as");
                return PhpRefusal.refused(org.daemoxcp.web.system.PhpConfigGuard.describe(problems));
            }

            // A copy of the current file first, then the backup over it in one step.
            String name = target.substring(target.lastIndexOf('/') + 1);
            if (t.isFile(target)) t.copyNew(target, name + ".pre_restore." + System.currentTimeMillis(), "rw-------");
            t.replace(target, text);
            return null;

        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.SEVERE, "Error restoring backup: " + backupFile, e);
            return PhpRefusal.failed(I18n.tr("server.php.restoreFailed"));
        }
    }
}
