package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * PhpFpmGraceful (20/12/2026): php-fpm.conf's [global] section gets process_control_timeout = 10s, so that a reload of
 * PHP-FPM lets each request in flight end instead of cutting it with a 502.
 *
 * <ol>
 *   <li>The text (pure): the package's commented line replaced in place, or the lines right after "[global]"; the
 *       owner's own value kept; a pool's section never touched; no [global], nothing; written once only.</li>
 *   <li>The server's file, in a folder of the test's own, with stand-in commands: the new file shown to php-fpm -t
 *       before it replaces the old one (never the old one first), its owner and permissions kept, PHP-FPM reloaded only
 *       when it runs; refused while the old one passes, the old one untouched and a WARNING; refused with the old one
 *       refused too (no pool), written anyway; the second start says nothing; a link or no file, nothing.</li>
 *   <li>A jail's file, through PhpJails' runner: tested in the jail when it runs, put back when refused while the old
 *       one passes; written without a test when the jail is stopped; quiet the second time.</li>
 *   <li>The places in the code: before every reload of the start, in the jails' thread once they run, at a jail's
 *       making while its example pool is still there, and the waits for a new pool's socket long enough.</li>
 * </ol>
 *
 * Runs as root on FreeBSD (the files are root's, JailFiles needs SecureDirectoryStream); no PHP-FPM is run for real.
 * What the real PHP-FPM does with the line is measured on the VM (the class's Javadoc).
 */
public class PhpFpmGracefulTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The package's php-fpm.conf as far as it matters here (PHP 8.4's, shortened). */
    static final String PKG = String.join("\n",
            ";;;;;;;;;;;;;;;;;;;;;",
            "; FPM Configuration ;",
            ";;;;;;;;;;;;;;;;;;;;;",
            "",
            "[global]",
            "; Pid file",
            "pid = run/php-fpm.pid",
            "",
            "; Time limit for child processes to wait for a reaction on signals from master.",
            "; Default Value: 0",
            ";process_control_timeout = 0",
            "",
            "include=/usr/local/etc/php-fpm.d/*.conf",
            "");

    static final List<String> said = new ArrayList<>();
    static final List<String> asked = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Logger logger = Logger.getLogger(PhpFpmGraceful.class.getName());
        Handler h = new Handler() {
            @Override public void publish(LogRecord r) { said.add(r.getLevel() + ": " + r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(h);
        Path base = Files.createTempDirectory(Path.of("/var/tmp"), "fpm-graceful-test.");
        PhpFpmGraceful.Runner keepRunner = PhpFpmGraceful.runner;
        Path keepConf = PhpFpmGraceful.hostConf;
        PhpJails.Runner keepJailRunner = PhpJails.runner;
        String keepJails = PhpJails.jailsRoot, keepConfDir = PhpJails.confDir;
        try {
            text();
            server(base);
            jail(base);
            places();
        } finally {
            PhpFpmGraceful.runner = keepRunner;
            PhpFpmGraceful.hostConf = keepConf;
            PhpJails.runner = keepJailRunner;
            PhpJails.jailsRoot = keepJails;
            PhpJails.confDir = keepConfDir;
            logger.removeHandler(h);
            try (Stream<Path> s = Files.walk(base)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println(failed == 0 ? "\nALL PASSED" : "\n" + failed + " FAILED");
        if (failed > 0) System.exit(1);
    }

    static void text() {
        System.out.println("== 1. The text ==");
        String t = PhpFpmGraceful.withGrace(PKG);
        List<String> l = List.of(t.split("\n", -1)), p = List.of(PKG.split("\n", -1));
        int at = p.indexOf(";process_control_timeout = 0");
        check("the package's commented line replaced in its place by the comment and the directive",
                l.get(at).startsWith("; Written by DaemoxCP Web:") && l.get(at + 1).equals("process_control_timeout = 10s")
                && !t.contains(";process_control_timeout = 0"));
        check("every other line as it was, in its order", l.size() == p.size() + 1
                && l.subList(0, at).equals(p.subList(0, at)) && l.subList(at + 2, l.size()).equals(p.subList(at + 1, p.size())));
        check("the last newline kept", t.endsWith("include=/usr/local/etc/php-fpm.d/*.conf\n"));
        check("written once: the text with the directive is left as it is", PhpFpmGraceful.withGrace(t) == null);
        check("the directive once, the comment line within 120 characters",
                t.split("\nprocess_control_timeout = ", -1).length == 2 && PhpFpmGraceful.LINES.get(0).length() <= 120);

        String noComment = "[global]\npid = run/php-fpm.pid\ninclude=/usr/local/etc/php-fpm.d/*.conf\n";
        check("without the package's line: right after [global]", PhpFpmGraceful.withGrace(noComment).equals("[global]\n"
                + String.join("\n", PhpFpmGraceful.LINES) + "\npid = run/php-fpm.pid\ninclude=/usr/local/etc/php-fpm.d/*.conf\n"));
        check("the owner's own value stays (5s, 0, spaces)",
                PhpFpmGraceful.withGrace("[global]\nprocess_control_timeout = 5s\n") == null
                && PhpFpmGraceful.withGrace("[global]\n  process_control_timeout=0\n") == null);
        check("[ global ] with spaces and a comment is the global section",
                PhpFpmGraceful.withGrace("[ global ] ; main\n;process_control_timeout = 0\n")
                        .contains("\nprocess_control_timeout = 10s\n"));
        String inPool = "[global]\npid = run/php-fpm.pid\n[www]\nprocess_control_timeout = 3s\n;process_control_timeout = 0\n";
        String inPoolAfter = PhpFpmGraceful.withGrace(inPool);
        check("a pool's section is not [global]: its lines stay, the directive goes into [global]", inPoolAfter != null
                && inPoolAfter.startsWith("[global]\n; Written by DaemoxCP Web:")
                && inPoolAfter.endsWith("[www]\nprocess_control_timeout = 3s\n;process_control_timeout = 0\n"));
        check("another time written by hand is shown beside the panel's", PhpFpmGraceful.panels("[global]\nprocess_control_timeout = 5s\n")
                .equals("[global]\nprocess_control_timeout = 10s\n") && PhpFpmGraceful.panels(t).equals(t) && PhpFpmGraceful.panels(PKG).equals(t));
        check("no [global] section: nothing", PhpFpmGraceful.withGrace("[www]\nlisten = /var/run/x.sock\n") == null
                && PhpFpmGraceful.withGrace("") == null);
        check("a second [global] after a pool: the directive there counts as set",
                PhpFpmGraceful.withGrace("[global]\n[www]\nuser = www\n[global]\nprocess_control_timeout = 2s\n") == null);
    }

    /** How the stand-in php-fpm answers: the new file (not the target), the file of before (the target). */
    static boolean newPasses, oldPasses, fpmRuns, reloadWorks;

    static void server(Path base) throws Exception {
        System.out.println("\n== 2. The server's file ==");
        Path etc = Files.createDirectory(base.resolve("etc"));
        Path conf = etc.resolve("php-fpm.conf");
        PhpFpmGraceful.hostConf = conf;
        PhpFpmGraceful.runner = cmd -> {
            String c = String.join(" ", cmd);
            asked.add(c);
            if (c.startsWith(PhpFpmGraceful.PHP_FPM + " -t -y ")) {
                return Path.of(cmd[3]).equals(conf) ? oldPasses : newPasses;
            }
            if (c.equals("/usr/sbin/service php_fpm status")) return fpmRuns;
            if (c.equals("/usr/sbin/service php_fpm reload")) return reloadWorks;
            return false;
        };

        reset();
        PhpFpmGraceful.ensureAtBoot();
        check("no php-fpm.conf (no PHP on the server): nothing asked, nothing said", asked.isEmpty() && said.isEmpty());

        Files.createSymbolicLink(conf, base.resolve("elsewhere.conf"));
        Files.writeString(base.resolve("elsewhere.conf"), PKG);
        reset();
        PhpFpmGraceful.ensureAtBoot();
        check("a link in its place: not followed, nothing asked, nothing said", asked.isEmpty() && said.isEmpty()
                && Files.readString(base.resolve("elsewhere.conf")).equals(PKG));
        Files.delete(conf);

        Files.writeString(conf, PKG);
        Files.setPosixFilePermissions(conf, PosixFilePermissions.fromString("rw-r-----"));
        HandEdits.in(Files.createTempDirectory("notes"));
        reset();
        newPasses = true; oldPasses = true; fpmRuns = true; reloadWorks = true;
        PhpFpmGraceful.ensureAtBoot();
        check("written: the text with the directive", Files.readString(conf).equals(PhpFpmGraceful.withGrace(PKG)));
        check("its permissions kept (rw-r-----)", PosixFilePermissions.toString(Files.getPosixFilePermissions(conf))
                .equals("rw-r-----"));
        check("php-fpm -t shown the new file, in the same folder, not the target",
                !asked.isEmpty() && asked.get(0).startsWith(PhpFpmGraceful.PHP_FPM + " -t -y " + etc + "/")
                && !asked.get(0).equals(PhpFpmGraceful.PHP_FPM + " -t -y " + conf));
        check("then PHP-FPM asked whether it runs, and reloaded", asked.size() == 3
                && asked.get(1).equals("/usr/sbin/service php_fpm status") && asked.get(2).equals("/usr/sbin/service php_fpm reload"));
        check("said once, DONE at INFO, reloaded", said.size() == 1 && said.get(0).startsWith("INFO: [PhpFpmGraceful] DONE: ")
                && said.get(0).endsWith(", PHP-FPM reloaded"));
        check("no file left next to it", folder(etc).equals(List.of("php-fpm.conf")));

        reset();
        PhpFpmGraceful.ensureAtBoot();
        check("the second start: nothing asked, nothing said, the file as it was", asked.isEmpty() && said.isEmpty()
                && Files.readString(conf).equals(PhpFpmGraceful.withGrace(PKG)));

        Files.writeString(conf, PKG);
        reset();
        HandEdits.in(Files.createTempDirectory("notes"));
        newPasses = false; oldPasses = true;
        PhpFpmGraceful.ensureAtBoot();
        check("refused while the file of before passes: the file of before untouched", Files.readString(conf).equals(PKG));
        check("refused: a WARNING naming the refusal, PHP-FPM not reloaded", said.size() == 1
                && said.get(0).startsWith("WARNING: [PhpFpmGraceful] NOT changed: ")
                && said.get(0).contains("php-fpm -t refuses it, and accepts the file of before")
                && asked.stream().noneMatch(a -> a.startsWith("/usr/sbin/service")));
        check("refused: no file left next to it", folder(etc).equals(List.of("php-fpm.conf")));

        reset();
        newPasses = false; oldPasses = false; fpmRuns = false;
        PhpFpmGraceful.ensureAtBoot();
        check("refused with the file of before refused too (no pool): written anyway",
                Files.readString(conf).equals(PhpFpmGraceful.withGrace(PKG)));
        check("said so, and PHP-FPM not running: not reloaded", said.size() == 1
                && said.get(0).contains("php-fpm -t refusing the file of before too")
                && said.get(0).endsWith("; PHP-FPM is not running, it reads it when it starts")
                && asked.stream().noneMatch(a -> a.endsWith("reload")));

        Files.writeString(conf, PKG);
        reset();
        HandEdits.in(Files.createTempDirectory("notes"));
        newPasses = true; oldPasses = true; fpmRuns = true; reloadWorks = false;
        PhpFpmGraceful.ensureAtBoot();
        check("running, the reload refused: written, said NOT reloaded", Files.readString(conf).equals(PhpFpmGraceful.withGrace(PKG))
                && said.size() == 1 && said.get(0).endsWith("; PHP-FPM NOT reloaded now, it reads it at its next reload"));

        Files.writeString(conf, "[global]\nprocess_control_timeout = 4s\n");
        reset();
        PhpFpmGraceful.ensureAtBoot();
        check("the owner's own value: nothing asked, nothing said, untouched", asked.isEmpty() && said.isEmpty()
                && Files.readString(conf).equals("[global]\nprocess_control_timeout = 4s\n"));
    }

    static boolean jailRuns, jailNewPasses, jailOldPasses, jailFpmRuns;
    static Path jailConf;
    static String jailText;

    static void jail(Path base) throws Exception {
        System.out.println("\n== 3. A jail's file ==");
        PhpJails.jailsRoot = Files.createDirectory(base.resolve("jails")).toString();
        PhpJails.confDir = Files.createDirectory(base.resolve("jail.conf.d")).toString();
        Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php84.conf"), "daemoxcp_php84 { }\n");
        Path etc = Files.createDirectories(PhpJails.path("8.4").resolve("usr/local/etc"));
        jailConf = etc.resolve("php-fpm.conf");
        PhpJails.runner = (Duration t, java.util.Map<String, String> env, String... cmd) -> {
            String c = String.join(" ", cmd);
            asked.add(c);
            try {
                if (c.equals("/usr/sbin/jls -j daemoxcp_php84 jid")) return result(jailRuns);
                if (c.equals("/usr/sbin/jexec daemoxcp_php84 " + PhpFpmGraceful.PHP_FPM + " -t")) {
                    String now = Files.readString(jailConf);
                    return result(now.equals(jailText) ? jailOldPasses : jailNewPasses);
                }
                if (c.equals("/usr/sbin/jexec daemoxcp_php84 /usr/sbin/service php_fpm status")) return result(jailFpmRuns);
                if (c.equals("/usr/sbin/jexec daemoxcp_php84 /usr/sbin/service php_fpm reload")) return result(true);
            } catch (Exception e) {
                return result(false);
            }
            return result(false);
        };

        jailText = PKG;
        Files.writeString(jailConf, PKG);
        reset();
        HandEdits.in(Files.createTempDirectory("notes"));
        jailRuns = true; jailNewPasses = true; jailOldPasses = true; jailFpmRuns = true;
        PhpFpmGraceful.jailsAtBoot();
        check("running jail: written", Files.readString(jailConf).equals(PhpFpmGraceful.withGrace(PKG)));
        check("tested with php-fpm -t in the jail, then PHP-FPM asked and reloaded there", asked.equals(List.of(
                "/usr/sbin/jls -j daemoxcp_php84 jid", "/usr/sbin/jexec daemoxcp_php84 " + PhpFpmGraceful.PHP_FPM + " -t",
                "/usr/sbin/jexec daemoxcp_php84 /usr/sbin/service php_fpm status",
                "/usr/sbin/jexec daemoxcp_php84 /usr/sbin/service php_fpm reload")));
        check("said: DONE for PHP 8.4's jail, reloaded", said.size() == 1
                && said.get(0).startsWith("INFO: [PhpFpmGraceful] DONE: PHP 8.4's jail: ") && said.get(0).endsWith(", PHP-FPM reloaded"));
        check("its permissions rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(jailConf)).equals("rw-r--r--"));

        reset();
        PhpFpmGraceful.jailsAtBoot();
        check("the second start: only whether the jail runs asked, nothing said", said.isEmpty()
                && asked.equals(List.of("/usr/sbin/jls -j daemoxcp_php84 jid")));

        Files.writeString(jailConf, PKG);
        reset();
        HandEdits.in(Files.createTempDirectory("notes"));
        jailNewPasses = false; jailOldPasses = true;
        PhpFpmGraceful.jailsAtBoot();
        check("refused in the jail while the file of before passes: put back", Files.readString(jailConf).equals(PKG));
        check("refused: a WARNING, not reloaded", said.size() == 1
                && said.get(0).startsWith("WARNING: [PhpFpmGraceful] PHP 8.4's jail not changed: ")
                && asked.stream().noneMatch(a -> a.endsWith("reload")));

        reset();
        jailNewPasses = false; jailOldPasses = false; jailFpmRuns = false;
        PhpFpmGraceful.jailsAtBoot();
        check("refused with the file of before refused too: written", Files.readString(jailConf).equals(PhpFpmGraceful.withGrace(PKG))
                && said.size() == 1 && said.get(0).endsWith("; its PHP-FPM is not running, it reads it when it starts"));

        Files.writeString(jailConf, PKG);
        reset();
        HandEdits.in(Files.createTempDirectory("notes"));
        jailRuns = false;
        PhpFpmGraceful.jailsAtBoot();
        check("stopped jail: written without a test, nothing run in it", Files.readString(jailConf).equals(PhpFpmGraceful.withGrace(PKG))
                && asked.equals(List.of("/usr/sbin/jls -j daemoxcp_php84 jid")) && said.size() == 1);

        Files.delete(jailConf);
        Files.writeString(base.resolve("outside.conf"), PKG);
        Files.createSymbolicLink(jailConf, base.resolve("outside.conf"));
        reset();
        jailRuns = true; jailNewPasses = true; jailOldPasses = true;
        PhpFpmGraceful.jailsAtBoot();
        check("a link in the jail's place: not followed, the file outside untouched, nothing said",
                Files.readString(base.resolve("outside.conf")).equals(PKG) && Files.isSymbolicLink(jailConf) && said.isEmpty());
        Files.delete(jailConf);

        Files.writeString(jailConf, PKG);
        Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php84.conf"), "daemoxcp_php84 { }\n");
        reset();
        check("at the jail's making (inJail, jail running): written and tested", PhpFpmGraceful.inJail("8.4", true)
                && Files.readString(jailConf).equals(PhpFpmGraceful.withGrace(PKG))
                && asked.contains("/usr/sbin/jexec daemoxcp_php84 " + PhpFpmGraceful.PHP_FPM + " -t"));
    }

    static void places() throws Exception {
        System.out.println("\n== 4. The places in the code ==");
        String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        int g = start.indexOf("PhpFpmGraceful.ensureAtBoot();"), i = start.indexOf("PhpIsolation.ensureAtBoot();"),
                s = start.indexOf("SiteUser.ensureAtBoot();"), j = start.indexOf("PhpJails.ensureAtBoot();");
        check("the start: once, before the OPcache file's reload, every isolation and the jails",
                g > 0 && start.indexOf("PhpFpmGraceful.ensureAtBoot();", g + 1) < 0 && g < i && g < s && g < j);
        String jails = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/PhpJails.java"));
        int stopped = jails.indexOf("                startStopped();"), at = jails.indexOf("PhpFpmGraceful.jailsAtBoot();");
        check("the jails: in their thread, right after the stopped ones are started", stopped > 0 && at > stopped
                && jails.substring(stopped, at).split("\n").length <= 3);
        int making = jails.indexOf("PhpFpmGraceful.inJail(version, true)"),
                example = jails.indexOf("Files.deleteIfExists(p.resolve(\"usr/local/etc/php-fpm.d/www.conf\"));"),
                installed = jails.indexOf("'s packages were not installed\");");
        check("a jail's making: after its packages, before its example pool goes (php-fpm -t has a pool to read)",
                installed > 0 && making > installed && example > making);
        String user = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteUser.java"));
        int w = user.indexOf("private static boolean waitForSocket(String socket) {");
        String loop = user.substring(w, user.indexOf("}", user.indexOf("Thread.sleep(", w)));
        check("the isolation waits up to 30 s for a new pool's socket (120 x 250 ms)",
                loop.contains("i < 120") && loop.contains("Thread.sleep(250)"));
        check("a move between PHP versions waits up to 30 s too", SitePhp.socketWait.toSeconds() >= 30);
    }

    static Shell.Result result(boolean ok) { return new Shell.Result(ok ? 0 : 1, ok ? "" : "refused", false, List.of()); }

    static void reset() { asked.clear(); said.clear(); }

    static List<String> folder(Path d) throws Exception {
        try (Stream<Path> s = Files.list(d)) { return s.map(p -> p.getFileName().toString()).sorted().toList(); }
    }

    static { Logger.getLogger(PhpFpmGraceful.class.getName()).setLevel(Level.ALL); }
}
