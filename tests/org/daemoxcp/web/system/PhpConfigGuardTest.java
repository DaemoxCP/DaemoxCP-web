package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * php.ini and the shared PHP-FPM pool as the PHP page saves them (PhpConfigGuard, decision 4a of
 * PRIVILEGE-SEPARATION.md, stage 4, 27/11/2026): PHP-FPM's master runs as root and reads both. The lines that would make
 * it load, run or open something are refused, with their number; everything else passes, the VM's own files included.
 *
 *   (D=$(mktemp -d) && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.PhpConfigGuardTest)
 */
public class PhpConfigGuardTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final Set<String> INSTALLED = Set.of("gd", "opcache", "pdo_mysql", "session");

    /** The reasons for a php.ini text, one per refused line. */
    static List<String> ini(String text) {
        return PhpConfigGuard.ini(text, INSTALLED).stream().map(p -> p.line() + " " + p.reason()).toList();
    }

    /** The reasons for lines inside the pool's section: the text is given after a [www] line, numbered from 1 as given. */
    static List<String> pool(String text) {
        return PhpConfigGuard.pool("[www]\n" + text).stream().map(p -> (p.line() - 1) + " " + p.reason()).toList();
    }

    /** The reasons for a whole pool file, as written. */
    static List<String> poolFile(String text) {
        return PhpConfigGuard.pool(text).stream().map(p -> p.line() + " " + p.reason()).toList();
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. php.ini: what passes ==");
        String vmIni = "[PHP]\nengine = On\nerror_log = /var/log/php_errors.log\nmemory_limit = 256M\n"
                + "; extension=/tmp/evil.so  (a comment)\n# zend_extension=/tmp/x.so\n"
                + "[opcache]\nopcache.enable = 1\nopcache.memory_consumption = 128\n";
        check("the VM's php.ini, with comments that name a path", ini(vmIni).isEmpty());
        check("installed extensions by name, with .so, quoted, with a comment after", ini("extension=gd\nextension = gd.so\n"
                + "zend_extension=\"opcache\"\nextension='pdo_mysql' ; for the sites\nEXTENSION=session\nextension=gd.so ; images\n").isEmpty());
        check("  a comment after an unquoted path does not hide it", ini("extension = /tmp/x.so ; harmless\n")
                .equals(List.of("1 server.php.guard.extensionPath")));
        check("error_log to syslog, or empty; logs in /var/log", ini("error_log = syslog\nerror_log =\nmail.log = /var/log/mail-php.log\n"
                + "opcache.error_log = /var/log/opcache.log\n").isEmpty());
        check("an empty preload is no preload", ini("opcache.preload=\nopcache.preload_user=\n").isEmpty());

        System.out.println("\n== 2. php.ini: what the master would load, run or open ==");
        check("an extension with a path, also quoted, also as zend_extension", ini("extension=/tmp/evil.so\nzend_extension=\"/tmp/x.so\"\n"
                + "extension='../../tmp/y.so'\n").equals(List.of("1 server.php.guard.extensionPath", "2 server.php.guard.extensionPath",
                "3 server.php.guard.extensionPath")));
        check("  in upper case too", ini("EXTENSION = /tmp/evil.so\n").equals(List.of("1 server.php.guard.extensionPath")));
        check("an extension that is not installed", ini("extension=evil\n").equals(List.of("1 server.php.guard.extensionUnknown")));
        check("extension_dir, whatever it says", ini("extension_dir = /usr/local/lib/php/20240924\n").equals(List.of("1 server.php.guard.extensionDir")));
        check("a preload and its user", ini("opcache.preload=/tmp/p.php\nopcache.preload_user=root\n")
                .equals(List.of("1 server.php.guard.preload", "2 server.php.guard.preload")));
        check("a log outside /var/log, or out of it with ..", ini("error_log = /etc/master.passwd\nerror_log=/var/log/../../etc/passwd\n"
                + "mail.log = /root/x\nopcache.error_log=relative.log\n").equals(List.of("1 server.php.guard.logPath",
                "2 server.php.guard.logPath", "3 server.php.guard.logPath", "4 server.php.guard.logPath")));
        check("the line numbers count every line, blank and comments included", ini("; a\n\n[PHP]\nextension=/x.so\n")
                .equals(List.of("4 server.php.guard.extensionPath")));
        check("Windows line ends: the same", ini("extension=gd\r\nextension=/tmp/x.so\r\n").equals(List.of("2 server.php.guard.extensionPath")));

        System.out.println("\n== 3. The shared pool: what passes ==");
        String vmPool = "[www]\nuser = www\ngroup = www\nlisten = /var/run/php-fpm.sock\nlisten.owner = www\nlisten.group = www\n"
                + "listen.mode = 0660\npm = dynamic\npm.max_children = 50\ncatch_workers_output = yes\n"
                + "php_admin_flag[log_errors] = on\nphp_admin_value[error_log] = /var/log/php-fpm.log\n; include=/etc/x\n";
        check("the VM's www.conf, with a comment that names include", pool(vmPool).isEmpty());
        check("listen on a port, an address and a port, an IPv6 and a port", pool("listen = 9000\nlisten = 127.0.0.1:9000\n"
                + "listen = [::1]:9000\n").isEmpty());
        check("logs in /var/log; the PHP settings of the pool's workers", pool("access.log = /var/log/php-fpm.access.log\n"
                + "slowlog = /var/log/php-fpm.slow.log\nphp_admin_value[memory_limit] = 256M\nphp_value[upload_max_filesize] = 64M\n").isEmpty());

        System.out.println("\n== 4. The shared pool: what the master would read, open or run as ==");
        check("include, prefix, a [global] section", pool("include = /etc/php-fpm.d/*.conf\nprefix = /tmp\n[ global ]\n")
                .equals(List.of("1 server.php.guard.include", "2 server.php.guard.prefix", "3 server.php.guard.global")));
        check("another user or group than www", pool("user = root\ngroup = wheel\n")
                .equals(List.of("1 server.php.guard.poolUser", "2 server.php.guard.poolUser")));
        check("a socket outside /var/run, or out of it with .., or two words", pool("listen = /etc/php.sock\nlisten = /var/run/../etc/x.sock\nlisten = x y\n")
                .equals(List.of("1 server.php.guard.listen", "2 server.php.guard.listen", "3 server.php.guard.value")));
        check("a path of /var/run that is not a pool's socket: the master would remove it and make its socket there",
                pool("listen = /var/run/daemoxcp-web.pid\npm.status_listen = /var/run/mysql.sock\nlisten = /var/run/php-fpm-shop.sock\n")
                        .equals(List.of("1 server.php.guard.listen", "2 server.php.guard.listen")));
        check("the socket's owner, group and ACL stay www; its mode gives nothing to others",
                pool("listen.owner = nobody\nlisten.group = wheel\nlisten.acl_users = root\nlisten.acl_groups = www\nlisten.mode = 0666\n"
                        + "listen.mode = 0660\nlisten.mode = 660\nlisten.mode = rw\n").equals(List.of("1 server.php.guard.listenOwner",
                        "2 server.php.guard.listenOwner", "3 server.php.guard.listenOwner", "5 server.php.guard.listenMode",
                        "8 server.php.guard.listenMode")));
        check("a log outside /var/log", pool("access.log = /etc/master.passwd\nslowlog = /tmp/slow.log\n")
                .equals(List.of("1 server.php.guard.logPath", "2 server.php.guard.logPath")));
        check("an extension or a preload as a pool's PHP setting", pool("php_admin_value[extension] = /tmp/x.so\n"
                + "php_value[zend_extension] = x\nPHP_ADMIN_VALUE[Extension_Dir] = /tmp\nphp_admin_value[opcache.preload] = /tmp/p.php\n")
                .equals(List.of("1 server.php.guard.adminValue", "2 server.php.guard.adminValue", "3 server.php.guard.adminValue",
                        "4 server.php.guard.adminValue")));

        check("a setting in brackets that is not a plain name, or quoted, or a bracket alone",
                pool("php_admin_value[\"extension\"] = /tmp/x.so\nphp_value[ffi.preload] = /tmp/x.h\nenv[A=B] = 1\nphp_value[x = 1\n"
                        + "env[PATH] = /usr/local/bin:/usr/bin:/bin\n").equals(List.of("1 server.php.guard.offset", "2 server.php.guard.adminValue",
                        "3 server.php.guard.offset", "4 server.php.guard.offset")));

        System.out.println("\n== 4b. What PHP reads otherwise than a line-by-line reading (measured on the VM, 28/11/2026) ==");
        // Each of these was saved by the panel and made PHP-FPM's master (root) load a site's library or write a file.
        check("a lone \\r: PHP ends the line there, so the rest is a directive of its own",
                ini("memory_limit_demo = 1\rextension = /home/site/tmp/f3.so\n").equals(List.of("1 server.php.guard.character")));
        check("  in the pool too (PHP-FPM gives each line to the same scanner)",
                pool("pm.max_children = 5\rinclude = /home/site/x.conf\n").equals(List.of("1 server.php.guard.character")));
        check("  \\r\\n is a line's end, as before", ini("engine = On\r\nextension = gd\r\n").isEmpty());
        check("other control characters, and characters that are not ASCII",
                ini("a = 1\u0000extension=/x.so\nb = \u00e8\nc = \u000b\n").equals(List.of("1 server.php.guard.character",
                        "2 server.php.guard.character", "3 server.php.guard.character")));
        check("a section with a directive after it on the same line",
                ini("[PHP] extension = /home/site/tmp/f3.so\n[PHP]extension=gd\n").equals(List.of("1 server.php.guard.section", "2 server.php.guard.section")));
        check("  sections with a comment after them, and php.ini's own names, pass",
                ini("[PHP] ; main\n[CLI Server]\n[mail function]\n[opcache]\n").isEmpty());
        check("  a special section [PATH=...] or [HOST=...]: refused", ini("[PATH=/home/site]\n[HOST=example.net]\n")
                .equals(List.of("1 server.php.guard.section", "2 server.php.guard.section")));
        check("the pool's [global] with a comment after it, and a pool section with a directive after it",
                pool("[global] ; the master's own section\npid = /var/tmp/x\n[www] include = /etc/x.conf\n")
                        .equals(List.of("1 server.php.guard.global", "2 server.php.guard.outsidePool", "3 server.php.guard.section")));
        check("joined texts: PHP reads \"gd\" \"/../x\" as one value", ini("extension = \"gd\" \"/../../home/site/x\"\nextension = gd\"/x\"\n"
                + "extension = gd /x\n").equals(List.of("1 server.php.guard.value", "2 server.php.guard.value", "3 server.php.guard.value")));
        check("a variable: PHP expands ${...} from another setting or the environment",
                ini("extension = ${x}\nextension = \"${x}.so\"\nerror_log = /var/log/${x}\n").equals(List.of("1 server.php.guard.value",
                        "2 server.php.guard.value", "3 server.php.guard.value")));
        check("a backslash in a quoted value", ini("error_log = \"/var/log/a\\\\b\"\n").equals(List.of("1 server.php.guard.value")));
        check("an extension's name in upper case is no .so of PHP's (they are lowercase)", ini("extension = GD\n")
                .equals(List.of("1 server.php.guard.extensionUnknown")));
        check("the files root reads at the start: ffi.preload, browscap, opcache.blacklist_filename (its lines come back"
                + " with opcache_get_configuration())", ini("ffi.preload = /home/site/x.h\nbrowscap = /root/.my.cnf\n"
                + "opcache.blacklist_filename = /usr/local/etc/x.properties\nffi.preload =\nbrowscap =\n").equals(List.of(
                "1 server.php.guard.preload", "2 server.php.guard.rootReads", "3 server.php.guard.rootReads")));
        check("a # line names nothing in PHP 8 (# is part of a name): not refused, as PHP ignores it",
                ini("#extension=/tmp/x.so\n# zend_extension=/tmp/y.so\n").isEmpty());

        System.out.println("\n== 5. The installed extensions, read from PHP's folders ==");
        Path root = Files.createTempDirectory("php-ext");
        Path saved = PhpConfigGuard.extensionsRoot;
        try {
            Path api = Files.createDirectories(root.resolve("20240924"));
            Files.writeString(api.resolve("gd.so"), "");
            Files.writeString(api.resolve("opcache.so"), "");
            Files.writeString(api.resolve("notes.txt"), "");
            Files.writeString(root.resolve("evil.so"), "");
            Files.createSymbolicLink(api.resolve("linked.so"), root.resolve("evil.so"));
            Files.createDirectories(root.resolve("build"));
            Files.writeString(root.resolve("build").resolve("other.so"), "");
            PhpConfigGuard.extensionsRoot = root;
            Set<String> got = PhpConfigGuard.installedExtensions();
            check("the .so files of the API's folder, not a link, not another folder (" + got + ")", got.equals(Set.of("gd", "opcache")));
            PhpConfigGuard.extensionsRoot = root.resolve("missing");
            check("  no folder: none, and every extension line is refused", PhpConfigGuard.installedExtensions().isEmpty()
                    && !PhpConfigGuard.ini("extension=gd\n", PhpConfigGuard.installedExtensions()).isEmpty());
        } finally {
            PhpConfigGuard.extensionsRoot = saved;
            try (var w = Files.walk(root)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }

        System.out.println("\n== 4c. Outside a pool's section (security review 01/12/2026, F49; measured on the VM, 05/12/2026) ==");
        // php-fpm.conf includes the pool files from its [global] section: before a pool file's first section, PHP-FPM
        // reads a directive as the master's own (section 7 measures it).
        check("error_log and pid before [www]: the master's own log and pid file, as root",
                poolFile("; the shared pool\nerror_log = /etc/x\npid = /var/db/y\n[www]\nuser = www\n")
                        .equals(List.of("2 server.php.guard.outsidePool", "3 server.php.guard.outsidePool")));
        check("  any directive there, also one the guard does not look at in a pool, also a pool's PHP setting",
                poolFile("pm.max_children = 5\nlog_level = debug\nphp_admin_value[memory_limit] = 1G\n[www]\n")
                        .equals(List.of("1 server.php.guard.outsidePool", "2 server.php.guard.outsidePool", "3 server.php.guard.outsidePool")));
        check("  after a [global] section, or after a section line refused: not a pool's either",
                poolFile("[www]\npm = static\n[global]\nlog_level = debug\n[shop]\npm = static\n[www\nerror_log = /etc/x\n")
                        .equals(List.of("3 server.php.guard.global", "4 server.php.guard.outsidePool", "7 server.php.guard.section",
                                "8 server.php.guard.outsidePool")));
        check("  comments and blank lines before [www], and more pools after it, pass",
                poolFile("; Start a new pool named 'www'.\n\n  ; indented\n[www]\npm = static\n[shop] ; a second pool\npm = dynamic\n").isEmpty());
        check("  an empty file, or one with comments only, passes (no directive at all)", poolFile("").isEmpty()
                && poolFile("; nothing\n").isEmpty());

        System.out.println("\n== 6. The refusal says which lines and why ==");
        String said = PhpConfigGuard.describe(PhpConfigGuard.ini("x=1\nextension=/tmp/x.so\n", INSTALLED));
        check("the line's number and its directive (" + said + ")", said.contains("2") && said.contains("extension"));
        String outside = PhpConfigGuard.describe(PhpConfigGuard.pool("error_log = /etc/x\n[www]\n"));
        check("  outside a pool: said with its line and directive (" + outside + ")", outside.contains("1") && outside.contains("error_log")
                && !outside.contains("server.php.guard"));

        fpmItself();

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /**
     * PHP-FPM itself reads the pool file as the guard says (F49): in a PHP jail of the VM, php-fpm -tt (it only tests the
     * configuration) with a php-fpm.conf whose [global] includes the pool file, and the master's pid and error_log as
     * PHP-FPM prints them. Skipped where there is no such jail.
     */
    static void fpmItself() throws Exception {
        System.out.println("\n== 7. PHP-FPM itself (F49, in a PHP jail of the VM) ==");
        String jail = null;
        if (Files.isExecutable(Path.of("/usr/sbin/jls"))) {
            Process p = new ProcessBuilder("/usr/sbin/jls", "-N", "name").redirectErrorStream(true).start();
            for (String l : new String(p.getInputStream().readAllBytes()).split("\n"))
                if (jail == null && l.strip().matches("daemoxcp_php[0-9]{2}")) jail = l.strip();
            p.waitFor();
        }
        if (jail == null) {
            System.out.println("  (no PHP jail here: PHP-FPM is asked on the VM)");
            return;
        }
        // php-fpm -tt makes no socket: the pool's usual one is only a name here.
        String refused = "; the shared pool\nerror_log = $D/EVIL.log\npid = $D/EVIL.pid\n[www]\nuser = www\ngroup = www\n"
                + "listen = /var/run/php-fpm.sock\npm = static\npm.max_children = 1\n";
        String accepted = "; the shared pool\n[www]\nuser = www\ngroup = www\nlisten = /var/run/php-fpm.sock\npm = static\npm.max_children = 1\n"
                + "php_admin_value[error_log] = /var/log/php-fpm.log\n";
        check("the guard refuses the first (" + poolFile(refused) + ") and accepts the second (" + poolFile(accepted) + ")",
                poolFile(refused).equals(List.of("2 server.php.guard.outsidePool", "3 server.php.guard.outsidePool")) && poolFile(accepted).isEmpty());
        String a = fpm(jail, refused), b = fpm(jail, accepted);
        check("  before [www], PHP-FPM takes them as the master's: " + a, a.contains("pid = D/EVIL.pid") && a.contains("error_log = D/EVIL.log")
                && a.contains("created EVIL.log"));
        check("  inside [www] only: the master keeps its own: " + b, b.contains("pid = D/main.pid") && b.contains("error_log = D/main.log")
                && b.contains("test is successful") && !b.contains("EVIL"));
    }

    /** php-fpm -tt in the jail on a pool file: the master's pid and error_log lines, and whether EVIL.log was created. */
    static String fpm(String jail, String pool) throws Exception {
        String sh = "D=$(mktemp -d /var/tmp/guard.XXXXXX) || exit 1; mkdir $D/pool; trap 'rm -rf $D' EXIT\n"
                + "printf '[global]\\npid = %s/main.pid\\nerror_log = %s/main.log\\ninclude = %s/pool/*.conf\\n' $D $D $D > $D/main.conf\n"
                + "cat > $D/pool/www.conf <<EOF\n" + pool + "EOF\n"
                + "timeout -f 20 /usr/local/sbin/php-fpm -tt -y $D/main.conf 2>&1 | grep -E '(pid|error_log) = |test is successful' | sed -e \"s#$D#D#g\" -e 's/.*NOTICE: *//'\n"
                + "[ -e $D/EVIL.log ] && echo 'created EVIL.log'\n";
        Process p = new ProcessBuilder("/usr/sbin/jexec", jail, "/bin/sh", "-c", sh).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes()).strip().replaceAll("\\s*\n\\s*", " | ");
        p.waitFor();
        return out;
    }
}
