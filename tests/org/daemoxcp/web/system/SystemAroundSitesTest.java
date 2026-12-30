package org.daemoxcp.web.system;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The system around the sites (28/11/2026, security review, group C, part 3):
 *
 *  1. ProcessVisibility: no user sees another user's processes (see_other_uids/gids=0), now and in sysctl.conf;
 *  2. DefaultTlsServer: a name that is no site's gets no certificate on 443 (ssl_reject_handshake), checked with
 *     nginx -t and removed again if it does not pass;
 *  3. CronAllow: only root, the sites' users and the people may use crontab;
 *  4. fail closed: the service never serves the panel's port as root when the separation cannot start.
 *
 * Runs anywhere (no real system file is touched). From the project's folder, or a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SystemAroundSitesTest
 */
public class SystemAroundSitesTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final class FakeNginx implements VirtualHost.Nginx {
        int probes, reloads;
        boolean testOk = true;
        @Override public VirtualHost.Outcome probe() { probes++; return new VirtualHost.Outcome(testOk, testOk ? "test is successful" : "nginx: [emerg] duplicate default server"); }
        @Override public VirtualHost.Outcome reload() { reloads++; return new VirtualHost.Outcome(true, ""); }
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("system-around-sites");
        try {
            visibility(base);
            defaultServer(base);
            cron(base);
            failClosed();
        } finally {
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void visibility(Path base) throws Exception {
        System.out.println("== 1. ProcessVisibility ==");
        Path savedConf = ProcessVisibility.sysctlConf;
        var savedRead = ProcessVisibility.read;
        var savedWrite = ProcessVisibility.write;
        try {
            Map<String, String> kernel = new HashMap<>(Map.of("security.bsd.see_other_uids", "1", "security.bsd.see_other_gids", "1"));
            List<String> written = new ArrayList<>();
            ProcessVisibility.read = kernel::get;
            ProcessVisibility.write = a -> { written.add(a); String[] kv = a.split("=", 2); kernel.put(kv[0], kv[1]); return true; };
            ProcessVisibility.sysctlConf = Files.writeString(base.resolve("sysctl.conf"), "kern.randompid=1\nsecurity.bsd.see_other_uids=1\n");
            List<String> done = ProcessVisibility.apply();
            String conf = Files.readString(ProcessVisibility.sysctlConf);
            check("uids, which the file says otherwise, is left as somebody wants it; gids set to 0 now", written.equals(List.of("security.bsd.see_other_gids=0")));
            check("the file: only the line it lacked, with its mark: " + conf.replace("\n", " | "),
                    conf.equals("kern.randompid=1\nsecurity.bsd.see_other_uids=1\n# Written by DaemoxCP Web: nor the processes of another group (security(7)).\n"
                            + "security.bsd.see_other_gids=0\n") && done.size() == 2);
            check("the next start: nothing to do", ProcessVisibility.apply().isEmpty() && written.size() == 1);
            var shown = HandEdits.list(List.of(ProcessVisibility.place()));
            check("the page shows both", shown.size() == 1 && shown.getFirst().yours().equals("security.bsd.see_other_uids=1\nsecurity.bsd.see_other_gids=0")
                    && shown.getFirst().panels().equals("security.bsd.see_other_uids=0\nsecurity.bsd.see_other_gids=0"));
            HandEdits.use(ProcessVisibility.place());
            conf = Files.readString(ProcessVisibility.sysctlConf);
            check("  the panel's asked for: what the file said stays in a comment, and the kernel follows: " + conf.replace("\n", " | "),
                    conf.startsWith("kern.randompid=1\n# Before DaemoxCP Web: security.bsd.see_other_uids=1\n") && "0".equals(SysctlConf.value(conf, "security.bsd.see_other_uids"))
                            && "0".equals(kernel.get("security.bsd.see_other_uids")) && HandEdits.list(List.of(ProcessVisibility.place())).isEmpty());
            // The hard links' setting shares the same code: its file keeps working with it.
            HandEdits.in(Files.createTempDirectory(base, "notes"));
            Files.writeString(ProcessVisibility.sysctlConf, "");
            check("an empty file: the mark and the line of each", ProcessVisibility.apply().size() == 1
                    && Files.readString(ProcessVisibility.sysctlConf).split("security.bsd.see_other_", -1).length == 3);
        } finally {
            ProcessVisibility.sysctlConf = savedConf;
            ProcessVisibility.read = savedRead;
            ProcessVisibility.write = savedWrite;
        }
    }

    static void defaultServer(Path base) throws Exception {
        System.out.println("\n== 2. DefaultTlsServer ==");
        String v4 = DefaultTlsServer.text(false, TlsProfile.GROUPS), v6 = DefaultTlsServer.text(true, TlsProfile.GROUPS);
        check("default_server on 443 with ssl_reject_handshake on", v4.contains("    listen 443 ssl default_server;\n") && v4.contains("    ssl_reject_handshake on;\n")
                && !v4.contains("[::]"));
        check("  on IPv6 too when the kernel has it", v6.contains("    listen [::]:443 ssl default_server;\n"));
        check("  with the sites' TLS profile (it meets the handshake before nginx knows the name)",
                v4.contains(String.join("\n", TlsProfile.lines(TlsProfile.GROUPS)) + "\n}\n")
                        && DefaultTlsServer.text(false, TlsProfile.GROUPS_CLASSIC).contains("    ssl_ecdh_curve " + TlsProfile.GROUPS_CLASSIC + ";\n"));
        Path dir = Files.createDirectories(base.resolve("daemoxcp-http.d"));
        Path savedDir = DefaultTlsServer.dir;
        VirtualHost.Nginx savedNginx = VirtualHost.nginx;
        var savedKernel = VhostIpv6.kernelHasIpv6;
        var savedVersion = TlsProfile.nginxVersion;
        FakeNginx nginx = new FakeNginx();
        try {
            TlsProfile.nginxVersion = () -> "nginx version: nginx/1.30.7\nbuilt with OpenSSL 3.5.9 29 Sep 2026\n";
            TlsProfile.forget();
            DefaultTlsServer.dir = dir;
            VirtualHost.nginx = nginx;
            VhostIpv6.kernelHasIpv6 = () -> true;
            nginx.testOk = false;
            String r = DefaultTlsServer.apply();
            check("nginx -t does not pass: no file left, nginx not reloaded: " + r, r.startsWith("LEFT") && !Files.exists(dir.resolve(DefaultTlsServer.FILE))
                    && nginx.reloads == 0);
            nginx.testOk = true;
            r = DefaultTlsServer.apply();
            check("it passes: written, nginx reloaded once: " + r, r.startsWith("DONE") && Files.readString(dir.resolve(DefaultTlsServer.FILE)).equals(v6)
                    && nginx.reloads == 1);
            check("  0644, and nothing to do the next time", DefaultTlsServer.apply() == null
                    && PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(DefaultTlsServer.FILE))).equals("rw-r--r--"));
            DefaultTlsServer.dir = base.resolve("missing");
            check("nginx not installed (no include folder): nothing", DefaultTlsServer.apply() == null);
        } finally {
            DefaultTlsServer.dir = savedDir;
            VirtualHost.nginx = savedNginx;
            VhostIpv6.kernelHasIpv6 = savedKernel;
            TlsProfile.nginxVersion = savedVersion;
            TlsProfile.forget();
        }
    }

    static void cron(Path base) throws Exception {
        System.out.println("\n== 3. CronAllow ==");
        List<String> passwd = List.of("# $FreeBSD$", "root:*:0:0:Charlie &:/root:/bin/sh", "toor:*:0:0:Bourne-again Superuser:/root:",
                "www:*:80:80:World Wide Web Owner:/nonexistent:/usr/sbin/nologin",
                "mysql:*:88:88:MySQL Daemon:/var/db/mysql:/usr/sbin/nologin", "kafka:*:234:234:Kafka:/usr/local/kafka:/usr/sbin/nologin",
                "site1_example:*:1002:1002:Panel site site1.example.net:/home/panel/site1.example.net:/usr/sbin/nologin",
                "daemoxcp_web:*:1003:1003:DaemoxCP Web web part:/nonexistent:/usr/sbin/nologin",
                "admin:*:1001:1001:The owner:/home/admin:/bin/sh", "service2:*:1500:1500:A service:/nonexistent:/usr/sbin/nologin",
                "nobody:*:65534:65534:Unprivileged user:/nonexistent:/usr/sbin/nologin", "broken line");
        List<String> allowed = CronAllow.allowed(passwd);
        check("root and toor (uid 0, no shell: root all the same), the site's user, the person; not www, mysql, kafka, the web part,"
                + " a service, nobody: " + allowed.subList(1, allowed.size()),
                allowed.get(0).equals(CronAllow.MARK) && allowed.subList(1, allowed.size()).equals(List.of("admin", "root", "site1_example", "toor")));
        Path savedDeny = CronAllow.deny, savedAllow = CronAllow.allow, savedTabs = CronAllow.tabs, savedPasswd = CronAllow.passwd;
        try {
            Path cron = Files.createDirectories(base.resolve("cron"));
            CronAllow.allow = cron.resolve("allow");
            CronAllow.deny = cron.resolve("no-deny");
            CronAllow.tabs = Files.createDirectories(cron.resolve("tabs"));
            CronAllow.passwd = Files.write(base.resolve("passwd"), passwd, StandardCharsets.UTF_8);
            Files.writeString(CronAllow.tabs.resolve("kafka"), "0 0 * * * x\n");
            CronAllow.ensure();
            check("written, 0600, one name per line as crontab(1) reads it", Files.readAllLines(CronAllow.allow).equals(allowed)
                    && PosixFilePermissions.toString(Files.getPosixFilePermissions(CronAllow.allow)).equals("rw-------"));
            Path other = Files.writeString(base.resolve("other"), "x\n");
            Files.delete(CronAllow.allow);
            Files.createSymbolicLink(CronAllow.allow, other);
            CronAllow.ensure();
            List<String> added = List.of("x", CronAllow.ADDED, "root", "site1_example", "toor");
            check("a link to a list of the administrator's: it stays, and the list gets what any of theirs gets, nobody taken out",
                    Files.isSymbolicLink(CronAllow.allow) && Files.readAllLines(other).equals(added));
            HandEdits.use(CronAllow.place());
            check("  the panel's asked for on the page: a file with the names it led to and the sites' users, its target untouched", !Files.isSymbolicLink(CronAllow.allow)
                    && Files.readAllLines(other).equals(added) && Files.readAllLines(CronAllow.allow).equals(added));
            // Whoever manages the server had a list: theirs, with only what the panel cannot do without added.
            HandEdits.in(Files.createTempDirectory(base, "notes"));
            Files.writeString(CronAllow.allow, "# ours\nroot\nwww\n");
            Files.setPosixFilePermissions(CronAllow.allow, PosixFilePermissions.fromString("rw-r-----"));
            CronAllow.ensure();
            check("a list of the administrator's: nobody taken out, no person added, the sites' users yes, its rights kept: " + Files.readAllLines(CronAllow.allow),
                    Files.readAllLines(CronAllow.allow).equals(List.of("# ours", "root", "www", CronAllow.ADDED, "site1_example", "toor"))
                            && PosixFilePermissions.toString(Files.getPosixFilePermissions(CronAllow.allow)).equals("rw-r-----"));
            String theirs = Files.readString(CronAllow.allow);
            CronAllow.ensure();
            check("  the second time nothing", Files.readString(CronAllow.allow).equals(theirs));
            Files.writeString(CronAllow.allow, theirs.replace("site1_example\n", ""));
            CronAllow.ensure();
            check("  a name the panel had added, taken out: it stays out", !Files.readAllLines(CronAllow.allow).contains("site1_example"));
            Files.delete(CronAllow.allow);
            CronAllow.ensure();
            check("  the list taken away: it stays away", !Files.exists(CronAllow.allow));
            HandEdits.in(Files.createTempDirectory(base, "notes"));
            CronAllow.deny = Files.writeString(cron.resolve("deny"), "admin\n");
            CronAllow.ensure();
            check("somebody in /var/cron/deny, which a list makes crontab ignore: not put among the people", Files.readAllLines(CronAllow.allow).equals(
                    List.of(CronAllow.MARK, "root", "site1_example", "toor")));
        } finally {
            CronAllow.deny = savedDeny;
            CronAllow.allow = savedAllow;
            CronAllow.tabs = savedTabs;
            CronAllow.passwd = savedPasswd;
        }
    }

    static void failClosed() throws Exception {
        System.out.println("\n== 4. Fail closed ==");
        String main = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"), StandardCharsets.UTF_8);
        int loop = main.indexOf("for (int attempt = 1; attempt <= SEPARATION_ATTEMPTS; attempt++) {"),
                exit = main.indexOf("System.exit(1);", loop), server = main.indexOf("SSLWebServer server = new SSLWebServer(port, certContent, keyContent);");
        check("the service tries the separation, then stops (exit) before the one-process server", loop > 0 && exit > loop && server > exit
                && main.substring(loop, Math.max(loop, exit)).contains("PanelSeparation.notSeparatedReason()"));
        String attempts = loop > 0 && exit > loop ? main.substring(loop, exit) : "";
        check("  only the administrator's own switch keeps one process", attempts.contains("if (org.daemoxcp.web.system.PanelSeparation.switchedOff()) break;")
                && attempts.contains("if (!org.daemoxcp.web.system.PanelSeparation.switchedOff()) {"));
        check("  six attempts", Main6.attempts() == 6);
        String upgrade = Files.readString(Path.of("src/main/resources/upgrade/daemoxcp-web-update.sh"),
                StandardCharsets.UTF_8);
        check("the update program sees such a start as over (and its SEVERE line stops it), with the tag the start writes",
                upgrade.contains("grep -qE '\\[(startWebServer|PanelSeparation)\\] NOT STARTED' \"$1\"") && main.contains(".severe(\"[startWebServer] NOT STARTED: "));
        check("the start-up steps: ProcessVisibility, CronAllow, DefaultTlsServer after HttpRedirect", main.contains("ProcessVisibility.ensureAtBoot();")
                && main.contains("CronAllow.ensure();") && main.indexOf("DefaultTlsServer.ensureAtBoot();") > main.indexOf("HttpRedirect.ensureAtBoot();"));
    }

    /** Main's constant through reflection: the test lives in another package. */
    static final class Main6 {
        static int attempts() throws Exception {
            var f = Class.forName("org.daemoxcp.web.RootPartStart").getDeclaredField("SEPARATION_ATTEMPTS");   // the start, since CLASS-SPLIT.md stage 4
            f.setAccessible(true);
            return f.getInt(null);
        }
    }
}
