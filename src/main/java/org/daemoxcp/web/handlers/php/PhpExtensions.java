package org.daemoxcp.web.handlers.php;

import java.io.BufferedReader;
import java.util.Map;
import java.util.logging.Level;
import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.PhpTarget;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * PHP's extensions, of the PHP the page shows (PHP-JAILS.md stage 4): those loaded, those the panel installs with pkg
 * (in a jail {@code pkg -j}), the installation and its jobs.
 *
 * <p>Split out of {@link PhpConfigApi} (CLASS-SPLIT.md, stage 3).
 */
final class PhpExtensions {

    private PhpExtensions() {}

    /**
     * The extension installation jobs, followed by the page.
     * They live in memory: if the panel restarts the job is lost from sight, but pkg
     * has finished it anyway and the real state is read again from the extension list.
     */
    static final Map<String, KafkaJob> extJobs = new java.util.concurrent.ConcurrentHashMap<>();
    static { org.daemoxcp.web.system.RunningWork.watch(() -> KafkaJob.firstRunning(extJobs.values())); }

    // ===================== PHP extension manager (install/check) =====================
    // CURATED list (whitelist): { pkg suffix, module for `php -m` in lowercase, category }.
    // The whitelist prevents arbitrary input from reaching `pkg install`.
    static final String[][] MANAGED_EXTS = {
        {"ctype","ctype","essential"}, {"mbstring","mbstring","essential"},
        {"openssl","openssl","essential"}, {"mysqli","mysqli","essential"},
        {"curl","curl","essential"}, {"gd","gd","essential"},
        {"dom","dom","essential"}, {"xml","xml","essential"},
        {"simplexml","simplexml","essential"}, {"fileinfo","fileinfo","essential"},
        {"iconv","iconv","essential"}, {"session","session","essential"},
        {"filter","filter","essential"}, {"tokenizer","tokenizer","essential"},
        {"phar","phar","essential"}, {"opcache","zend opcache","recommended"},
        {"zlib","zlib","recommended"}, {"rdkafka","rdkafka","kafka"},
        {"pcntl","pcntl","daemon"}, {"posix","posix","daemon"},
        {"pdo","pdo","optional"}, {"pdo_mysql","pdo_mysql","optional"}
    };

    static JSONArray getPhpExtensions(PhpTarget t) {
        JSONArray extensions = new JSONArray();
        try {
            // As nobody (PhpCli): php loads what php.ini names before it answers.
            BufferedReader reader = new BufferedReader(new java.io.StringReader(PhpCli.run(t, java.time.Duration.ofSeconds(20), "-m").output()));
            String line;
            boolean inModules = false;
            while ((line = reader.readLine()) != null) {
                if (line.contains("[PHP Modules]")) { inModules = true; continue; }
                if (line.contains("[Zend Modules]")) break;
                if (inModules && !line.trim().isEmpty()) {
                    extensions.put(line.trim());
                }
            }
        } catch (Exception e) { PhpConfigApi.LOGGER.log(Level.WARNING, "Error getting PHP extensions", e); }
        return extensions;
    }

    /** The pkg prefix of that PHP ("php84"): its version's. */
    static String getPhpPkgPrefix(PhpTarget t) {
        String p = t.pkgPrefix();
        return p == null ? "" : p;
    }

    /** true if the pkg package is installed for that PHP (pkg info -e; in a jail pkg -j). */
    private static boolean pkgInstalled(PhpTarget t, String pkgName) {
        return t.pkg(java.time.Duration.ofSeconds(10), "info", "-e", pkgName).success();
    }

    /** Status of every managed extension: loaded (php -m), installedVersion (pkg), category. */
    static JSONArray getManagedExtensions(PhpTarget t, String prefix, java.util.Set<String> loadedLower) {
        JSONArray arr = new JSONArray();
        for (String[] e : MANAGED_EXTS) {
            String ext = e[0], module = e[1];
            boolean loaded = loadedLower.contains(module) || loadedLower.contains(ext);
            boolean installed = loaded || (!prefix.isEmpty() && pkgInstalled(t, prefix + "-" + ext));
            arr.put(new JSONObject()
                    .put("ext", ext)
                    .put("pkg", prefix.isEmpty() ? "" : (prefix + "-" + ext))
                    .put("category", e[2])
                    .put("installed", installed)
                    .put("loaded", loaded));
        }
        return arr;
    }

