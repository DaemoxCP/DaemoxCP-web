package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * SitePhp (PHP-JAILS.md stage 2): a site's PHP moved into a version's jail and back, against a fake system that keeps
 * what is mounted, which users each jail has, which sockets answer. The choices, where a site's PHP runs read from its
 * nginx configuration, and the move: the new place ready before nginx, nginx tested before its reload, the old place
 * removed only after; a failure at each point leaving the site where it was; a user of another UID in the jail refused;
 * a site deleted leaving its jail. In the sources: isolating a site in a jail keeps it there, a deleted site leaves its
 * jail, the root part takes a choice only with its shape.
 *
 * Runs anywhere: no command runs for real, the folders are its own. The real moves are the VM's proofs.
 */
public class SitePhpTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Path root, mroot, jail, sites, vhosts, pool;
    static final String SITE = "site1.example.net", USER = "site1_example_net";
    static final List<String> asked = new ArrayList<>();
    static final Set<String> mounts = new TreeSet<>(), sockets = new TreeSet<>();
    /** What each fake mount mounted (mount -p's first column), and a mount that lands elsewhere than asked. */
    static final Map<String, String> sources = new HashMap<>();
    static String landElsewhere = null;

    /** The jail's folders the panel pinned (chflags sunlnk, real on the VM) unpinned, so that the test can remove them. */
    static void unpin(Path p) throws Exception {
        if (p != null && Files.exists(p)) new ProcessBuilder("/bin/chflags", "-R", "nosunlnk", p.toString()).inheritIO().start().waitFor();
    }

    /** SiteUser's steps on the site's folders recorded; a folder really made (the site's site_logs, before it is mounted). */
    static SiteUser.OsAccess fakeOs(String prefix) {
        return new SiteUser.OsAccess() {
            @Override public SiteUser.Outcome run(String... command) { asked.add(prefix + String.join(" ", command)); return new SiteUser.Outcome(true, ""); }
            @Override public boolean socketReady(String path) { return true; }
            @Override public java.util.Optional<String> owner(Path p) { return java.util.Optional.of("root"); }
            @Override public SafeTree.Result files(String what, List<String> names, String owner, String mode) {
                asked.add(prefix + "safetree " + what + " " + String.join("/", names) + (owner == null ? "" : " " + owner));
                try {
                    Path at = SiteUser.sites.resolve(String.join("/", names));
                    if (what.equals("folder")) Files.createDirectories(at);
                    // The site's folder given root:www and its rights as SafeTree gives them: the jail's copy of it
                    // takes them (PhpJails.mountPoint), the check of the copy needs them really there.
                    if (what.equals("entry") && "root:www".equals(owner) && mode != null && Files.isDirectory(at, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        Files.getFileAttributeView(at, java.nio.file.attribute.PosixFileAttributeView.class, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                                .setGroup(at.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName("www"));
                        Files.setPosixFilePermissions(at, octal(mode));
                    }
                } catch (java.io.IOException e) {
                    return new SafeTree.Result(0, 0, 0, 0, List.of(), List.of(), List.of(e.getMessage()));
                }
                return new SafeTree.Result(0, 0, 0, 0, List.of(), List.of(), List.of());
            }
        };
    }
    static final Map<String, String> settings = new HashMap<>();
    static String failOn = null;
    /** A mount point that umount(8) refuses, forced or not (busy). */
    static String stuck = null;
    /** The crontabs of the fake places ("host:user", "8.5:user"), and the one that refuses an install. */
    static final Map<String, String> crontabs = new HashMap<>();
    static String crontabRefused = null;

    /** Whether the place's allow file lists the user, as crontab(1) checks it: the server's (CronAllow's), or the jail's. */
    static boolean cronAllowed(String v, String user) {
        try {
            Path f = v == null ? CronAllow.allow : jail.resolve("var/cron/allow");
            return Files.isRegularFile(f) && Files.readAllLines(f).contains(user);
        } catch (java.io.IOException e) {
            return false;
        }
    }
    /** When PHP-FPM tests the pool in the jail, the jail's root swaps its pool folder for a link to a server folder. */
    static Path swapPoolFolderTo = null;
    static boolean jailFpm = false, hostFpm = true;
    /** The jail's PHP-FPM processes held still (kill -STOP, until kill -CONT), and whether PHP-FPM was told anything while held. */
    static final Set<String> stopped = new TreeSet<>();
    static boolean fpmWhileHeld = false;

    static Shell.Result ok(String out) { return new Shell.Result(0, out, false, List.of()); }
    static Shell.Result no(String out) { return new Shell.Result(1, out, false, List.of()); }

    static Shell.Result answer(Duration t, Map<String, String> env, String... cmd) {
        String c = String.join(" ", cmd);
        asked.add(c);
        try {
            if (failOn != null && c.startsWith(failOn)) return no("failed on purpose");
            if (c.equals("/usr/sbin/pkg query %n")) return ok("php84\nphp84-mbstring\n");
            if (c.startsWith("/usr/sbin/jls")) return ok("1");
            if (c.equals("/sbin/mount -p")) {
                StringBuilder sb = new StringBuilder();
                for (String m : mounts) sb.append(sources.getOrDefault(m, "src")).append('\t').append(m).append("\tnullfs\trw\t0 0\n");
                return ok(sb.toString());
            }
            if (c.startsWith("/sbin/mount -t nullfs")) {
                String at = cmd[cmd.length - 1];
                if (landElsewhere != null && at.endsWith(landElsewhere)) at = at + "-elsewhere";
                mounts.add(at);
                sources.put(at, cmd[cmd.length - 2]);
                return ok("");
            }
            if (c.startsWith("/sbin/umount") && cmd[cmd.length - 1].equals(stuck)) return no("Device busy");
            if (c.startsWith("/sbin/umount")) { mounts.remove(cmd[cmd.length - 1]); mounts.remove(cmd[cmd.length - 1] + "-elsewhere"); return ok(""); }
            // The jail's users changed inside the jail (jexec pw): its own files, as pw there would.
            if (c.startsWith("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/pw ")) {
                Path r = jail;
                if (cmd[3].equals("groupadd")) Files.writeString(r.resolve("etc/group"), cmd[4] + ":*:" + cmd[6] + ":\n", java.nio.file.StandardOpenOption.APPEND);
                if (cmd[3].equals("useradd")) Files.writeString(r.resolve("etc/passwd"), cmd[4] + ":*:" + cmd[6] + ":" + cmd[8] + ":x:" + cmd[10] + ":" + cmd[12] + "\n", java.nio.file.StandardOpenOption.APPEND);
                if (cmd[3].equals("userdel")) {
                    if (cronAllowed("8.5", cmd[4])) crontabs.remove("8.5:" + cmd[4]);
                    List<String> l = new ArrayList<>(Files.readAllLines(r.resolve("etc/passwd")));
                    l.removeIf(x -> x.startsWith(cmd[4] + ":"));
                    Files.write(r.resolve("etc/passwd"), l);
                }
                return ok("");
            }
            if (c.startsWith("/usr/sbin/jexec daemoxcp_php85 /usr/local/sbin/php-fpm -t")) {
                if (swapPoolFolderTo == null) return ok("test is successful");
                Files.move(jail.resolve("usr/local/etc/php-fpm.d"), root.resolve("aside-fpm.d"));
                Files.createSymbolicLink(jail.resolve("usr/local/etc/php-fpm.d"), swapPoolFolderTo);
                swapPoolFolderTo = null;
                return no("ERROR: the pool refused");
            }
            if (c.startsWith("/usr/sbin/sysrc")) return ok("");
            if (c.startsWith("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm")) {
                // A held PHP-FPM told to stop would never answer (its signal waits for SIGCONT): never while held.
                if (!stopped.isEmpty()) fpmWhileHeld = true;
                String a = cmd[cmd.length - 1];
                if (a.equals("status")) return jailFpm ? ok("running") : no("not running");
                if (a.equals("start") || a.equals("reload")) {
                    jailFpm = true;
                    try (Stream<Path> s = Files.list(jail.resolve("usr/local/etc/php-fpm.d"))) {
                        for (Path p : s.toList()) if (!p.getFileName().toString().startsWith("www"))
                            sockets.add(jail + "/var/run/php-fpm-" + p.getFileName().toString().replace(".conf", "") + ".sock");
                    }
                    return ok("");
                }
                if (a.equals("stop")) { jailFpm = false; return ok(""); }
            }
            if (c.equals("/usr/sbin/service php_fpm status")) return hostFpm ? ok("running") : no("not running");
            if (c.equals("/usr/local/sbin/php-fpm -t")) return ok("");
            if (c.equals("/usr/sbin/service php_fpm reload")) {
                sockets.removeIf(s -> s.startsWith("/var/run/"));
                try (Stream<Path> s = Files.list(pool)) { for (Path p : s.toList()) sockets.add("/var/run/php-fpm-" + p.getFileName().toString().replace(".conf", "") + ".sock"); }
                return ok("");
            }
            if (c.equals("/usr/local/sbin/nginx -t")) return ok("syntax is ok");
            if (c.equals("/usr/sbin/service nginx reload")) return ok("");
            // The jail's processes, as ps -J lists them: its PHP-FPM (a master and a worker) while it runs, and its cron.
            if (c.startsWith("/bin/ps -J daemoxcp_php85 -o pid= -o ")) {
                boolean state = cmd[6].equals("state=");
                StringBuilder sb = new StringBuilder();
                if (jailFpm)
                    for (String[] x : new String[][]{{"4100", "1"}, {"4101", "4100"}})
                        sb.append(x[0]).append(' ').append(state ? (stopped.contains(x[0]) ? "TsJ" : "SsJ") : x[1]).append(" php-fpm\n");
                sb.append("4300 ").append(state ? "SsJ" : "1").append(" cron\n");
                return ok(sb.toString());
            }
            if (c.startsWith("/bin/kill -STOP ")) { stopped.addAll(List.of(cmd).subList(2, cmd.length)); return ok(""); }
            if (c.startsWith("/bin/kill -CONT ")) { List.of(cmd).subList(2, cmd.length).forEach(stopped::remove); return ok(""); }
            if (c.startsWith("/bin/ps")) return ok("");
            return no("not expected: " + c);
        } catch (Exception e) {
            return no(e.toString());
        }
    }

    static String perms(Path p) throws java.io.IOException {
        return java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(p, java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    /** "751" as rwxr-x--x. */
    static java.util.Set<java.nio.file.attribute.PosixFilePermission> octal(String mode) {
        String[] t = {"---", "--x", "-w-", "-wx", "r--", "r-x", "rw-", "rwx"};
        StringBuilder b = new StringBuilder();
        for (char c : mode.toCharArray()) b.append(t[c - '0']);
        return java.nio.file.attribute.PosixFilePermissions.fromString(b.toString());
    }

    static String group(Path p) throws java.io.IOException {
        return Files.readAttributes(p, java.nio.file.attribute.PosixFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS).group().getName();
    }

    static void reset() throws Exception {
        unpin(root);
        if (root != null && Files.exists(root)) try (Stream<Path> s = Files.walk(root)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        root = Files.createTempDirectory("sitephp");
        HandEdits.in(root.resolve("notes"));
        PhpIsolation.scanFolder = root.resolve("php-of-the-server");   // not there: MySQL's move writes nothing in the server's own
        asked.clear(); mounts.clear(); sockets.clear(); settings.clear(); sources.clear(); landElsewhere = null;
        failOn = null; jailFpm = false; hostFpm = true; stopped.clear(); fpmWhileHeld = false;
        sites = Files.createDirectories(root.resolve("home/panel"));
        // As on a server: /home and /home/panel rwxr-xr-x (made here under the umask 077, they would be rwx------, and a
        // jail's folders copied from them would pass a check of the copy with the fault of 30/11 in place).
        for (Path d : List.of(root, root.resolve("home"), sites)) Files.setPosixFilePermissions(d, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        // As CreateVhost makes a new site: public_html, no tmp/ yet (the move makes it, before mounting it).
        Files.createDirectories(sites.resolve(SITE + "/public_html"));
        vhosts = Files.createDirectories(root.resolve("vhosts"));
        pool = Files.createDirectories(root.resolve("php-fpm.d"));
        Files.writeString(root.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n"
                + USER + ":*:1002:1002:" + SiteUser.COMMENT + SITE + ":" + sites.resolve(SITE) + ":/usr/sbin/nologin\n");
        Files.writeString(vhosts.resolve(SITE + ".conf"), "server {\n    server_name " + SITE + ";\n    location ~ \\.php$ {\n        include fastcgi_params;\n"
                + "        fastcgi_pass unix:/var/run/php-fpm-" + USER + ".sock;\n    }\n}\n");
        Files.writeString(pool.resolve(USER + ".conf"), "[" + USER + "]\nlisten = /var/run/php-fpm-" + USER + ".sock\n");
        sockets.add("/var/run/php-fpm-" + USER + ".sock");
        PhpJails.jailsRoot = root.resolve("jails").toString();
        PhpJails.confDir = Files.createDirectories(root.resolve("conf")).toString();
        jail = Files.createDirectories(root.resolve("jails/php85"));
        for (String d : List.of("etc", "usr/local/etc/php-fpm.d", "usr/local/etc/php", "var/run", "var/cron")) Files.createDirectories(jail.resolve(d));
        Files.writeString(jail.resolve("etc/passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\nwww:*:80:80:World Wide Web Owner:/nonexistent:/usr/sbin/nologin\n");
        Files.writeString(jail.resolve("etc/group"), "wheel:*:0:root\nwww:*:80:\n");
        Files.writeString(jail.resolve("etc/rc.conf"), "php_fpm_enable=\"NO\"\n");
        Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php85.conf"), "daemoxcp_php85 {}\n");
        Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab"), "# fstab\n");
    }

    static boolean conf(String s) throws Exception { return Files.readString(vhosts.resolve(SITE + ".conf")).contains("fastcgi_pass unix:" + s + ";"); }
    static String jailSock() { return jail + "/var/run/php-fpm-" + USER + ".sock"; }
    static int index(String prefix) { for (int i = 0; i < asked.size(); i++) if (asked.get(i).startsWith(prefix)) return i; return -1; }
    static int last(String prefix) { for (int i = asked.size() - 1; i >= 0; i--) if (asked.get(i).startsWith(prefix)) return i; return -1; }

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name"))) {
            System.out.println("needs root (on the VM): the jail's files are root's, as the panel writes them");
            System.exit(1);
        }
        if (args.length == 0) {
            // The panel's umask is 077, and a file it writes without giving it its rights comes out rw-------: the checks
            // run in a JVM started with 077, or a file left to the umask would pass here (the suite starts with 022).
            String java = System.getProperty("java.home") + "/bin/java";
            Shell.Result r = Shell.runPanelPart(Duration.ofMinutes(5), null, "/bin/sh", "-c", "umask 077 && exec \"$0\" \"$@\"", java,
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-Ddaemoxcp.by.hand.dir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"), SitePhpTest.class.getName(), "--inside");
            System.out.print(r.output());
            boolean ran = r.output().contains("== 8. In the sources ==");
            if (!ran) System.out.println("  FAILED the checks did not run in a JVM with umask 077 (exit " + r.exitCode() + ")");
            System.exit(ran && r.exitCode() == 0 && r.output().contains("\nALL GREEN") ? 0 : 1);
        }
        System.out.println("== 1. Choices ==");
        check("host, default, a version: choices; anything else not", SitePhp.validChoice("host") && SitePhp.validChoice("default") && SitePhp.validChoice("8.5")
                && !SitePhp.validChoice("8.x") && !SitePhp.validChoice("../8.5") && !SitePhp.validChoice("") && !SitePhp.validChoice(null));
        // The workers a move waits for (SitePhp.waitWorkers): the children of the panel's nginx master only. Until
        // 06/12/2026 every "nginx: worker process" of the machine counted, and another nginx's (the e2e bench's, one in a
        // jail) never ended at the panel's reload: each new site waited the whole 90 seconds.
        PhpJails.Runner keepPs = SitePhp.runner;
        java.util.function.Supplier<String> keepMaster = SitePhp.nginxMaster;
        try {
            String ps = "  100     1 nginx: master process /usr/local/sbin/nginx\n  101   100 nginx: worker process (nginx)\n"
                    + "  102   100 nginx: worker process (nginx)\n  200     1 nginx: master process /usr/local/sbin/nginx -c /var/tmp/bench/nginx.conf\n"
                    + "  201   200 nginx: worker process\n  300   299 nginx: worker process (nginx)\n  400   100 /bin/sh -c nginx: worker process\n"
                    + " 1001   100 awk /nginx: worker process/\n";
            SitePhp.runner = (t, env, cmd) -> String.join(" ", cmd).equals("/bin/ps -ax -o pid= -o ppid= -o command=") ? ok(ps) : no("not expected");
            SitePhp.nginxMaster = () -> "100";
            check("nginx's workers: the children of the panel's master only, never another nginx's (a bench's, a jail's) (" + SitePhp.nginxWorkers() + ")",
                    SitePhp.nginxWorkers().equals(java.util.Set.of("101", "102")));
            SitePhp.nginxMaster = () -> null;
            check("  its master not known (no pid file): none, nothing waited for", SitePhp.nginxWorkers().isEmpty());
        } finally {
            SitePhp.runner = keepPs;
            SitePhp.nginxMaster = keepMaster;
        }

        Path keepSites = SiteUser.sites, keepVhosts = SiteUser.vhosts, keepPool = SiteUser.pool, keepPasswd = SiteUser.passwd, keepV = VirtualHost.vhosts;
        String keepRoot = PhpJails.jailsRoot, keepConf = PhpJails.confDir, keepMysqlDir = MysqlSocket.dir;
        List<String> keepConfDirs = MysqlSocket.confDirs;
        PhpJails.Runner keepJ = PhpJails.runner, keepS = SitePhp.runner;
        MysqlSocket.Runner keepM = MysqlSocket.runner;
        SitePhp.Settings keepSet = SitePhp.settings;
        JailCron.Place keepCron = JailCron.place;
        Path keepVersions = CronManagement.versionsFolder;
        Path keepAllow = CronAllow.allow, keepTabs = CronAllow.tabs, keepCronPasswd = CronAllow.passwd;
        java.util.function.Predicate<String> keepReady = SitePhp.socketReady;
        VirtualHost.Nginx keepNginx = VirtualHost.nginx;
        // nginx's test and reload (SiteConfig, the move) through the same fake: recorded with the rest, never the real one.
        VirtualHost.nginx = new VirtualHost.Nginx() {
            @Override public VirtualHost.Outcome probe() { Shell.Result r = answer(Duration.ofSeconds(30), null, "/usr/local/sbin/nginx", "-t"); return new VirtualHost.Outcome(r.success(), r.output()); }
            @Override public VirtualHost.Outcome reload() { Shell.Result r = answer(Duration.ofMinutes(1), null, "/usr/sbin/service", "nginx", "reload"); return new VirtualHost.Outcome(r.success(), r.output()); }
        };
        List<String> log = new ArrayList<>();
        SiteUser.OsAccess keepOsMain = SiteUser.os;
        try {
            reset();
            SiteUser.os = fakeOs("");
            SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
            PhpJails.runner = SitePhpTest::answer;
            SitePhp.runner = SitePhpTest::answer;
            SitePhp.socketReady = sockets::contains;
            SitePhp.socketWait = Duration.ofMillis(300);
            SitePhp.settings = new SitePhp.Settings() {
                @Override public String get(String k) { return settings.getOrDefault(k, ""); }
                @Override public void set(String k, String v) { settings.put(k, v); }
            };
            // MySQL's socket: already moved (MysqlSocketTest has the move itself), in a folder each reset keeps.
            mroot = Files.createTempDirectory("sitephp-mysql");
            Path mconf = Files.createDirectories(mroot.resolve("conf.d"));
            MysqlSocket.dir = Files.createDirectories(mroot.resolve("run-mysql")).toString();
            Files.writeString(mconf.resolve(MysqlSocket.CONF), MysqlSocket.confText());
            MysqlSocket.confDirs = List.of(mconf.toString());
            MysqlSocket.runner = (t, cmd) -> ok("mysql is running");
            var server = java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.UNIX);
            server.bind(java.net.UnixDomainSocketAddress.of(MysqlSocket.socket()));

            check("a site with no choice is on the host's PHP: " + SitePhp.choice(SITE), SitePhp.choice(SITE).equals("host"));
            check("default means the default version, the host's PHP until the PHP page chooses one: " + SitePhp.effective("default"), SitePhp.effective("default").equals("8.4"));

            System.out.println("\n== 2. Where its PHP runs ==");
            check("the host's socket in nginx: on the host", "".equals(SitePhp.placement(SITE)));
            check("the socket in a jail: " + SitePhp.socket("8.5", USER), SitePhp.socket("8.5", USER).equals(jailSock()));

            // The site's crontab (PHP-JAILS.md stage 5): fake places, each install and removal in the commands asked.
            // As crontab(1): a user its place's allow file does not list is refused ("you are not allowed to use this
            // program", measured on the VM when the order was wrong).
            JailCron.place = new JailCron.Place() {
                @Override public String read(String v, String u) { return crontabs.get((v == null ? "host" : v) + ":" + u); }
                @Override public void install(String v, String u, String t) throws java.io.IOException {
                    String k = (v == null ? "host" : v) + ":" + u;
                    asked.add("crontab install " + k);
                    if (k.equals(crontabRefused)) throw new java.io.IOException("crontab refused it");
                    if (!cronAllowed(v, u)) throw new java.io.IOException("crontab: you (" + u + ") are not allowed to use this program");
                    crontabs.put(k, t);
                }
                @Override public void remove(String v, String u) throws java.io.IOException {
                    String k = (v == null ? "host" : v) + ":" + u;
                    asked.add("crontab remove " + k);
                    if (!cronAllowed(v, u)) throw new java.io.IOException("crontab: you (" + u + ") are not allowed to use this program");
                    crontabs.remove(k);
                }
            };
            CronManagement.versionsFolder = Files.createDirectories(mroot.resolve("cron_backup"));
            // A move writes who may use crontab (CronAllow): this test's own files, never the server's /var/cron/allow.
            CronAllow.allow = mroot.resolve("cron/allow");
            CronAllow.tabs = Files.createDirectories(mroot.resolve("cron/tabs"));
            CronAllow.passwd = Files.writeString(mroot.resolve("passwd"), Files.readString(root.resolve("passwd")));
            crontabs.put("host:" + USER, "0 3 * * * php /home/panel/" + SITE + "/cron.php\n");

            System.out.println("\n== 3. Into PHP 8.5's jail ==");
            String r = SitePhp.place(SITE, "8.5", log::add);
            check("moved: " + r, r == null);
            check("  the user in the jail with the host's UID and GID", Files.readString(jail.resolve("etc/passwd")).contains(USER + ":*:1002:1002:")
                    && Files.readString(jail.resolve("etc/group")).contains(USER + ":*:1002:"));
            Path jHome = jail.resolve(root.resolve("home").toString().substring(1)), jPanel = jail.resolve(sites.toString().substring(1));
            check("  the folders on the way to it as the host's, not root's alone though the panel's umask is 077 (measured on the VM: \"File not found.\"): "
                    + perms(jHome) + " " + perms(jPanel), perms(jHome).equals("rwxr-xr-x") && perms(jPanel).equals("rwxr-xr-x"));
            Path jOwn = jail.resolve(sites.resolve(SITE).toString().substring(1));
            check("  the site's own folder in the jail root:www rwxr-x--x, set on the host before the mounts (a new site's is root's alone until"
                    + " then; measured on the VM 05/12/2026: \"File not found.\" from a new site's PHP until the panel's next start): " + perms(jOwn) + " " + group(jOwn),
                    perms(jOwn).equals("rwxr-x--x") && group(jOwn).equals("www") && index("safetree entry " + SITE + " root:www") >= 0
                            && index("safetree entry " + SITE + " root:www") < index("/sbin/mount -t nullfs -o nosuid"));
            // SITE-JAIL-BOUNDARY.md stage 2: public_html, tmp and site_logs, each on its own, nosuid; never the whole folder.
            String fstab3 = Files.readString(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab"));
            boolean three = true;
            for (String sub : List.of("public_html", "tmp", "site_logs")) {
                Path from = sites.resolve(SITE).resolve(sub);
                three &= mounts.contains(jail + from.toString()) && from.toString().equals(sources.get(jail + from.toString()))
                        && fstab3.contains(from + " " + jail + from + " nullfs rw,nosuid 0 0\n")
                        && asked.contains("/sbin/mount -t nullfs -o nosuid " + from + " " + jail + from);
            }
            check("  its public_html, tmp and site_logs each mounted at the same path, nosuid, and in the jail's fstab", three);
            Path tls = sites.resolve(SITE).resolve("mysql_tls");
            check("  its mysql_tls (its MySQL accounts' certificates) mounted at the same path, read-only and nosuid, and in the fstab",
                    mounts.contains(jail + tls.toString()) && fstab3.contains(tls + " " + jail + tls + " nullfs ro,nosuid 0 0\n")
                            && asked.contains("/sbin/mount -t nullfs -o ro,nosuid " + tls + " " + jail + tls)
                            && Files.isDirectory(tls, java.nio.file.LinkOption.NOFOLLOW_LINKS) && perms(tls).equals("rwxr-x---"));
            check("  never its whole folder (logs/, ssl/, the folder itself stay on the host): these four mounts and no other",
                    !mounts.contains(jail + sites.resolve(SITE).toString()) && !fstab3.contains(sites.resolve(SITE) + " " + jail + sites.resolve(SITE) + " ")
                            && mounts.stream().filter(m -> m.startsWith(jail + sites.resolve(SITE).toString())).count() == 4
                            && fstab3.lines().filter(l -> l.startsWith(sites.resolve(SITE).toString())).count() == 4);
            check("  a new site's tmp/ (none before the move) made, its user's alone, before the mounts",
                    Files.isDirectory(sites.resolve(SITE + "/tmp"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            && index("safetree folder " + SITE + "/tmp") >= 0 && index("safetree tree " + SITE + "/tmp " + USER + ":" + USER) > index("safetree folder " + SITE + "/tmp")
                            && index("safetree entry " + SITE + "/tmp") > index("safetree tree " + SITE + "/tmp")
                            && index("safetree entry " + SITE + "/tmp") < index("/sbin/mount -t nullfs -o nosuid"));
            check("  before the mounts: what only root writes guarded, the site's own logs made",
                    index("safetree guard " + SITE) >= 0 && index("safetree guard " + SITE + "/logs") >= 0 && index("safetree guard " + SITE + "/ssl") >= 0
                            && index("safetree folder " + SITE + "/site_logs") >= 0 && index("safetree link " + SITE + "/logs/php_errors.log ../site_logs/php_errors.log") >= 0
                            && index("safetree folder " + SITE + "/site_logs") < index("/sbin/mount -t nullfs -o nosuid"));
            Path jSiteLogs = jail.resolve(sites.resolve(SITE).toString().substring(1)).resolve("logs");
            check("  in the jail, its logs/ (root and its group, rwxr-x---) with the two links into site_logs/ ("
                    + (Files.isDirectory(jSiteLogs, java.nio.file.LinkOption.NOFOLLOW_LINKS) ? perms(jSiteLogs) : "none") + ")",
                    Files.isDirectory(jSiteLogs, java.nio.file.LinkOption.NOFOLLOW_LINKS) && perms(jSiteLogs).equals("rwxr-x---")
                            && Files.readSymbolicLink(jSiteLogs.resolve("php_errors.log")).toString().equals("../site_logs/php_errors.log")
                            && Files.readSymbolicLink(jSiteLogs.resolve("cron.log")).toString().equals("../site_logs/cron.log")
                            && Files.getAttribute(jSiteLogs, "unix:gid").equals(1002));
            check("  its pool's errors in site_logs/", Files.readString(jail.resolve("usr/local/etc/php-fpm.d/" + USER + ".conf"))
                    .contains("php_admin_value[error_log] = " + sites.resolve(SITE + "/site_logs/php_errors.log")));
            boolean pinned = true;
            String notPinned = "";
            for (Path d = jail.resolve(sites.resolve(SITE + "/public_html").toString().substring(1)); d.startsWith(jail) && !d.equals(jail); d = d.getParent()) {
                Shell.Result f = Shell.run(Duration.ofSeconds(10), "/bin/ls", "-ldo", d.toString());
                if (!f.output().contains("sunlnk")) { pinned = false; notPinned += " " + d; }
            }
            check("  every folder on the way to a mount point pinned (sunlnk): the jail's root cannot swap one" + notPinned, pinned);
            check("  MySQL's socket folder read-only, PHP's default socket there", Files.readString(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab")).contains(MysqlSocket.folder() + " " + jail + MysqlSocket.folder() + " nullfs ro 0 0")
                    && Files.readString(jail.resolve("usr/local/etc/php/zz-daemoxcp-mysql.ini")).contains("mysqli.default_socket = " + MysqlSocket.socket())
                    && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(jail.resolve("usr/local/etc/php/zz-daemoxcp-mysql.ini"))).equals("rw-r--r--"));
            check("  its pool in the jail, PHP-FPM on in the jail's rc.conf", Files.readString(jail.resolve("usr/local/etc/php-fpm.d/" + USER + ".conf")).contains("listen = /var/run/php-fpm-" + USER + ".sock")
                    && asked.stream().anyMatch(a -> a.contains("php_fpm_enable=YES")));
            check("  nginx at the jail's socket", conf(jailSock()));
            check("  the order: the jail's socket, then nginx -t and its reload, then the host's pool removed",
                    index("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm start") < index("/usr/local/sbin/nginx -t")
                            && index("/usr/sbin/service nginx reload") < last("/usr/sbin/service php_fpm reload") && !Files.exists(pool.resolve(USER + ".conf")));
            check("the jail's users and rc.conf changed inside the jail (jexec pw, sysrc -j), never from outside through its files (pw -R, sysrc -f)",
                    asked.stream().noneMatch(a -> a.startsWith("/usr/sbin/pw -R") || a.contains("sysrc -f"))
                            && asked.stream().anyMatch(a -> a.startsWith("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/pw useradd"))
                            && asked.stream().anyMatch(a -> a.equals("/usr/sbin/sysrc -j daemoxcp_php85 php_fpm_enable=YES")));
            check("  its crontab followed it into the jail (installed there, then taken from the server), the old place left after it",
                    crontabs.containsKey("8.5:" + USER) && !crontabs.containsKey("host:" + USER)
                            && index("crontab install 8.5:" + USER) < index("crontab remove host:" + USER));
            check("  the choice saved: " + SitePhp.choice(SITE) + ", and read back from nginx: " + SitePhp.placement(SITE), SitePhp.choice(SITE).equals("8.5") && "8.5".equals(SitePhp.placement(SITE)));
            check("  a copy of nginx's configuration kept, beside nginx's folder and not in it (VhostHistory)",
                    Files.list(vhosts.toAbsolutePath().resolveSibling("vhost-history").resolve(SITE)).anyMatch(p -> p.getFileName().toString().startsWith(SITE + ".conf."))
                            && Files.list(vhosts).noneMatch(p -> p.getFileName().toString().contains(".backup.")));
            asked.clear();
            check("the same again: nothing moved, the choice saved", SitePhp.place(SITE, "8.5", log::add) == null && asked.stream().noneMatch(a -> a.startsWith("/usr/sbin/service nginx")));

            Files.setPosixFilePermissions(jHome, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(jPanel, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            Path jSite = jail.resolve(sites.resolve(SITE + "/public_html").toString().substring(1));
            // Rights the host's folder does not have (rwx------ here): a repair that touched the mounted folder would show.
            Files.setPosixFilePermissions(jSite, java.nio.file.attribute.PosixFilePermissions.fromString("rwx--x--x"));
            List<String> fixed = PhpJails.mountPoints("8.5");
            check("a jail made before the fix (root's alone on the way): the start gives them the host's again: " + fixed,
                    fixed.contains(jHome.toString()) && fixed.contains(jPanel.toString()) && perms(jHome).equals("rwxr-xr-x") && perms(jPanel).equals("rwxr-xr-x"));
            check("  the mount point itself never touched (it is the host's once mounted), and the second time nothing",
                    perms(jSite).equals("rwx--x--x") && !perms(sites.resolve(SITE + "/public_html")).equals("rwx--x--x") && !fixed.contains(jSite.toString())
                            && PhpJails.mountPoints("8.5").isEmpty());



            System.out.println("\n== 3b. A site mounted whole, as before stage 2 of SITE-JAIL-BOUNDARY.md ==");
            // The jail's processes as ps -J -o pid= -o ppid= -o comm= gave them on the VM on 12/12/2026, and some that are not.
            String ps = "37052 1 syslogd\n48820 1 php-fpm\n73862 48820 php-fpm\n73863 48820 php-fpm\n95929 1 cron\n"
                    + "5000 95929 php-fpm\n5001 1 php-fpm-x\nx 1 php-fpm\n5002 1 php-fpm extra\n";
            check("the hold's processes: PHP-FPM's masters (a php-fpm whose parent is none): " + SitePhp.fpmPids(ps, null),
                    SitePhp.fpmPids(ps, null).equals(List.of("48820", "5000")));
            check("  the workers of the masters held, and of them only: " + SitePhp.fpmPids(ps, List.of("48820")),
                    SitePhp.fpmPids(ps, List.of("48820")).equals(List.of("73862", "73863")));
            check("  left still by a panel that stopped (state T, php-fpm only): " + SitePhp.stoppedFpm("48820 TsJ php-fpm\n73862 SJ php-fpm\n100 TJ cron\nT 1 php-fpm\n"),
                    SitePhp.stoppedFpm("48820 TsJ php-fpm\n73862 SJ php-fpm\n100 TJ cron\nT 1 php-fpm\n").equals(List.of("48820")));
            Path fstabFile = Path.of(PhpJails.confDir, "daemoxcp_php85.fstab");
            Path siteDir = sites.resolve(SITE);
            SitePhp.busyPause = Duration.ZERO;
            Path pool3b = jail.resolve("usr/local/etc/php-fpm.d/" + USER + ".conf");
            // As a server of before: the whole folder in the fstab and mounted, the pool writing in logs/.
            Runnable asBefore = () -> {
                try {
                    for (String sub : List.of("public_html", "tmp", "site_logs")) mounts.remove(jail + siteDir.resolve(sub).toString());
                    List<String> lines = new ArrayList<>(Files.readAllLines(fstabFile));
                    lines.removeIf(l -> l.startsWith(siteDir + "/"));
                    lines.add(siteDir + " " + jail + siteDir + " nullfs rw 0 0");
                    Files.write(fstabFile, lines);
                    mounts.add(jail + siteDir.toString());
                    sources.put(jail + siteDir.toString(), siteDir.toString());
                    Files.writeString(pool3b, Files.readString(pool3b).replace("/site_logs/php_errors.log", "/logs/php_errors.log"));
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            };
            asBefore.run();
            check("(the legacy line found: " + SitePhp.legacySites("8.5", Files.readAllLines(fstabFile)) + ")", SitePhp.legacySites("8.5", Files.readAllLines(fstabFile)).equals(List.of(SITE)));
            check("  the three mounts of today are not lines of before", SitePhp.legacySites("8.5", SitePhp.fstabLines("8.5", siteDir)).isEmpty());
            asked.clear();
            jailFpm = true;
            SitePhp.threeMountsAtBoot();
            String after = Files.readString(fstabFile);
            check("  the jail's PHP-FPM held still from the unmount to the three mounts: its master, then its worker, let go before PHP-FPM is told anything",
                    index("/bin/kill -STOP 4100") >= 0 && index("/bin/kill -STOP 4100") < index("/bin/kill -STOP 4101")
                            && index("/bin/kill -STOP 4101") < index("/sbin/umount " + jail + siteDir)
                            && last("/sbin/mount -t nullfs -o nosuid") < index("/bin/kill -CONT 4100 4101")
                            && index("/bin/kill -CONT 4100 4101") < index("/usr/sbin/jexec daemoxcp_php85 /usr/local/sbin/php-fpm -t")
                            && stopped.isEmpty() && !fpmWhileHeld && asked.stream().noneMatch(a -> a.contains("4300")));
            check("at the start: the whole folder unmounted and its line gone", !mounts.contains(jail + siteDir.toString())
                    && !after.contains(siteDir + " " + jail + siteDir + " ") && index("/sbin/umount " + jail + siteDir) >= 0);
            check("  then its three mounts, nosuid, in the fstab", mounts.contains(jail + siteDir.resolve("public_html").toString())
                    && mounts.contains(jail + siteDir.resolve("tmp").toString()) && mounts.contains(jail + siteDir.resolve("site_logs").toString())
                    && after.contains(siteDir.resolve("site_logs") + " " + jail + siteDir.resolve("site_logs") + " nullfs rw,nosuid 0 0"));
            check("  the unmount before the guard, the guard before the mounts", index("/sbin/umount " + jail + siteDir) < index("safetree guard " + SITE + "/logs")
                    && index("safetree guard " + SITE + "/logs") < index("/sbin/mount -t nullfs -o nosuid"));
            check("  its pool writing its errors in site_logs/ again, its jail's PHP-FPM answering", Files.readString(pool3b).contains("/site_logs/php_errors.log")
                    && !Files.readString(pool3b).contains("/logs/php_errors.log") && jailFpm && sockets.contains(jailSock()));
            asked.clear();
            SitePhp.threeMountsAtBoot();
            check("  the second start: nothing asked", asked.stream().noneMatch(a -> a.startsWith("/sbin/") || a.contains("php_fpm") || a.startsWith("/bin/kill")));
            // A busy whole folder: the jail's PHP-FPM stopped, then unmounted.
            asBefore.run();
            stuck = jail + siteDir.toString();
            asked.clear();
            SitePhp.threeMountsAtBoot();
            stuck = null;
            check("a whole folder that will not unmount: left mounted, its line kept, nothing mounted below it, said",
                    mounts.contains(jail + siteDir.toString()) && Files.readString(fstabFile).contains(siteDir + " " + jail + siteDir + " nullfs rw 0 0")
                            && index("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm stop") >= 0 && index("/sbin/umount -f " + jail + siteDir) >= 0
                            && index("/sbin/mount -t nullfs -o nosuid") < 0);
            check("  the jail's PHP-FPM, stopped to unmount it, started again for the jail's sites", jailFpm
                    && asked.lastIndexOf("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm start") > index("/sbin/umount -f " + jail + siteDir));
            check("  busy while held: tried five times, PHP-FPM let go a moment between two, then let go before it is stopped",
                    asked.stream().filter(a -> a.equals("/sbin/umount " + jail + siteDir)).count() == 6
                            && asked.stream().filter(a -> a.equals("/bin/kill -STOP 4100")).count() == 5
                            && asked.stream().filter(a -> a.equals("/bin/kill -CONT 4100 4101")).count() == 5
                            && last("/bin/kill -CONT") < index("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm stop")
                            && !fpmWhileHeld && stopped.isEmpty());
            // A panel that stopped while it held it: the next start lets it go (PhpJails.ensureAtBoot).
            stopped.addAll(List.of("4100", "4101"));
            asked.clear();
            List<String> letGo = SitePhp.letGoHeld("8.5");
            check("a jail's PHP-FPM left still by a panel that stopped: let go at the start (" + letGo + "), nothing the next time",
                    letGo.equals(List.of("4100", "4101")) && asked.contains("/bin/kill -CONT 4100 4101") && stopped.isEmpty() && SitePhp.letGoHeld("8.5").isEmpty());
            SitePhp.threeMountsAtBoot();
            check("  the next start: moved", !mounts.contains(jail + siteDir.toString()) && mounts.contains(jail + siteDir.resolve("tmp").toString()));
            // A mount that lands elsewhere than the pinned path: taken down, the move undone.
            asBefore.run();
            landElsewhere = "/site_logs";
            asked.clear();
            SitePhp.threeMountsAtBoot();
            check("a mount mount -p shows elsewhere than asked: taken back down, the site's mounts undone, said",
                    index("/sbin/umount " + jail + siteDir.resolve("site_logs")) >= 0 && mounts.stream().noneMatch(m -> m.startsWith(jail.toString() + siteDir + "/"))
                            && !Files.readString(fstabFile).contains(siteDir + "/"));
            // Held only from the unmount to the three mounts: the undo (its unmounts, its fstab lines) once it is let go.
            check("  undone once the jail's PHP-FPM was let go: nothing told to PHP-FPM while held, the undo's unmounts after, nothing left held",
                    index("/bin/kill -STOP 4100") >= 0 && last("/bin/kill -CONT 4100 4101") < index("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm")
                            && last("/bin/kill -CONT 4100 4101") < index("/sbin/umount " + jail + siteDir.resolve("public_html"))
                            && !fpmWhileHeld && stopped.isEmpty());
            landElsewhere = null;
            mounts.removeIf(m -> m.endsWith("-elsewhere"));
            // Still mounted whole (its jail was not running at the start), then moved back to the server: all of it out.
            asBefore.run();
            SitePhp.place(SITE, "host", log::add);
            check("a site still mounted whole moved back to the server: the whole folder unmounted, its line of before gone",
                    !mounts.contains(jail + siteDir.toString()) && !Files.readString(fstabFile).contains(siteDir + " "));
            // The jail's PHP-FPM running for other sites: a site that was not mounted whole moves in without holding it.
            jailFpm = true;
            asked.clear();
            SitePhp.place(SITE, "8.5", log::add);
            check("  placed again: its three mounts", mounts.contains(jail + siteDir.resolve("site_logs").toString()) && conf(jailSock()));
            check("  and the jail's PHP-FPM never held for it (only a site mounted whole is moved under its feet)",
                    index("/sbin/mount -t nullfs -o nosuid") >= 0 && asked.stream().noneMatch(a -> a.startsWith("/bin/kill")) && stopped.isEmpty());
            // A site moved into its jail before MYSQL-ACCOUNT-CERTS.md stage 3: three mounts, no mysql_tls. The start adds it.
            Path tlsDir = siteDir.resolve("mysql_tls");
            String tlsAt = jail + tlsDir.toString();
            String tlsLine = tlsDir + " " + tlsAt + " nullfs ro,nosuid 0 0";
            Runnable beforeStage3 = () -> {
                try {
                    mounts.remove(tlsAt);
                    List<String> lines = new ArrayList<>(Files.readAllLines(fstabFile));
                    lines.remove(tlsLine);
                    Files.write(fstabFile, lines);
                    Files.deleteIfExists(tlsDir);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            };
            beforeStage3.run();
            asked.clear();
            SitePhp.mysqlTlsAtBoot();
            check("a site in its jail from before: its mysql_tls made (" + perms(tlsDir) + " " + group(tlsDir) + "), its line in the fstab, mounted"
                    + " read-only and nosuid", perms(tlsDir).equals("rwxr-x---") && Files.readAllLines(fstabFile).contains(tlsLine) && mounts.contains(tlsAt)
                    && tlsDir.toString().equals(sources.get(tlsAt)) && asked.contains("/sbin/mount -t nullfs -o ro,nosuid " + tlsDir + " " + tlsAt)
                    && Integer.valueOf(1002).equals(Files.getAttribute(tlsDir, "unix:gid", java.nio.file.LinkOption.NOFOLLOW_LINKS)));
            check("  its PHP-FPM neither held nor told anything, the other mounts left", asked.stream().noneMatch(a -> a.startsWith("/bin/kill") || a.contains("php_fpm")
                    || a.startsWith("/sbin/umount")) && mounts.contains(jail + siteDir.resolve("public_html").toString()));
            asked.clear();
            SitePhp.mysqlTlsAtBoot();
            check("  the second start: nothing asked but mount -p", asked.stream().noneMatch(a -> a.startsWith("/sbin/") && !a.equals("/sbin/mount -p")));
            beforeStage3.run();
            landElsewhere = "/mysql_tls";
            asked.clear();
            SitePhp.mysqlTlsAtBoot();
            landElsewhere = null;
            check("a mysql_tls mount mount -p shows elsewhere: taken back down, said", index("/sbin/umount " + tlsAt) > index("/sbin/mount -t nullfs -o ro,nosuid")
                    && mounts.stream().noneMatch(m -> m.startsWith(tlsAt)));
            SitePhp.mysqlTlsAtBoot();
            check("  the next start: mounted", mounts.contains(tlsAt) && Files.readAllLines(fstabFile).stream().filter(tlsLine::equals).count() == 1);

            System.out.println("\n== 4. Back to the host ==");
            r = SitePhp.place(SITE, "host", log::add);
            check("its crontab back on the server, before its user left the jail (pw userdel takes a crontab with it)",
                    crontabs.containsKey("host:" + USER) && !crontabs.containsKey("8.5:" + USER)
                            && index("crontab install host:" + USER) < index("/usr/sbin/jexec daemoxcp_php85 /usr/sbin/pw userdel"));
            // Into the jail again, then back with the server refusing the crontab: a copy kept among its versions.
            SitePhp.place(SITE, "8.5", log::add);
            crontabRefused = "host:" + USER;
            r = SitePhp.place(SITE, "host", log::add);
            crontabRefused = null;
            boolean kept;
            try (Stream<Path> vs = Files.exists(CronManagement.versionsFolder.resolve(USER)) ? Files.list(CronManagement.versionsFolder.resolve(USER)) : Stream.empty()) {
                kept = vs.anyMatch(v -> { try { return Files.readString(v).contains("cron.php"); } catch (java.io.IOException e) { return false; } });
            }
            check("its crontab refused on the server: the site moved all the same (" + r + "), a copy of the crontab kept among its versions,"
                    + " and none left in the jail for a user it no longer has (pw userdel could take it: the user still allowed there)",
                    r == null && kept && !crontabs.containsKey("8.5:" + USER));
            crontabs.clear();
            crontabs.put("host:" + USER, "0 3 * * * php /home/panel/" + SITE + "/cron.php\n");
            SitePhp.place(SITE, "8.5", log::add);
            SitePhp.place(SITE, "host", log::add);
            check("moved back: " + r, r == null && conf("/var/run/php-fpm-" + USER + ".sock") && Files.exists(pool.resolve(USER + ".conf")));
            check("  out of the jail: no pool, no mount, no fstab line, no user, its PHP-FPM stopped and off",
                    !Files.exists(jail.resolve("usr/local/etc/php-fpm.d/" + USER + ".conf")) && mounts.stream().noneMatch(m -> m.startsWith(jail + sites.resolve(SITE).toString()))
                            && !Files.readString(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab")).contains(sites.resolve(SITE).toString())
                            && !Files.readString(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab")).contains(sites.resolve(SITE).toString())
                            && !Files.readString(jail.resolve("etc/passwd")).contains(USER) && !jailFpm && asked.stream().anyMatch(a -> a.contains("php_fpm_enable=NO")));

            System.out.println("\n== 5. A failure leaves the site where it was ==");
            for (String[] f : new String[][]{{"nginx -t refusing", "/usr/local/sbin/nginx -t"}, {"nginx's reload failing", "/usr/sbin/service nginx reload"},
                    {"the jail's PHP-FPM refusing the pool", "/usr/sbin/jexec daemoxcp_php85 /usr/local/sbin/php-fpm -t"},
                    {"the folder not mounted", "SITE-MOUNT"}, {"the jail's PHP-FPM not starting", "/usr/sbin/jexec daemoxcp_php85 /usr/sbin/service php_fpm start"}}) {
                reset();
                SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
                PhpJails.jailsRoot = root.resolve("jails").toString();
                // The site's folder is in this reset's temporary folder: its mount command known only now.
                failOn = f[1].equals("SITE-MOUNT") ? "/sbin/mount -t nullfs -o nosuid " + sites.resolve(SITE) : f[1];
                r = SitePhp.place(SITE, "8.5", log::add);
                check(f[0] + ": refused (" + r + "), nginx at the host's socket, the host's pool there, nothing of it left in the jail",
                        r != null && conf("/var/run/php-fpm-" + USER + ".sock") && Files.exists(pool.resolve(USER + ".conf"))
                                && !Files.exists(jail.resolve("usr/local/etc/php-fpm.d/" + USER + ".conf")) && !mounts.contains(jail + sites.resolve(SITE).toString())
                                && !Files.readString(jail.resolve("etc/passwd")).contains(USER) && SitePhp.choice(SITE).equals("host"));
            }
            reset();
            SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
            PhpJails.jailsRoot = root.resolve("jails").toString();
            Files.writeString(jail.resolve("etc/passwd"), USER + ":*:1500:1500:x:/home:/usr/sbin/nologin\n", java.nio.file.StandardOpenOption.APPEND);
            r = SitePhp.place(SITE, "8.5", log::add);
            check("a user of that name in the jail with another UID: refused, left alone (" + r + ")", r != null && r.contains("another UID")
                    && conf("/var/run/php-fpm-" + USER + ".sock") && Files.readString(jail.resolve("etc/passwd")).contains(USER + ":*:1500:"));
            reset();
            SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
            PhpJails.jailsRoot = root.resolve("jails").toString();
            Files.createDirectories(jail.resolve(root.resolve("home").toString().substring(1)));
            Files.createSymbolicLink(jail.resolve(sites.toString().substring(1)), root.resolve("vhosts"));
            r = SitePhp.place(SITE, "8.5", log::add);
            check("a link on the way to the mount point in the jail: refused, nothing mounted, its user out of the jail again (" + r + ")", r != null && r.contains("link")
                    && !mounts.contains(jail + sites.resolve(SITE).toString()) && conf("/var/run/php-fpm-" + USER + ".sock")
                    && !Files.readString(jail.resolve("etc/passwd")).contains(USER) && SitePhp.choice(SITE).equals("host"));
            Files.delete(jail.resolve(sites.toString().substring(1)));
            // A jail whose root left links where the panel writes: the site's pool, and the fixed temporary name of before.
            reset();
            SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
            PhpJails.jailsRoot = root.resolve("jails").toString();
            Path hostFile = Files.writeString(root.resolve("host-secret"), "the host's file\n");
            Path jailPool = jail.resolve("usr/local/etc/php-fpm.d/" + USER + ".conf");
            Files.createSymbolicLink(jailPool, hostFile);
            Files.createSymbolicLink(jailPool.resolveSibling("." + USER + ".conf.tmp"), hostFile);
            r = SitePhp.place(SITE, "8.5", log::add);
            check("links the jail left in the pool's place: the host's file untouched, the pool a file of its own (" + r + ")",
                    r == null && Files.readString(hostFile).equals("the host's file\n") && !Files.isSymbolicLink(jailPool)
                            && Files.isRegularFile(jailPool, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.readString(jailPool).contains("listen ="));
            reset();
            SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
            PhpJails.jailsRoot = root.resolve("jails").toString();
            hostFile = Files.writeString(root.resolve("host-secret"), "the host's file\n");
            Path etc = Files.createDirectories(root.resolve("host-etc"));
            Files.writeString(etc.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n");
            Files.move(jail.resolve("usr/local/etc/php-fpm.d"), root.resolve("aside-fpm.d"));
            Files.createSymbolicLink(jail.resolve("usr/local/etc/php-fpm.d"), etc);
            r = SitePhp.place(SITE, "8.5", log::add);
            check("the jail's pool folder a link to a host folder: refused, nothing written there, the site where it was (" + r + ")",
                    r != null && !Files.exists(etc.resolve(USER + ".conf")) && conf("/var/run/php-fpm-" + USER + ".sock"));
            check("  and the rest undone all the same: no mount, no fstab line, its user out of the jail",
                    !mounts.contains(jail + sites.resolve(SITE).toString()) && !Files.readString(jail.resolve("etc/passwd")).contains(USER)
                            && !Files.readString(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab")).contains(sites.resolve(SITE).toString()));
            Files.delete(jail.resolve("usr/local/etc/php-fpm.d"));
            Files.move(root.resolve("aside-fpm.d"), jail.resolve("usr/local/etc/php-fpm.d"));
            // The pool written, then refused, and the folder swapped for a link before the undoing: the pool cannot be
            // taken away through it, and the rest is undone all the same.
            reset();
            SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
            PhpJails.jailsRoot = root.resolve("jails").toString();
            Path etc2 = Files.createDirectories(root.resolve("host-etc2"));
            Files.writeString(etc2.resolve(USER + ".conf"), "the host's file\n");
            swapPoolFolderTo = etc2;
            r = SitePhp.place(SITE, "8.5", log::add);
            check("the pool folder swapped for a link while the move ran: refused (" + r + "), the server's file untouched, and the rest undone"
                    + " all the same (no mount, no fstab line, the user out of the jail)", r != null && Files.readString(etc2.resolve(USER + ".conf")).equals("the host's file\n")
                    && !mounts.contains(jail + sites.resolve(SITE).toString()) && !Files.readString(jail.resolve("etc/passwd")).contains(USER)
                    && !Files.readString(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab")).contains(sites.resolve(SITE).toString()));
            Files.delete(jail.resolve("usr/local/etc/php-fpm.d"));
            Files.move(root.resolve("aside-fpm.d"), jail.resolve("usr/local/etc/php-fpm.d"));
            asked.clear();
            check("a version with no jail: refused before anything", SitePhp.place(SITE, "8.4", log::add) != null && asked.stream().noneMatch(a -> a.startsWith("/sbin/mount -t")));
            Files.writeString(root.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n");
            check("a site with no user of its own: refused", SitePhp.place(SITE, "8.5", log::add) != null);

            System.out.println("\n== 6. Isolating a site whose PHP is in a jail ==");
            reset();
            SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
            PhpJails.jailsRoot = root.resolve("jails").toString();
            SitePhp.place(SITE, "8.5", log::add);
            SiteUser.OsAccess keepOs = SiteUser.os;
            SiteUser.os = fakeOs("os ");
            try {
                org.json.JSONObject iso = SiteUser.isolate(SITE);
                check("\"isolate\" again (the site page's fix): it stays in the jail, nginx at the jail's socket, no pool written on the host ("
                        + iso.optString("socket") + ")", iso.optBoolean("success") && conf(jailSock()) && !Files.exists(pool.resolve(USER + ".conf"))
                        && iso.optString("socket").equals(jailSock()) && "8.5".equals(SitePhp.placement(SITE)));
                org.json.JSONObject st = SiteUser.stateOf(SITE);
                check("  its state: isolated, its PHP in 8.5's jail (" + st + ")", st.optBoolean("isolated") && st.optString("php").equals("8.5"));
                asked.clear();
                SiteUser.isolateAll();
                check("  every start leaves it alone: nothing asked (upgrade-panel.sh saw the second start isolate it again)", asked.isEmpty());
            } finally {
                SiteUser.os = keepOs;
            }

            System.out.println("\n== 6b. A new site once every site has moved (stage 3) ==");
            reset();
            SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
            PhpJails.jailsRoot = root.resolve("jails").toString();
            Files.delete(pool.resolve(USER + ".conf"));
            Files.writeString(vhosts.resolve(SITE + ".conf"), Files.readString(vhosts.resolve(SITE + ".conf")).replace("/var/run/php-fpm-" + USER + ".sock", SiteUser.SHARED_SOCKET));
            check("a configuration as a new site's is born, at the shared socket: on the host's PHP", "".equals(SitePhp.placement(SITE)));
            settings.put("php_sites_in_jails", "1");
            settings.put("php_default_version", "8.5");
            SiteUser.OsAccess keepOs2 = SiteUser.os;
            SiteUser.os = fakeOs("os ");
            try {
                org.json.JSONObject iso = SiteUser.isolate(SITE);
                check("isolated as a new site is: straight into the default version's jail, no pool on the host (" + iso.optString("socket") + ")",
                        iso.optBoolean("success") && conf(jailSock()) && !Files.exists(pool.resolve(USER + ".conf")) && "8.5".equals(SitePhp.placement(SITE))
                                && SitePhp.choice(SITE).equals("default"));
                Path jSite6 = jail.resolve(sites.resolve(SITE).toString().substring(1));
                check("  its folder in the jail root:www rwxr-x--x at once, as the host's ends up (its PHP gets in): " + perms(jSite6) + " " + group(jSite6),
                        perms(jSite6).equals("rwxr-x--x") && group(jSite6).equals("www"));
                check("  the host's PHP-FPM not asked (it is off)", asked.stream().noneMatch(a -> a.contains("os /usr/local/sbin/php-fpm") || a.equals("/usr/sbin/service php_fpm reload")));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> opts = (List<Map<String, Object>>) SitePhp.state(SITE).get("options");
                check("  its page no longer offers the host's PHP: " + opts, opts.stream().noneMatch(o -> "host".equals(o.get("value"))));
                asked.clear();
                String hr = SitePhp.place(SITE, "host", log::add);
                check("  a request for the host's PHP all the same: refused where the move happens, the site left in its jail (" + hr + ")",
                        hr != null && hr.contains("way back") && conf(jailSock()) && !Files.exists(pool.resolve(USER + ".conf"))
                                && "8.5".equals(SitePhp.placement(SITE)) && SitePhp.choice(SITE).equals("default")
                                && asked.stream().noneMatch(a -> a.startsWith("/usr/sbin/service nginx")));
            } finally {
                SiteUser.os = keepOs2;
                settings.clear();
            }

            System.out.println("\n== 6c. No MySQL on the server (stage 7: the console installs nginx first) ==");
            reset();
            SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
            PhpJails.jailsRoot = root.resolve("jails").toString();
            List<String> confDirsNow = MysqlSocket.confDirs, cnfsNow = MysqlSocket.myCnfs;
            MysqlSocket.confDirs = List.of(root.resolve("no-mysql-here").toString());
            MysqlSocket.myCnfs = List.of(root.resolve("no-mysql-here/my.cnf").toString());
            String fstabBefore = Files.isRegularFile(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab")) ? Files.readString(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab")) : "";
            r = SitePhp.place(SITE, "8.5", log::add);
            String fstabNow = Files.readString(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab"));
            check("MySQL not installed: the site goes into the jail all the same (" + r + "), without MySQL's folder", r == null && "8.5".equals(SitePhp.placement(SITE))
                    && (!fstabNow.contains(MysqlSocket.folder() + " ") || fstabBefore.contains(MysqlSocket.folder() + " ")));
            MysqlSocket.confDirs = confDirsNow;
            MysqlSocket.myCnfs = cnfsNow;
            asked.clear();
            r = SitePhp.mysqlToJails(log::add);
            check("  MySQL installed then (the console's next step): its folder mounted in the jail that holds the site (" + r + ")", r == null
                    && Files.readString(Path.of(PhpJails.confDir, "daemoxcp_php85.fstab")).contains(MysqlSocket.folder() + " " + jail + MysqlSocket.folder() + " nullfs ro 0 0")
                    && Files.readString(jail.resolve("usr/local/etc/php/zz-daemoxcp-mysql.ini")).contains("mysqli.default_socket = " + MysqlSocket.socket()));
            SitePhp.place(SITE, "host", log::add);
            // A new server: MySQL installed from the console before any site is in a jail. Its socket moves now, at its
            // installation, not when the first site goes into a jail.
            Path sockConf = MysqlSocket.conf();
            String sockText = Files.readString(sockConf);
            Files.delete(sockConf);
            List<String> mysqlAsked = new ArrayList<>();
            MysqlSocket.Runner mysqlNow = MysqlSocket.runner;
            MysqlSocket.runner = (t, cmd) -> { mysqlAsked.add(String.join(" ", cmd)); return ok("mysql is running"); };
            r = SitePhp.mysqlToJails(log::add);
            MysqlSocket.runner = mysqlNow;
            check("MySQL just installed, no site in a jail yet: its socket moved all the same (" + r + ")", r == null && MysqlSocket.moved()
                    && mysqlAsked.contains("/usr/sbin/service mysql-server restart"));
            Files.writeString(sockConf, sockText);

            System.out.println("\n== 7. A site deleted ==");
            reset();
            SiteUser.sites = sites; SiteUser.vhosts = vhosts; SiteUser.pool = pool; SiteUser.passwd = root.resolve("passwd"); VirtualHost.vhosts = vhosts;
            PhpJails.jailsRoot = root.resolve("jails").toString();
            SitePhp.place(SITE, "8.5", log::add);
            Path jailAllow = jail.resolve("var/cron/allow");
            boolean allowedInJail = Files.readAllLines(jailAllow).contains(USER);
            Files.delete(vhosts.resolve(SITE + ".conf"));
            String forgot = SitePhp.forget(SITE);
            check("after its nginx configuration went: out of the jail, its choice forgotten",
                    !Files.exists(jail.resolve("usr/local/etc/php-fpm.d/" + USER + ".conf")) && !mounts.contains(jail + sites.resolve(SITE).toString())
                            && !Files.readString(jail.resolve("etc/passwd")).contains(USER) && SitePhp.choice(SITE).equals("host"));
            check("  the jail's cron allow file written again without it (it was in it while the site ran there)", allowedInJail
                    && !Files.readAllLines(jailAllow).contains(USER) && Files.readAllLines(jailAllow).contains("root"));
            if (!Files.readAllLines(jailAllow).contains("root") || Files.readAllLines(jailAllow).contains(USER)) System.out.println(forgot + Files.readString(jailAllow));
            server.close();
        } finally {
            SiteUser.sites = keepSites; SiteUser.vhosts = keepVhosts; SiteUser.pool = keepPool; SiteUser.passwd = keepPasswd; VirtualHost.vhosts = keepV;
            PhpJails.jailsRoot = keepRoot; PhpJails.confDir = keepConf; PhpJails.runner = keepJ; SitePhp.runner = keepS; SitePhp.settings = keepSet;
            VirtualHost.nginx = keepNginx;
            SitePhp.socketReady = keepReady; MysqlSocket.runner = keepM; MysqlSocket.dir = keepMysqlDir; MysqlSocket.confDirs = keepConfDirs;
            JailCron.place = keepCron; CronManagement.versionsFolder = keepVersions;
            CronAllow.allow = keepAllow; CronAllow.tabs = keepTabs; CronAllow.passwd = keepCronPasswd;
            SiteUser.os = keepOsMain;
            unpin(root);
            for (Path d : new Path[]{root, mroot})
                if (d != null && Files.exists(d)) try (Stream<Path> s = Files.walk(d)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }

        System.out.println("\n== 8. In the sources ==");
        String iso = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteUser.java"));
        check("isolating a site in a jail keeps it there: the jail looked at before the host's pool is written",
                iso.indexOf("SitePhp.placement(domain)") > 0 && iso.indexOf("SitePhp.placement(domain)") < iso.indexOf("writeAtomically(filePool, poolFor(domain, name,"));
        check("a deleted site leaves its jail", Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/VirtualHost.java")).contains("SitePhp.forget(vhost);"));
        check("the root part takes a choice only with its shape", Files.readString(Path.of("src/main/java/org/daemoxcp/web/webserver/RootGate.java"))
                .contains("Map.entry(\"phpChoice\", shape(\"host|default|[0-9]\\\\.[0-9]{1,2}\"))"));
        check("nginx's workers of before waited for before the old place goes", Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SitePhp.java"))
                .matches("(?s).*waitWorkers\\(before, log\\);.*if \\(from\\.isEmpty\\(\\)\\) leaveHost.*"));

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
