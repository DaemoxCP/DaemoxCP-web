package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

/**
 * What is written after the night's rotation (28/12/2026). On a real server every site's logs were empty from midnight on:
 * nginx's workers, www, could not enter logs/ (750) to open them again, and wrote in the file just taken away.
 *
 * An nginx of the test's, with workers that are www, writes in a site's logs/ as SiteUser leaves it; newsyslog really
 * rotates them with the panel's own file; the next visit must be in the new log. The same with logs/ closed as it was
 * until then: the visit must be lost, or this test would see nothing. Then: a server in that state put right without a
 * reload; nginx's own logs and PHP-FPM's (ServiceLogs), left to the owner's newsyslog file when it has them; Kafka's old
 * logs removed also where no installer wrote the line. Everything in a folder of the test's.
 *
 * On the FreeBSD VM, as root, with nginx installed:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.NightRotationTest
 */
public class NightRotationTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static int port;

    static void visit(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + path).toURL().openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(3000);
        c.setRequestProperty("Connection", "close");
        c.getResponseCode();
        c.disconnect();
    }

    /** True when the log holds the visit, waited for at most two seconds. */
    static boolean holds(Path log, String what) throws Exception {
        for (int i = 0; i < 40; i++) {
            if (Files.isRegularFile(log) && Files.readString(log).contains(what)) return true;
            Thread.sleep(50);
        }
        return false;
    }

    static String sh(String... cmd) {
        Shell.Result r = Shell.run(Duration.ofSeconds(60), cmd);
        return r.exitCode() + " " + r.outputTrim();
    }

    /** newsyslog run now on this file alone, whatever the hour; then a moment, as the signal is not waited for. */
    static String rotate(Path conf) throws Exception {
        String out = sh("/usr/sbin/newsyslog", "-F", "-f", conf.toString());
        Thread.sleep(500);
        return out;
    }

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name")) || !Files.isExecutable(Path.of("/usr/local/sbin/nginx"))) {
            System.out.println("This test needs root and nginx, on the FreeBSD VM.");
            System.exit(2);
        }
        Path base = Files.createTempDirectory(Path.of("/var/tmp"), "night-rotation.");
        Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path keepSites = SiteUser.sites, keepPid = NginxReload.pid, pid = base.resolve("nginx.pid");
        try {
            try (ServerSocket s = new ServerSocket(0)) { port = s.getLocalPort(); }
            String site = "rotation.example.net", user = "nobody";
            SiteUser.sites = base.resolve("sites");
            Path home = SiteUser.sites.resolve(site), logs = home.resolve("logs");
            Files.createDirectories(home);
            for (Path p : List.of(SiteUser.sites, home)) Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwxr-xr-x"));

            System.out.println("== A site's logs");
            List<String> errors = SiteUser.siteLogs(user, home);
            check("the site's log folders made: " + errors, errors.isEmpty());
            check("  logs/ root's, 751: www passes, nobody but root and the site lists it",
                    sh("/usr/bin/stat", "-f", "%Su:%Sg %Lp", logs.toString()).equals("0 root:nobody 751"));
            Path conf = base.resolve("nginx.conf"), access = logs.resolve(site + ".access.log"), error = logs.resolve(site + ".error.log"), own = base.resolve("own");
            Files.createDirectories(own);
            Files.setPosixFilePermissions(own, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.writeString(conf, "user www;\nworker_processes 2;\npid " + pid + ";\nerror_log " + own.resolve("error.log") + ";\n"
                    + "events { worker_connections 64; }\nhttp {\n  access_log " + own.resolve("access.log") + ";\n"
                    + "  server { listen 127.0.0.1:" + port + "; root /nonexistent; access_log " + access + "; error_log " + error + ";\n"
                    + "    location /own/ { access_log " + own.resolve("access.log") + "; return 204; } }\n}\n");
            check("an nginx of the test's starts", sh("/usr/local/sbin/nginx", "-c", conf.toString()).startsWith("0"));
            for (int i = 0; i < 40 && !Files.exists(pid); i++) Thread.sleep(50);
            visit("/first");
            check("a visit is written", holds(access, "/first"));

            Path rotation = base.resolve("sites.conf");
            Files.writeString(rotation, SiteLogs.text(SiteUser.sites, List.of(new SiteLogs.Site(site, user))).replace(SiteLogs.NGINX_PID, pid.toString()));
            String out = rotate(rotation);
            check("newsyslog rotates them with the panel's file: " + out, out.startsWith("0") && Files.exists(logs.resolve(site + ".access.log.0.bz2")));
            visit("/after-the-night");
            check("the visit after the rotation is in the new log", holds(access, "/after-the-night"));
            check("  and its error in the new error log", holds(error, "/after-the-night"));
            check("  the new log www's, the site's group, 640", sh("/usr/bin/stat", "-f", "%Su:%Sg %Lp", access.toString()).equals("0 www:nobody 640"));
            check("  nginx refused nothing", !Files.readString(own.resolve("error.log")).contains("Permission denied"));

            System.out.println("== The same with logs/ closed, as until 28/12/2026");
            Files.setPosixFilePermissions(logs, PosixFilePermissions.fromString("rwxr-x---"));
            rotate(rotation);
            visit("/lost");
            Thread.sleep(500);
            check("the visit is lost (this test sees the fault)", !Files.readString(access).contains("/lost"));
            check("  nginx's own log says why", Files.readString(own.resolve("error.log")).contains("Permission denied"));
            NginxReload.pid = pid;
            SiteUser.siteLogs(user, home);
            check("put right, nginx opens its logs again without a reload", NginxReload.reopenLogs() == null);
            Thread.sleep(300);
            visit("/again");
            check("  and the next visit is written", holds(access, "/again"));
            NginxReload.pid = base.resolve("no.pid");
            check("no nginx running: said, nothing signalled", "nginx does not run".equals(NginxReload.reopenLogs()));
            Files.writeString(base.resolve("other.pid"), ProcessHandle.current().pid() + "\n");
            NginxReload.pid = base.resolve("other.pid");
            check("  a pid that is another program's: not signalled", "nginx does not run".equals(NginxReload.reopenLogs()));

            services(base, own, pid);
            kafka(base);
        } finally {
            SiteUser.sites = keepSites;
            NginxReload.pid = keepPid;
            if (Files.exists(pid)) sh("/bin/kill", "-QUIT", Files.readString(pid).strip());
            Thread.sleep(300);
            try (Stream<Path> w = Files.walk(base)) {
                for (Path p : w.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void services(Path base, Path own, Path pid) throws Exception {
        System.out.println("== nginx's own logs and PHP-FPM's");
        Path keepLogs = ServiceLogs.nginxLogs, keepRotation = ServiceLogs.rotation, keepFpm = ServiceLogs.fpmPid;
        List<Path> keepPhp = ServiceLogs.phpLogs, keepFiles = ServiceLogs.newsyslogFiles;
        var keepEnabled = ServiceLogs.fpmEnabled;
        try {
            Path confs = Files.createDirectories(base.resolve("newsyslog.conf.d"));
            ServiceLogs.nginxLogs = own;
            ServiceLogs.rotation = confs.resolve("daemoxcp-services.conf");
            ServiceLogs.newsyslogFiles = List.of(base.resolve("newsyslog.conf"), confs);
            ServiceLogs.phpLogs = List.of(base.resolve("php_errors.log"), base.resolve("php-fpm.log"));
            ServiceLogs.fpmPid = base.resolve("php-fpm.pid");
            boolean[] on = {false};
            ServiceLogs.fpmEnabled = () -> on[0];
            check("written at the start", ServiceLogs.rotation());
            String t = Files.readString(ServiceLogs.rotation);
            check("  nginx's two, PHP-FPM's not (the server's is off)", t.contains(own.resolve("access.log") + "\t") && t.contains(own.resolve("error.log") + "\t") && !t.contains("php-fpm"));
            check("  the second time nothing", !ServiceLogs.rotation());
            on[0] = true;
            check("  PHP-FPM switched on: its log too", ServiceLogs.rotation() && Files.readString(ServiceLogs.rotation).contains(base.resolve("php-fpm.log") + "\troot:wheel\t640\t14\t*\t@T00\tJ\t" + base.resolve("php-fpm.pid") + "\t30\n"));
            on[0] = false;
            Files.writeString(ServiceLogs.fpmPid, "1\n");
            check("  running but off in rc.conf: still rotated", !ServiceLogs.rotation());
            Files.delete(ServiceLogs.fpmPid);
            check("  stopped and off: no longer", ServiceLogs.rotation() && !Files.readString(ServiceLogs.rotation).contains("php-fpm"));
            check("newsyslog reads the real file without a word against it", sh("/usr/sbin/newsyslog", "-n", "-f", ServiceLogs.rotation.toString()).startsWith("0"));

            Path mine = base.resolve("mine.conf");
            Files.writeString(mine, Files.readString(ServiceLogs.rotation).replace(SiteLogs.NGINX_PID, pid.toString()));
            visit("/own/before");
            check("nginx's own log is written", holds(own.resolve("access.log"), "/own/before"));
            String out = rotate(mine);
            visit("/own/after");
            check("  after its rotation too: " + out, out.startsWith("0") && Files.exists(own.resolve("access.log.0.bz2")) && holds(own.resolve("access.log"), "/own/after"));

            Files.writeString(confs.resolve("owner.conf"), "#" + own.resolve("error.log") + " 640 5 * @T00 J\n" + own.resolve("access.log") + " 640 5 100 * J\n");
            check("a log the owner rotates is left to them, one in a comment is not", ServiceLogs.rotation()
                    && !Files.readString(ServiceLogs.rotation).contains(own.resolve("access.log") + "\t") && Files.readString(ServiceLogs.rotation).contains(own.resolve("error.log") + "\t"));
            Files.writeString(confs.resolve("owner.conf"), own + "/*.log 640 5 100 * GJ\n");
            check("  with a pattern that takes both: the panel's file goes", ServiceLogs.rotation() && !Files.exists(ServiceLogs.rotation, LinkOption.NOFOLLOW_LINKS));
            Files.writeString(confs.resolve("owner.conf"), base.resolve("another.log") + " 640 5 100 * J\n");
            check("  another log's line changes nothing: back", ServiceLogs.rotation() && Files.readString(ServiceLogs.rotation).contains(own.resolve("access.log") + "\t"));
        } finally {
            ServiceLogs.nginxLogs = keepLogs;
            ServiceLogs.rotation = keepRotation;
            ServiceLogs.fpmPid = keepFpm;
            ServiceLogs.phpLogs = keepPhp;
            ServiceLogs.newsyslogFiles = keepFiles;
            ServiceLogs.fpmEnabled = keepEnabled;
        }
        // A PHP jail's: the panel's file for the jail's own newsyslog.
        Path jail = Files.writeString(base.resolve("jail-fpm.conf"), JailCron.FPM_ROTATION_TEXT);
        check("a PHP jail's PHP-FPM: newsyslog reads the file", sh("/usr/sbin/newsyslog", "-n", "-f", jail.toString()).startsWith("0"));
        check("  its cron sends no mail (a jail has nobody to read it)", JailCron.SYSTEM_CRONTAB.contains("\nMAILTO=\"\"\n"));
    }

    static void kafka(Path base) throws Exception {
        System.out.println("== Kafka's old logs");
        Path keepFile = KafkaLogsCron.file, keepLogs = KafkaLogsCron.logs;
        String keepOwner = KafkaLogsCron.owner;
        try {
            KafkaLogsCron.file = base.resolve("cron.d/kafka-logs");
            KafkaLogsCron.logs = base.resolve("kafka");
            KafkaLogsCron.owner = "nobody";
            check("no Kafka: no file", !KafkaLogsCron.writeIfMissing());
            Files.createDirectories(KafkaLogsCron.logs);
            check("  a folder that is not Kafka's: no file", !KafkaLogsCron.writeIfMissing() && !Files.exists(KafkaLogsCron.file));
            sh("/usr/sbin/chown", "nobody", KafkaLogsCron.logs.toString());
            check("Kafka's folder and no line: written", KafkaLogsCron.writeIfMissing() && Files.readString(KafkaLogsCron.file).equals(KafkaLogsCron.TEXT));
            check("  the second time nothing", !KafkaLogsCron.writeIfMissing() && !KafkaLogsCron.apply());
            Files.writeString(KafkaLogsCron.file, "# the owner's\n");
            check("  a file that is there is the owner's: left", !KafkaLogsCron.writeIfMissing() && Files.readString(KafkaLogsCron.file).equals("# the owner's\n"));
            String script = Files.readString(Path.of("src/main/java/org/daemoxcp/web/scripts/KafkaScript.java"));
            check("  the same line the installer writes", script.contains(KafkaLogsCron.TEXT.lines().filter(l -> l.startsWith("15 4")).findFirst().orElse("?").replace("/var/log/kafka", "${KAFKA_LOG}")));
        } finally {
            KafkaLogsCron.file = keepFile;
            KafkaLogsCron.logs = keepLogs;
            KafkaLogsCron.owner = keepOwner;
        }
    }
}
