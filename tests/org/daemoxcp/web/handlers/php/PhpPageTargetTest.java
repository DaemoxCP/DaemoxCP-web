package org.daemoxcp.web.handlers.php;

import org.daemoxcp.web.system.PhpTarget;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The PHP page on a version's jail (PHP-JAILS.md stage 4), against a fake jail and fake commands: php.ini read (made
 * from PHP's template when missing), saved with a copy root's alone, checked against the jail's own extensions (not
 * the server's); its quick settings; its copies listed and restored, a name not of a copy refused; its error log read
 * and emptied; no www pool in a jail; PHP-FPM restarted and reloaded inside the jail (its pid file the jail's); an
 * extension installed with pkg -j and its ini made in the jail's scan folder (a folder outside /usr/local/etc not
 * taken); one not on the list refused; a jail whose php.ini is a link to a server file never read nor written through
 * it. In the sources: every action that acts on a PHP takes the chosen one, and every change is in the audit log.
 *
 * Runs anywhere: the commands are fakes, the jail a temporary folder.
 */
public class PhpPageTargetTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> asked = new ArrayList<>();
    static Path jail;
    static boolean gdLoaded = false;
    static String scanDir = "/usr/local/etc/php";
    static int pid = 100;

    static Shell.Result ok(String out) { return new Shell.Result(0, out, false, List.of()); }

    static Shell.Result answer(Duration t, String... cmd) {
        String c = String.join(" ", cmd);
        asked.add(c);
        try {
            if (c.equals("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm status")) return ok("php_fpm is running as pid " + pid);
            if (c.equals("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm restart") || c.equals("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm reload")) {
                Files.writeString(jail.resolve("var/run/php-fpm.pid"), (++pid) + "\n");
                return ok("");
            }
            if (c.startsWith("/usr/sbin/pkg -j daemoxcp_php85 install -y ")) {
                String pkg = cmd[cmd.length - 1];
                Files.writeString(jail.resolve("usr/local/lib/php/20250926/" + pkg.substring(pkg.indexOf('-') + 1) + ".so"), "elf");
                return ok("Installing " + pkg + "...\n");
            }
            if (c.startsWith("/usr/sbin/pkg -j daemoxcp_php85 info -e ")) return new Shell.Result(1, "", false, List.of());
            if (c.equals("/usr/sbin/jexec -U nobody daemoxcp_php85 /usr/bin/env -i PATH=/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin HOME=/ /usr/local/bin/php -m")) {
                gdLoaded = gdLoaded || Files.exists(jail.resolve("usr/local/etc/php/ext-99-gd.ini"));
                return ok("[PHP Modules]\nCore\nmysqli\n" + (gdLoaded ? "gd\n" : "") + "\n[Zend Modules]\n");
            }
            if (c.equals("/usr/sbin/jexec -U nobody daemoxcp_php85 /usr/bin/env -i PATH=/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin HOME=/ /usr/local/bin/php -i")) return ok("Scan this dir for additional .ini files => " + scanDir + "\n");
            if (c.equals("/usr/sbin/jexec -U nobody daemoxcp_php85 /usr/bin/env -i PATH=/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin HOME=/ /usr/local/bin/php -v")) return ok("PHP 8.5.13 (cli) (built: Nov 20 2026)\n");
            if (c.startsWith("/usr/sbin/jls -j daemoxcp_php85")) return ok("7");
            if (c.startsWith("/bin/ps")) return ok("7 2048 php-fpm\n0 4096 php-fpm\n");
            return new Shell.Result(1, "not expected: " + c, false, List.of());
        } catch (Exception e) {
            return new Shell.Result(1, e.toString(), false, List.of());
        }
    }

    static String perms(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("phppage");
        java.lang.reflect.Field lock = org.daemoxcp.web.system.PackageQueue.class.getDeclaredField("turnLock");   // never the server's own
        lock.setAccessible(true);
        lock.set(null, root.resolve("package-turn.lock"));
        PhpTarget.Runner keepR = PhpTarget.runner;
        PhpTarget.AsNobody keepN = PhpTarget.asNobody;
        try {
            jail = Files.createDirectories(root.resolve("php85"));
            for (String d : List.of("usr/local/etc/php", "usr/local/etc/php-fpm.d", "usr/local/lib/php/20250926", "var/run", "var/log"))
                Files.createDirectories(jail.resolve(d));
            Files.writeString(jail.resolve("usr/local/etc/php.ini-production"), "memory_limit = 128M\nupload_max_filesize = 2M\n");
            Files.writeString(jail.resolve("usr/local/lib/php/20250926/mysqli.so"), "elf");
            // An extension only the jail has: checked against the server's, it would be refused.
            Files.writeString(jail.resolve("usr/local/lib/php/20250926/jailonly.so"), "elf");
            Files.writeString(jail.resolve("var/run/php-fpm.pid"), "100\n");
            PhpTarget.runner = PhpPageTargetTest::answer;
            PhpTarget.asNobody = (t, cmd) -> new Shell.Result(1, "the server's php asked: " + String.join(" ", cmd), false, List.of());
            PhpTarget t = PhpTarget.forTest("8.5", "8.5", jail, "daemoxcp_php85");

            System.out.println("== 1. php.ini of the jail ==");
            String ini = PhpIni.readPhpIni(t);
            check("missing: made from the jail's template", ini.contains("memory_limit = 128M") && Files.isRegularFile(jail.resolve("usr/local/etc/php.ini")));
            // The notice "open_basedir not set": until 27/12/2026 PHP's own commented line gave it even with the setting there.
            java.util.function.Predicate<String> notice = text -> PhpIni.validateSecuritySettings(text).toList().toString().contains("open_basedir");
            check("open_basedir set, with PHP's own commented line still there: no notice", !notice.test(";open_basedir =\nopen_basedir = /usr/local/www/\n")
                    && !notice.test("  open_basedir=\"/a:/b\"\n;open_basedir =\n"));
            check("  commented only, empty, or not there: the notice", notice.test(";open_basedir = /x\n") && notice.test("open_basedir =\n")
                    && notice.test("open_basedir = \"\"\n") && notice.test("open_basedir = ; none\n") && notice.test("memory_limit = 128M\n"));
            check("its quick settings: " + PhpIni.getQuickParams(t), PhpIni.getQuickParams(t).optString("memory_limit").equals("128M"));
            PhpRefusal r = PhpIni.savePhpIni(t, "memory_limit = 256M\nextension=mysqli\nextension=jailonly\n");
            List<Path> copies;
            try (Stream<Path> s = Files.list(jail.resolve("usr/local/etc"))) { copies = s.filter(p -> p.getFileName().toString().startsWith("php.ini.backup.")).toList(); }
            check("saved (" + r + ") with an extension only the jail has, a copy of before next to it, root's alone", r == null && Files.readString(jail.resolve("usr/local/etc/php.ini")).contains("256M")
                    && copies.size() == 1 && perms(copies.get(0)).equals("rw-------") && Files.readString(copies.get(0)).contains("128M"));
            if (copies.isEmpty()) {
                System.out.println("\n" + (failed + 1) + " CHECKS FAILED (no copy to go on with)");
                System.exit(1);
            }
            r = PhpIni.savePhpIni(t, "memory_limit = 64M\nextension=imagick\n");
            check("an extension the jail does not have: refused, 400 (" + r + "), php.ini as it was", r != null && r.status() == 400
                    && Files.readString(jail.resolve("usr/local/etc/php.ini")).contains("256M"));
            check("the guard reads the jail's extensions: " + org.daemoxcp.web.system.PhpConfigGuard.installedExtensions(t),
                    org.daemoxcp.web.system.PhpConfigGuard.installedExtensions(t).equals(new TreeSet<>(Set.of("jailonly", "mysqli"))));
            JSONObject q = new JSONObject().put("upload_max_filesize", "64M");
            check("quick settings saved in the jail's php.ini", PhpIni.saveQuickParams(t, q) == null && Files.readString(jail.resolve("usr/local/etc/php.ini")).contains("upload_max_filesize = 64M"));

            System.out.println("\n== 2. Its copies ==");
            JSONArray b = PhpBackups.listBackups(t);
            check("listed: " + b.length() + " copies of php.ini, no www.conf in a jail", b.length() == 2 && b.getJSONObject(0).getString("type").equals("ini"));
            String oldest = copies.get(0).getFileName().toString();
            r = PhpBackups.restoreBackup(t, oldest, "ini");
            check("restored (" + r + "): php.ini back to 128M, the current one kept aside", r == null && Files.readString(jail.resolve("usr/local/etc/php.ini")).contains("128M"));
            PhpRefusal up = PhpBackups.restoreBackup(t, "../../etc/master.passwd", "ini"), plain = PhpBackups.restoreBackup(t, "php.ini", "ini"),
                    pool = PhpBackups.restoreBackup(t, "www.conf.backup.1", "www_conf");
            check("a name not of a copy refused, 404 (" + up + ", " + plain + ", " + pool + ")", up != null && up.status() == 404
                    && plain != null && plain.status() == 404 && pool != null && pool.status() == 404);

            System.out.println("\n== 3. Its error log, its pool ==");
            Files.writeString(jail.resolve("var/log/php_errors.log"), "one\ntwo\nthree\n");
            JSONArray log = PhpErrorLog.readErrorLog(t, 2);
            check("the last lines of the jail's log: " + log, log.length() == 2 && log.getString(0).equals("two") && log.getString(1).equals("three"));
            check("emptied", PhpErrorLog.clearErrorLog(t) && Files.readString(jail.resolve("var/log/php_errors.log")).isEmpty());
            PhpRefusal www = PhpFpm.saveWwwConf(t, "[www]\n");
            check("no www pool in a jail: nothing read, a save refused, 409 (" + www + ")", PhpFpm.readWwwConf(t) == null && www != null
                    && www.status() == 409 && !Files.exists(jail.resolve("usr/local/etc/php-fpm.d/www.conf")));

            System.out.println("\n== 4. Its PHP-FPM ==");
            asked.clear();
            check("restarted inside the jail", PhpFpm.restartPhpFpm(t) && asked.contains("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm restart")
                    && asked.stream().noneMatch(a -> a.startsWith("/usr/sbin/service")));
            String before = PhpFpm.pidInFile(t);
            check("reloaded, the new master read from the jail's pid file (" + before + " -> " + PhpFpm.pidInFile(t) + ")",
                    PhpFpm.reloadPhpFpm(t) && !PhpFpm.pidInFile(t).equals(before));
            check("OPcache emptied by its reload", PhpOpcache.resetOpcache(t) && asked.stream().filter(a -> a.endsWith("php_fpm reload")).count() == 2);
            JSONObject st = PhpFpm.getFpmDetailedStatus(t);
            check("its state: the jail's processes only, its pools: " + st, st.opt("process_count") instanceof Number n && n.longValue() == 1 && st.getDouble("memory_mb") == 2.0 && st.has("site_pools"));
            check("its version: " + PhpFpm.getPhpVersion(t), PhpFpm.getPhpVersion(t).equals("8.5.13"));

            System.out.println("\n== 5. Its extensions ==");
            asked.clear();
            JSONObject e = PhpExtensions.installPhpExtension(t, "gd");
            check("gd with pkg -j, for its version (php85): " + e.optString("message"), e.optBoolean("success")
                    && asked.contains("/usr/sbin/pkg -j daemoxcp_php85 install -y php85-gd") && asked.stream().noneMatch(a -> a.startsWith("/usr/sbin/pkg install")));
            check("  not loaded at first: its ini made in the jail's scan folder, then loaded",
                    Files.readString(jail.resolve("usr/local/etc/php/ext-99-gd.ini")).equals("extension=gd.so\n") && e.optBoolean("loaded")
                            && perms(jail.resolve("usr/local/etc/php/ext-99-gd.ini")).equals("rw-r--r--"));
            asked.clear();
            check("one not on the list: refused, nothing asked", !PhpExtensions.installPhpExtension(t, "evil;id").optBoolean("success") && asked.isEmpty());
            gdLoaded = false;
            scanDir = "/etc";
            PhpExtensions.installPhpExtension(t, "curl");
            check("a scan folder outside /usr/local/etc not taken: the ini in the jail's usual one",
                    !Files.exists(jail.resolve("etc/ext-99-curl.ini")) && Files.exists(jail.resolve("usr/local/etc/php/ext-99-curl.ini")));

            System.out.println("\n== 6. A link the jail left ==");
            Path secret = Files.writeString(root.resolve("master.passwd"), "root:$6$secret\n");
            Files.delete(jail.resolve("usr/local/etc/php.ini"));
            Files.createSymbolicLink(jail.resolve("usr/local/etc/php.ini"), secret);
            String shown = PhpIni.readPhpIni(t);
            check("php.ini a link to a server file: the page never shows it (" + shown.length() + " chars)", !shown.contains("$6$secret"));
            check("  a save goes into a php.ini of the jail's, the server's file untouched",
                    PhpIni.savePhpIni(t, "memory_limit = 256M\n") == null && Files.readString(secret).equals("root:$6$secret\n")
                            && !Files.isSymbolicLink(jail.resolve("usr/local/etc/php.ini")));
            Files.delete(jail.resolve("var/log/php_errors.log"));
            Files.createSymbolicLink(jail.resolve("var/log/php_errors.log"), secret);
            check("the error log a link: nothing shown, emptying it leaves the server's file",
                    PhpErrorLog.readErrorLog(t, 10).isEmpty() && PhpErrorLog.clearErrorLog(t) && Files.readString(secret).equals("root:$6$secret\n"));
        } finally {
            PhpTarget.runner = keepR;
            PhpTarget.asNobody = keepN;
            try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }

        System.out.println("\n== 7. In the sources ==");
        String api = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/php/PhpConfigApi.java"));
        // Every case whose body uses the chosen PHP ("(t" or "t)") is in TARGETED.
        Set<String> uses = new TreeSet<>();
        Matcher m = Pattern.compile("case \"([a-z_]+)\":(.*?)(?=case \"|default:)", Pattern.DOTALL).matcher(api);
        while (m.find()) if (Pattern.compile("[(,] ?t[,)]|= t;").matcher(m.group(2)).find()) uses.add(m.group(1));
        Matcher tm = Pattern.compile("TARGETED = java.util.Set.of\\((.*?)\\);", Pattern.DOTALL).matcher(api);
        Set<String> targeted = new TreeSet<>();
        if (tm.find()) for (String x : tm.group(1).split(",")) targeted.add(x.trim().replace("\"", ""));
        check("every action that acts on a PHP takes the chosen one: " + uses, !uses.isEmpty() && targeted.containsAll(uses) && uses.size() >= 15);
        // Every change of a PHP goes through saved(), which writes its audit line (PhpConfigApiShapeTest reads the lines).
        int at = api.indexOf("private void change(");
        Set<String> changes = new TreeSet<>(), notSaved = new TreeSet<>();
        m = Pattern.compile("case \"([a-z_]+)\":(.*?)(?=case \"|default:)", Pattern.DOTALL).matcher(at < 0 ? "" : api.substring(at));
        while (m.find()) if (targeted.contains(m.group(1)) && !m.group(1).equals("install_extension")) {
            changes.add(m.group(1));
            if (!m.group(2).contains("saved(")) notSaved.add(m.group(1));
        }
        check("every change of a PHP answered through saved(), which writes its audit line: " + changes
                + (notSaved.isEmpty() ? "" : ", not " + notSaved), changes.size() >= 8 && notSaved.isEmpty()
                && api.contains("PhpVersions.audit(who, \"PHP_\" + action.toUpperCase(java.util.Locale.ROOT), \"php=\" + t.id() + detail,"));
        check("an extension's change in the audit log at the end of its job", api.contains("\"PHP_EXTENSION_INSTALLED\""));
        // No exception's own words on the page or in a job's log (rule r19): every failure through PhpConfigApi.failed.
        Set<String> words = new TreeSet<>();
        try (Stream<Path> files = Files.list(Path.of("src/main/java/org/daemoxcp/web/handlers/php"))) {
            for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
                String src = Files.readString(f);
                if (src.contains("getMessage()") || Pattern.compile("\"error: \" \\+ e\\b|line\\(\"[^\"]*\" \\+ e\\)").matcher(src).find())
                    words.add(f.getFileName().toString());
            }
        }
        check("no exception's words in the PHP page's classes" + (words.isEmpty() ? "" : ": " + words), words.isEmpty());
        String gate = Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/RootGate.java"));
        check("the root part takes a PHP target only with its shape", gate.contains("Map.entry(\"phpTarget\", shape(\"host|[0-9]\\\\.[0-9]{1,2}\"))"));

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