    /** Installs an extension (whitelist only) via `pkg install -y phpNN-<ext>` for that PHP, then checks. */
    static JSONObject installPhpExtension(PhpTarget t, String ext) {
        JSONObject r = new JSONObject();
        boolean allowed = false;
        for (String[] e : MANAGED_EXTS) if (e[0].equals(ext)) { allowed = true; break; }
        if (!allowed) return r.put("success", false).put("message", I18n.tr("server.php.ext.notAllowed", Map.of("ext", ext)));
        String prefix = getPhpPkgPrefix(t);
        if (prefix.isEmpty()) return r.put("success", false).put("message", I18n.tr("server.php.ext.noPrefix"));
        String pkgName = prefix + "-" + ext;
        StringBuilder log = new StringBuilder();
        try {
            org.daemoxcp.web.util.Shell.Result[] did = new org.daemoxcp.web.util.Shell.Result[1];
            Runnable install = () -> did[0] = t.pkg(java.time.Duration.ofSeconds(300), "install", "-y", pkgName);
            // On the server the protected packages it uses (sqlite3) are unlocked meanwhile (PackageOrder; the caller holds
            // the package turn). A jail has no protected packages. Its own PHP is pkg's to decide.
            if (t.host()) {
                String why = org.daemoxcp.web.system.PackageOrder.installing(java.util.List.of(pkgName),
                        n -> n.equals(prefix) || n.startsWith(prefix + "-"), null, l -> log.append(l).append('\n'), install);
                if (why != null) return r.put("success", false).put("pkg", pkgName).put("message", why).put("log", log.toString());
            } else install.run();
            org.daemoxcp.web.util.Shell.Result p = did[0];
            log.append(p.output());
            boolean ok = p.success();
            java.util.Set<String> loadedLower = new java.util.HashSet<>();
            JSONArray loaded = getPhpExtensions(t);
            for (int i = 0; i < loaded.length(); i++) loadedLower.add(loaded.getString(i).toLowerCase());
            boolean loadedNow = loadedLower.contains(ext) || (ext.equals("opcache") && loadedLower.contains("zend opcache"));
            // Installed but not loaded = the package did not register the ini in the scan dir.
            // We create it ourselves (only if it is missing, so we do not cause a double load).
            if (ok && !loadedNow) {
                ensureExtensionIni(t, ext);
                loadedLower.clear();
                JSONArray loaded2 = getPhpExtensions(t);
                for (int i = 0; i < loaded2.length(); i++) loadedLower.add(loaded2.getString(i).toLowerCase());
                loadedNow = loadedLower.contains(ext) || (ext.equals("opcache") && loadedLower.contains("zend opcache"));
            }
            r.put("success", ok);
            r.put("pkg", pkgName);
            r.put("installed", ok || pkgInstalled(t, pkgName));
            r.put("loaded", loadedNow);
            r.put("log", log.toString());
            r.put("message", I18n.tr(!ok ? "server.php.ext.pkgFailed"
                    : loadedNow ? "server.php.ext.installedLoaded" : "server.php.ext.installedNotLoaded", Map.of("pkg", pkgName)));
        } catch (Exception e) {
            r.put("success", false).put("message", PhpConfigApi.failed("Installing " + pkgName + " for " + t.describe(), e)).put("log", log.toString());
        }
        return r;
    }

    /**
     * Creates the ini that enables the extension in PHP's scan dir, if it is not already loaded.
     *  opcache is a zend_extension; the others extension=<ext>.so. Prefix ext-99- to load it later.
     *  The scan dir is the one that PHP names (php -i as nobody), a folder of /usr/local/etc of its system, and the file
     *  is made only if absent (in a jail never through a link).
     */
    private static void ensureExtensionIni(PhpTarget t, String ext) {
        try {
            String scanDir = "/usr/local/etc/php";
            // php -i as nobody (PhpCli), its "Scan this dir" line read here.
            String line = null;
            for (String l : PhpCli.run(t, java.time.Duration.ofSeconds(20), "-i").output().split("\n"))
                if (l.toLowerCase(java.util.Locale.ROOT).contains("scan this dir")) { line = l; break; }
            if (line != null && line.contains("=>")) {
                String v = line.substring(line.indexOf("=>") + 2).trim();
                // it can be a list separated by ':'; take the first that is a folder of /usr/local/etc of a plain name
                for (String part : v.split(":")) {
                    String cand = part.trim();
                    if (!cand.matches("/usr/local/etc(/[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}){1,4}") || cand.contains("/..")) continue;
                    String parent = cand.substring(0, cand.lastIndexOf('/')), name = cand.substring(cand.lastIndexOf('/') + 1);
                    if (!t.folders(parent, name::equals).isEmpty()) {
                        scanDir = cand;
                        break;
                    }
                }
            }
            String directive = ext.equals("opcache") ? "zend_extension=opcache.so" : ("extension=" + ext + ".so");
            String ini = scanDir + "/ext-99-" + ext + ".ini";
            if (t.createNew(ini, directive + "\n", "rw-r--r--"))
                PhpConfigApi.LOGGER.info("PHP extension ini created for " + t.describe() + ": " + ini + " (" + directive + ")");
        } catch (Exception e) {
            PhpConfigApi.LOGGER.log(Level.WARNING, "ensureExtensionIni error for " + ext, e);
        }
    }
}
