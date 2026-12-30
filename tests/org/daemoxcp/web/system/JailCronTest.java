package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * JailCron (PHP-JAILS.md stage 5, the owner's choice 2): a site's cron in the jail its PHP runs in. A site's crontab
 * following it (to a jail, back, from jail to jail), installed where it goes before it is removed from where it was;
 * a destination that refuses it leaving it where it was, a source that refuses to let it go taking the new copy away
 * (no job lost, none run twice), two different crontabs left as they are. Each jail's cron at a start: on in rc.conf,
 * the panel's system crontab (no periodic, no adjkerntz), its allow file with its sites' users only, started; the
 * second time nothing. At a start, every site's crontab put where its PHP runs. "Run now" in the jail (jexec -U, then
 * the same env -i -C). The server's allow file without the users whose cron is in a jail. In the sources: the Cron page
 * reads and writes a site's crontab in its jail, the move follows the crontab before the old place goes, and keeps a
 * copy when it cannot.
 *
 * Runs anywhere: the commands and the crontabs are fakes, the jails temporary folders.
 */
public class JailCronTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> asked = new ArrayList<>();
    /** The crontabs: "host:user" or "8.4:user" -> text. */
    static final Map<String, String> tabs = new HashMap<>();
    static String failInstall = null, failRemove = null;
    static boolean silent, cronOn = false, cronRunning = false;

    static String key(String v, String u) { return (v == null ? "host" : v) + ":" + u; }

    static final JailCron.Place fakePlace = new JailCron.Place() {
        @Override public String read(String v, String u) { return tabs.get(key(v, u)); }
        @Override public void install(String v, String u, String t) throws IOException {
            asked.add("install " + key(v, u));
            if (key(v, u).equals(failInstall)) throw new IOException("crontab refused it");
            tabs.put(key(v, u), t);
        }
        @Override public void remove(String v, String u) throws IOException {
            asked.add("remove " + key(v, u));
            if (key(v, u).equals(failRemove)) throw new IOException("crontab -r failed");
            tabs.remove(key(v, u));
        }
    };

    static Shell.Result answer(Duration t, String input, String... cmd) {
        String c = String.join(" ", cmd);
        asked.add(c);
        if (c.endsWith("-n cron_enable") && silent) return new Shell.Result(0, "", false, List.of());
        if (c.endsWith("-n cron_enable")) return new Shell.Result(0, cronOn ? "YES" : "NO", false, List.of());
        if (c.endsWith("cron_enable=YES")) { cronOn = true; return new Shell.Result(0, "", false, List.of()); }
        if (c.endsWith("service cron status")) return new Shell.Result(cronRunning ? 0 : 1, "", false, List.of());
        if (c.endsWith("service cron start")) { cronRunning = true; return new Shell.Result(0, "", false, List.of()); }
        return new Shell.Result(0, "", false, List.of());
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("jailcron");
        String keepConf = PhpJails.confDir, keepRoot = PhpJails.jailsRoot;
        PhpJails.Runner keepJ = PhpJails.runner;
        JailCron.Runner keepR = JailCron.runner;
        JailCron.Place keepP = JailCron.place;
        var keepOf = JailCron.jailOf;
        Path keepPasswd = SiteUser.passwd;
        List<String> log = new ArrayList<>();
        Map<String, String> where = new HashMap<>();
        try {
            PhpJails.confDir = Files.createDirectories(root.resolve("conf")).toString();
            PhpJails.jailsRoot = Files.createDirectories(root.resolve("jails")).toString();
            for (String v : new String[]{"84", "85"}) {
                Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php" + v + ".conf"), "x {}\n");
                for (String d : List.of("etc", "var/cron/tabs", "var/log")) Files.createDirectories(root.resolve("jails/php" + v + "/" + d));
                Files.writeString(root.resolve("jails/php" + v + "/etc/crontab"), "1\t3\t*\t*\t*\troot\tperiodic daily\n");
            }
            PhpJails.runner = (t, env, cmd) -> new Shell.Result(String.join(" ", cmd).startsWith("/usr/sbin/jls") ? 0 : 1, "1", false, List.of());
            // A crontab is read one letter a byte: given to crontab(1) the same way, or an accented letter doubles at every change.
            byte[] accent = "# perch\u00e9\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            check("a crontab's letters are given back as they were read", JailCron.runner.run(java.time.Duration.ofSeconds(10),
                    new String(accent, java.nio.charset.StandardCharsets.ISO_8859_1), "/bin/cat").output().equals("# perch\u00e9\n"));
            JailCron.runner = JailCronTest::answer;
            JailCron.place = fakePlace;
            JailCron.jailOf = where::get;
            SiteUser.passwd = Files.writeString(root.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n"
                    + "a_example_net:*:1002:1002:" + SiteUser.COMMENT + "a.example.net:/home/panel/a.example.net:/usr/sbin/nologin\n"
                    + "b_example_net:*:1003:1003:" + SiteUser.COMMENT + "b.example.net:/home/panel/b.example.net:/usr/sbin/nologin\n"
                    + "c_example_net:*:1004:1004:" + SiteUser.COMMENT + "c.example.net:/home/panel/c.example.net:/usr/sbin/nologin\n"
                    + "mario:*:1001:1001:Mario:/home/mario:/bin/sh\n");

            System.out.println("== 1. A site's crontab follows it ==");
            tabs.put("host:a_example_net", "0 3 * * * php cron.php\n");
            String r = JailCron.follow("a_example_net", null, "8.4", log::add);
            check("to PHP 8.4's jail (" + r + "): installed there first, then removed from the server: " + asked,
                    r == null && asked.equals(List.of("install 8.4:a_example_net", "remove host:a_example_net"))
                            && tabs.get("8.4:a_example_net").equals("0 3 * * * php cron.php\n") && !tabs.containsKey("host:a_example_net"));
            asked.clear();
            check("from 8.4's jail to 8.5's", JailCron.follow("a_example_net", "8.4", "8.5", log::add) == null
                    && asked.equals(List.of("install 8.5:a_example_net", "remove 8.4:a_example_net")) && tabs.containsKey("8.5:a_example_net"));
            asked.clear();
            check("back to the server", JailCron.follow("a_example_net", "8.5", null, log::add) == null && tabs.containsKey("host:a_example_net")
                    && tabs.size() == 1);
            asked.clear();
            check("no crontab: nothing asked", JailCron.follow("b_example_net", null, "8.4", log::add) == null && asked.isEmpty());
            failInstall = "8.4:a_example_net";
            r = JailCron.follow("a_example_net", null, "8.4", log::add);
            check("the jail refusing it: said (" + r + "), left on the server, nothing removed", r != null && tabs.containsKey("host:a_example_net")
                    && !asked.contains("remove host:a_example_net"));
            failInstall = null;
            failRemove = "host:a_example_net";
            asked.clear();
            r = JailCron.follow("a_example_net", null, "8.4", log::add);
            check("the server not letting it go: said (" + r + "), the copy in the jail taken away again (no job twice)",
                    r != null && tabs.containsKey("host:a_example_net") && !tabs.containsKey("8.4:a_example_net") && asked.contains("remove 8.4:a_example_net"));
            failRemove = null;
            tabs.put("8.4:a_example_net", "0 4 * * * something else\n");
            asked.clear();
            r = JailCron.follow("a_example_net", null, "8.4", log::add);
            check("a different crontab there already: both left as they are (" + r + ")", r != null && asked.isEmpty()
                    && tabs.get("8.4:a_example_net").equals("0 4 * * * something else\n") && tabs.containsKey("host:a_example_net"));
            tabs.clear();

            System.out.println("\n== 2. Each jail's cron ==");
            where.put("a_example_net", "8.4");
            where.put("b_example_net", "8.5");
            asked.clear();
            List<String> c = JailCron.ensureJail("8.4");
            Path j84 = root.resolve("jails/php84");
            check("on in rc.conf, the panel's system crontab, its allow file, started: " + c, c.size() == 4
                    && asked.contains("/usr/sbin/sysrc -j daemoxcp_php84 cron_enable=YES") && asked.contains("/usr/sbin/jexec daemoxcp_php84 /usr/sbin/service cron start"));
            String sys = Files.readString(j84.resolve("etc/crontab"));
            check("  its system crontab: newsyslog and save-entropy, no periodic nor adjkerntz", sys.contains("newsyslog") && sys.contains("save-entropy")
                    && !sys.contains("periodic") && !sys.contains("adjkerntz"));
            String allow = Files.readString(j84.resolve("var/cron/allow"));
            check("  its allow file: root and the users of its sites only (not 8.5's, not the server's people): " + allow.replace("\n", " "),
                    allow.contains("\nroot\n") && allow.contains("a_example_net") && !allow.contains("b_example_net") && !allow.contains("mario")
                            && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(j84.resolve("var/cron/allow"))).equals("rw-------"));
            asked.clear();
            check("the second time: nothing changed", JailCron.ensureJail("8.4").isEmpty() && asked.stream().noneMatch(a -> a.endsWith("=YES") || a.endsWith("start")));
            silent = true;
            asked.clear();
            check("cron_enable not read (30/12/2026: an answer that came empty): not said turned off by hand, nothing written, nothing started",
                    HandEdits.list(JailCron.places("8.4")).stream().noneMatch(e -> e.place().id.startsWith("jail-cron"))
                    && JailCron.ensureJail("8.4").isEmpty() && asked.stream().noneMatch(a -> a.endsWith("=YES") || a.endsWith("start")));
            silent = false;
            Files.delete(j84.resolve("etc/crontab"));
            Files.createSymbolicLink(j84.resolve("etc/crontab"), root.resolve("passwd"));
            JailCron.ensureJail("8.4");
            check("its system crontab made a link to a server file: left as it is, never followed",
                    Files.isSymbolicLink(j84.resolve("etc/crontab")) && Files.readString(root.resolve("passwd")).startsWith("root:*:0:0"));

            Files.createSymbolicLink(j84.resolve("var/cron/tabs/evil"), root.resolve("passwd"));
            check("a crontab in the jail that is a link to a server file: not read, not listed",
                    JailCron.read("8.4", "evil") == null && !JailCron.users("8.4").contains("evil"));
            Files.delete(j84.resolve("var/cron/tabs/evil"));
            Files.writeString(j84.resolve("var/cron/tabs/a_example_net"), "# DO NOT EDIT THIS FILE - edit the master and reinstall.\n# (x installed)\n# (Cron version)\n0 3 * * * php x.php\n");
            check("a crontab in the jail read without crontab's header", "0 3 * * * php x.php\n".equals(JailCron.read("8.4", "a_example_net"))
                    && JailCron.users("8.4").equals(List.of("a_example_net")));
            Files.delete(j84.resolve("var/cron/tabs/a_example_net"));

            System.out.println("\n== 3. At a start: a site's crontab on the server goes where its PHP runs; one in another jail stays (F34) ==");
            tabs.put("host:a_example_net", "0 3 * * * a\n");
            tabs.put("8.4:b_example_net", "0 3 * * * b\n");
            tabs.put("8.4:c_example_net", "0 3 * * * c\n");
            tabs.put("8.4:d_example_net", "0 3 * * * d\n");
            where.put("c_example_net", "8.4");
            Files.writeString(SiteUser.passwd, "d_example_net:*:1005:1005:" + SiteUser.COMMENT + "d.example.net:/home/panel/d.example.net:/usr/sbin/nologin\n",
                    java.nio.file.StandardOpenOption.APPEND);
            List<String> warned = new ArrayList<>();
            java.util.logging.Logger jl = java.util.logging.Logger.getLogger(JailCron.class.getName());
            java.util.logging.Handler h = new java.util.logging.Handler() {
                @Override public void publish(java.util.logging.LogRecord r) { warned.add(r.getMessage()); }
                @Override public void flush() { }
                @Override public void close() { }
            };
            jl.addHandler(h);
            asked.clear();
            try {
                JailCron.ensureAtBoot();
            } finally {
                jl.removeHandler(h);
            }
            check("a site moved before this stage: from the server into its jail; one in place: left",
                    tabs.containsKey("8.4:a_example_net") && !tabs.containsKey("host:a_example_net") && tabs.get("8.4:c_example_net").equals("0 3 * * * c\n"));
            check("one in a jail where its site's PHP does not run (b's site is on 8.5): left there, NOT installed in 8.5's jail",
                    tabs.get("8.4:b_example_net").equals("0 3 * * * b\n") && !tabs.containsKey("8.5:b_example_net"));
            check("one in a jail whose site runs on the server's PHP (d): left there, NOT installed on the server",
                    tabs.get("8.4:d_example_net").equals("0 3 * * * d\n") && !tabs.containsKey("host:d_example_net"));
            check("  both said in the log: " + warned, warned.stream().anyMatch(w -> w.contains("b_example_net") && w.contains("8.4"))
                    && warned.stream().anyMatch(w -> w.contains("d_example_net") && w.contains("8.4")));
            asked.clear();
            JailCron.ensureAtBoot();
            check("the second start: no crontab moved", asked.stream().noneMatch(a -> a.startsWith("install") || a.startsWith("remove")));
            tabs.remove("8.4:b_example_net");
            tabs.remove("8.4:d_example_net");

            System.out.println("\n== 4. Run now in the jail, the server's allow file ==");
            CronManagement.User u = new CronManagement.User("a_example_net", 1002, 1002, "/home/panel/a.example.net");
            var keepFolder = CronRuns.folderExists;
            CronRuns.folderExists = p -> p.equals(j84.resolve("home/panel/a.example.net"));
            CronRuns.Prepared p = CronRuns.prepare(u, List.of("1002"), Cron.read("0 3 * * * php cron.php\n", false), 0, "8.4");
            CronRuns.folderExists = keepFolder;
            check("as the jail's cron would: jexec -U the user in its jail, then env -i in the site's folder: " + p.argv().subList(0, 7),
                    p.argv().subList(0, 4).equals(List.of("/usr/sbin/jexec", "-U", "a_example_net", "daemoxcp_php84"))
                            && p.argv().get(4).equals("/usr/bin/env") && p.argv().contains("-C") && p.argv().contains("/home/panel/a.example.net")
                            && p.argv().get(p.argv().size() - 1).equals("php cron.php") && p.argv().stream().noneMatch(x -> x.equals("/usr/sbin/chroot")));
            List<String> host = CronAllow.allowed(Files.readAllLines(root.resolve("passwd")), x -> where.get(x) != null);
            check("the server's allow file: root, the people, the sites on the server's PHP; not the users whose cron is in a jail: " + host.subList(1, host.size()),
                    host.contains("root") && host.contains("mario") && !host.contains("a_example_net") && !host.contains("b_example_net")
                            && CronAllow.allowed(Files.readAllLines(root.resolve("passwd")), x -> false).contains("a_example_net"));
        } finally {
            PhpJails.confDir = keepConf; PhpJails.jailsRoot = keepRoot; PhpJails.runner = keepJ;
            JailCron.runner = keepR; JailCron.place = keepP; JailCron.jailOf = keepOf; SiteUser.passwd = keepPasswd;
            try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }

        System.out.println("\n== 5. In the sources ==");
        String cm = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/CronManagement.java"));
        check("the Cron page reads, installs and removes a site's crontab in its jail, lists and logs the jails' too",
                cm.contains("if (v != null) return JailCron.read(v, user);") && cm.contains("JailCron.install(v, user, text);")
                        && cm.contains("JailCron.remove(v, user);") && cm.contains("JailCron.users(v)") && cm.contains("JailCron.log(v)")
                        && cm.contains("static OsAccess os = new RealOs(true);") && cm.contains("static OsAccess hostOs = new RealOs(false);"));
        String sp = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SitePhp.java"));
        int follow = sp.indexOf("String cron = JailCron.follow(u.name()"), leave = sp.indexOf("if (from.isEmpty()) leaveHost(u, log);");
        check("a moved site's crontab follows it before the old place goes (a jail's user leaving takes its crontab), a copy kept if not",
                follow > 0 && follow < leave && sp.contains("keepCrontab(u.name(), from, log);"));
        String pj = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/PhpJails.java"));
        check("a new jail with cron on; every start brings the jails' cron after they are up",
                pj.contains("cron_enable=\\\"YES\\\"") && pj.indexOf("JailCron.ensureAtBoot();") > pj.indexOf("startStopped();\n                // Then"));

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
