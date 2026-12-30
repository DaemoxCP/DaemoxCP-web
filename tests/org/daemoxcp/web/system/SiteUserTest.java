package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * One system user per site (SiteUser), in a temporary folder with a fake system:
 *  - the name from the domain (lowercase, "_", 24 characters, a letter at the start, a number if taken);
 *  - /etc/passwd read without tripping over broken lines;
 *  - the PHP socket read and changed in the nginx configuration, every fastcgi_pass;
 *  - the pool: runs as the user, its own socket, its own temporary folder and logs;
 *  - isolate(): the order of the steps (user, pool tested and loaded, nginx -t, owners, reload),
 *    and when php-fpm or nginx refuse, the site stays as it was: pool removed, configuration
 *    put back, no chown;
 *  - done again, it recreates nothing; a user with the same name but another comment is not touched;
 *  - the state, the pool removed when the site is deleted (the file manager's files: SiteFilesTest).
 */
public class SiteUserTest {

    private static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The fake system: records the commands, creates the users in a fake passwd, changes the owners. */
    static final class Fake implements SiteUser.OsAccess {
        final List<String> commands = new ArrayList<>();
        final Map<Path, String> owners = new HashMap<>();
        boolean phpFpmOk = true, nginxOk = true, socketOk = true, reloadNginxOk = true, userdelOk = true;
        /** pw saying it removed the user while its line stays (a passwd written back by another at the same moment). */
        boolean userdelKeeps = false;
        /** pw refusing without a word. */
        boolean userdelQuiet = false;
        /** SafeTree failing to close a kept folder (its flags, a file root cannot change). */
        boolean entryFails = false;
        Path passwd;
        int uid = 2000;

        @Override public SiteUser.Outcome run(String... c) {
            String line = String.join(" ", c);
            commands.add(line);
            try {
                if (c[0].endsWith("/pw") && c[1].equals("useradd")) {
                    String name = c[3], comment = c[5], homeDir = c[7];
                    Files.writeString(passwd, Files.readString(passwd) + name + ":*:" + uid + ":" + uid + ":" + comment + ":" + homeDir
                            + ":/usr/sbin/nologin\n");
                    uid++;
                    return new SiteUser.Outcome(true, "");
                }
                if (c[0].endsWith("/pw") && c[1].equals("userdel")) {
                    if (!userdelOk) return new SiteUser.Outcome(false, userdelQuiet ? "" : "pw: user busy");
                    if (userdelKeeps) return new SiteUser.Outcome(true, "");
                    StringBuilder kept = new StringBuilder();
                    for (String l : Files.readString(passwd).split("\n", -1))
                        if (!l.startsWith(c[3] + ":")) kept.append(l).append(l.isEmpty() ? "" : "\n");
                    Files.writeString(passwd, kept.toString());
                    return new SiteUser.Outcome(true, "");
                }
                if (c[0].endsWith("/pkill")) return new SiteUser.Outcome(false, "");   // nothing to stop: pkill's 1
                if (c[0].endsWith("php-fpm")) return new SiteUser.Outcome(phpFpmOk, phpFpmOk ? "test is successful" : "ERROR: [pool x] invalid");
                if (c[0].endsWith("/nginx")) return new SiteUser.Outcome(nginxOk, nginxOk ? "test is successful" : "emerg: invalid socket");
                if (line.endsWith("nginx reload")) return new SiteUser.Outcome(reloadNginxOk, reloadNginxOk ? "" : "nginx not running");
            } catch (Exception e) {
                return new SiteUser.Outcome(false, e.getMessage());
            }
            return new SiteUser.Outcome(true, "");
        }
        /** SafeTree's steps as lines: "safetree <what> <path> <owner or -> <mode or ->"; a folder is really made. */
        @Override public SafeTree.Result files(String what, List<String> names, String owner, String mode) {
            Path p = SiteUser.sites.resolve(String.join("/", names));
            commands.add("safetree " + what + " " + p + " " + (owner == null ? "-" : owner) + " " + (mode == null ? "-" : mode));
            if (entryFails && what.equals("entry")) return new SafeTree.Result(0, 0, 0, 0, List.of(), List.of(), List.of("the test's refusal"));
            try {
                if (what.equals("folder")) Files.createDirectories(p);
            } catch (Exception e) {
                return new SafeTree.Result(0, 0, 0, 0, List.of(), List.of(), List.of(p + ": " + e.getMessage()));
            }
            if (owner != null && !what.equals("folder") && !what.equals("file")) owners.put(p, owner.split(":")[0]);
            return new SafeTree.Result(0, 0, 0, 0, List.of(), List.of(), List.of());
        }
        @Override public boolean socketReady(String path) { return socketOk; }
        @Override public Optional<String> owner(Path p) { return Optional.of(owners.getOrDefault(p, "root")); }

        long count(String start) { return commands.stream().filter(x -> x.contains(start)).count(); }
        int position(String piece) {
            for (int i = 0; i < commands.size(); i++) if (commands.get(i).contains(piece)) return i;
            return -1;
        }
    }

    static final String CONF = String.join("\n",
            "server {",
            "    listen 443 ssl;",
            "    server_name example.it www.example.it;",
            "    root /home/panel/example.it/public_html;",
            "    location ~ \\.php$ {",
            "        fastcgi_split_path_info ^(.+\\.php)(/.+)$;",
            "        fastcgi_pass unix:/var/run/php-fpm.sock;",
            "        fastcgi_param SCRIPT_FILENAME $document_root$fastcgi_script_name;",
            "    }",
            "    location /api/ {",
            "      fastcgi_pass  unix:/var/run/php-fpm.sock;",
            "    }",
            "}", "");

    static Path root;
    static Fake fake;

    static void prepare() throws Exception {
        root = Files.createTempDirectory("site-user");
        Path vh = Files.createDirectories(root.resolve("vhosts"));
        Path sites = Files.createDirectories(root.resolve("sites"));
        Path pool = Files.createDirectories(root.resolve("php-fpm.d"));
        Path passwd = root.resolve("passwd");
        Files.writeString(passwd, "# $FreeBSD$\nroot:*:0:0:Charlie &:/root:/bin/sh\nwww:*:80:80:World Wide Web Owner:/nonexistent:/usr/sbin/nologin\n"
                + "broken line without colons\nexample_it:*:1001:1001:Mario, a real user:/home/mario:/bin/sh\n");
        VirtualHost.vhosts = vh;
        VirtualHost.sites = sites;
        SiteUser.vhosts = vh;
        SiteUser.sites = sites;
        SiteUser.pool = pool;
        SiteUser.passwd = passwd;
        SiteUser.socketFolder = "/var/run";
        // The isolation updates who may use crontab: the test's own folder and passwd, never the system's.
        Path cron = Files.createDirectories(root.resolve("cron"));
        CronAllow.allow = cron.resolve("allow");
        CronAllow.tabs = Files.createDirectories(cron.resolve("tabs"));
        CronAllow.passwd = passwd;
        // Never the system's pf: only the crontab list, in the test's folder.
        SiteUser.afterNewUser = CronAllow::ensure;
        fake = new Fake();
        fake.passwd = passwd;
        SiteUser.os = fake;
        // nginx's test and reload (SiteConfig, the isolation's last step) through the same fake: recorded, never the real one.
        VirtualHost.nginx = new VirtualHost.Nginx() {
            @Override public VirtualHost.Outcome probe() { SiteUser.Outcome o = fake.run("/usr/local/sbin/nginx", "-t"); return new VirtualHost.Outcome(o.ok(), o.output()); }
            @Override public VirtualHost.Outcome reload() { SiteUser.Outcome o = fake.run("/usr/sbin/service", "nginx", "reload"); return new VirtualHost.Outcome(o.ok(), o.output()); }
        };
        for (String d : new String[] { "example.it", "other.example.com" }) {
            Files.writeString(vh.resolve(d + ".conf"), CONF.replace("example.it", d));
            for (String sub : new String[] { "public_html", "errors", "logs", "ssl" }) Files.createDirectories(sites.resolve(d).resolve(sub));
        }
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");

        System.out.println("\n== The user's name ==");
        Set<String> taken = Set.of("example_it", "example_it_2");
        check("example.it -> example_it", SiteUser.nameForDomain("example.it", n -> false).equals("example_it"));
        check("hyphens and capitals: My-Site.IT -> my_site_it", SiteUser.nameForDomain("My-Site.IT", n -> false).equals("my_site_it"));
        check("starts with a digit: 1site.com -> s_1site_com", SiteUser.nameForDomain("1site.com", n -> false).equals("s_1site_com"));
        String slow = SiteUser.nameForDomain("this-is-a-very-very-long-domain-name.example.it", n -> false);
        check("at most 24 characters, no _ at the end: " + slow, slow.length() <= 24 && !slow.endsWith("_") && SiteUser.validUserName(slow));
        check("taken: a number at the end -> example_it_3", SiteUser.nameForDomain("example.it", taken::contains).equals("example_it_3"));
        check("valid and invalid names", SiteUser.validUserName("example_it") && !SiteUser.validUserName("1abc")
                && !SiteUser.validUserName("a;b") && !SiteUser.validUserName("Abc"));

        System.out.println("\n== /etc/passwd ==");
        List<SiteUser.User> u = SiteUser.readPasswd("# comment\nroot:*:0:0:Charlie &:/root:/bin/sh\nbroken\nx:*:abc:1:c:/h:/s\nsite_it:*:2001:2001:Panel site site.it:/home/panel/site.it:/usr/sbin/nologin\n");
        check("two users: broken lines and comments are left out", u.size() == 2 && u.get(1).name().equals("site_it")
                && u.get(1).comment().equals("Panel site site.it") && u.get(1).uid() == 2001);
        // Not read is never "no user" (MAIL-PARITY.md stage 6): until 18/12/2026 the sites' limits and pf's rules for them
        // were taken away when /etc/passwd could not be read.
        Path keepPasswd = SiteUser.passwd;
        Path unreadable = Files.createTempDirectory("siteuser-passwd");
        try {
            SiteUser.passwd = unreadable;
            check("/etc/passwd not read: no list (null), never an empty one", SiteUser.allUsers() == null);
        } finally {
            SiteUser.passwd = keepPasswd;
            Files.deleteIfExists(unreadable);
        }

        System.out.println("\n== Whose site an account is: name, comment AND home directory (F25, F61) ==");
        Path keepSites = SiteUser.sites;
        SiteUser.sites = Path.of("/home/panel");
        try {
            check("the panel's account: name, comment and home: site.it",
                    "site.it".equals(SiteUser.siteOf("site_it", "Panel site site.it", "/home/panel/site.it")));
            check("another site's account that changed its full name (chpass) to site.it's: not site.it's, nor its own",
                    SiteUser.siteOf("blog_it", "Panel site site.it", "/home/panel/blog.it") == null);
            check("a person who wrote the comment in their full name: not a site's (home elsewhere)",
                    SiteUser.siteOf("mario", "Panel site site.it", "/home/mario") == null);
            check("the home under another site's folder, or deeper: not the site's",
                    SiteUser.siteOf("site_it", "Panel site site.it", "/home/panel/site.it/public_html") == null
                            && SiteUser.siteOf("site_it", "Panel site site.it", "/home/panel/site.it/") == null);
            check("the panel's own users, even with the comment and the home: never a site's",
                    SiteUser.siteOf(PanelSeparation.USER, "Panel site site.it", "/home/panel/site.it") == null
                            && SiteUser.siteOf(WorkPart.USER, "Panel site site.it", "/home/panel/site.it") == null);
            check("a name the panel does not give, a domain it does not accept, no domain: null",
                    SiteUser.siteOf("Bad;Name", "Panel site site.it", "/home/panel/site.it") == null
                            && SiteUser.siteOf("site_it", "Panel site ../etc", "/home/panel/../etc") == null
                            && SiteUser.siteOf("site_it", "Panel site ", "/home/panel/") == null
                            && SiteUser.siteOf("site_it", null, "/home/panel/site.it") == null);
            check("homeInSites: the sites' folder and below it, not a folder whose name only starts the same",
                    SiteUser.homeInSites("/home/panel/site.it") && SiteUser.homeInSites("/home/panel")
                            && !SiteUser.homeInSites("/home/panels/x") && !SiteUser.homeInSites("/home/mario") && !SiteUser.homeInSites(null));
        } finally {
            SiteUser.sites = keepSites;
        }

        System.out.println("\n== The socket in the nginx configuration ==");
        check("read: /var/run/php-fpm.sock", "/var/run/php-fpm.sock".equals(SiteUser.socketInConf(CONF)));
        check("without fastcgi_pass: null", SiteUser.socketInConf("server { }") == null);
        // The location block compacted on one line: the panel does not write it that way, but a
        // configuration edited by hand does. Before, it did not match, and so the site showed
        // as "without PHP" and stayed on the shared pool while looking as if it were fine.
        String compact = "server {\n    location ~ \\.php$ { include fastcgi_params; "
                + "fastcgi_pass unix:/var/run/php-fpm.sock; }\n}\n";
        check("location compacted on one line: the socket is read",
                "/var/run/php-fpm.sock".equals(SiteUser.socketInConf(compact)));
        check("right after a brace: it is read",
                "/a.sock".equals(SiteUser.socketInConf("server {\n  location ~ x { fastcgi_pass unix:/a.sock; }\n}\n")));
        // What must NOT match: '#' is not a statement boundary.
        check("a commented-out line does not count",
                SiteUser.socketInConf("server {\n    # fastcgi_pass unix:/old.sock;\n}\n") == null);

        prepare();

        System.out.println("\n== The pool ==");
        String pool = SiteUser.poolText("example_it_2", "example.it");
        check("runs as the user, its own socket, www:www 660", pool.contains("[example_it_2]") && pool.contains("user = example_it_2")
                && pool.contains("group = example_it_2") && pool.contains("listen = /var/run/php-fpm-example_it_2.sock")
                && pool.contains("listen.owner = www") && pool.contains("listen.mode = 0660"));
        check("the site's temporary folder, sessions and logs", pool.contains("upload_tmp_dir] = " + SiteUser.sites.resolve("example.it/tmp"))
                && pool.contains("session.save_path] = " + SiteUser.sites.resolve("example.it/tmp"))
                && pool.contains("error_log] = " + SiteUser.sites.resolve("example.it/site_logs/php_errors.log")));
        // The site's limits (28/11/2026, security review, group C).
        check("its limits: a request ends after 300 s, only .php runs, its own folder only, the session cookie over HTTPS only",
                pool.contains("request_terminate_timeout = 300s\n") && pool.contains("security.limit_extensions = .php\n")
                        && pool.contains("php_admin_value[open_basedir] = " + SiteUser.sites.resolve("example.it") + "/\n")
                        && pool.contains("php_admin_flag[session.cookie_secure] = on\n"));
        check("  a pool written today needs nothing more", SiteUser.withLimits(pool, SiteUser.sites.resolve("example.it")).equals(pool));
        String oldPool = pool.replace(SiteUser.POOL_LIMITS, "").replace(SiteUser.phpLimits(SiteUser.sites.resolve("example.it")), "");
        String upgraded = SiteUser.withLimits(oldPool, SiteUser.sites.resolve("example.it"));
        check("a pool written before: the four limits added at its end, under a note", upgraded.startsWith(oldPool)
                && upgraded.contains("; Added by the panel at its start (28/11/2026): the site's limits\nrequest_terminate_timeout = 300s\n")
                && upgraded.contains("security.limit_extensions = .php\n") && upgraded.contains("php_admin_value[open_basedir] = ")
                && upgraded.contains("php_admin_flag[session.cookie_secure] = on\n"));
        check("  and only once", SiteUser.withLimits(upgraded, SiteUser.sites.resolve("example.it")).equals(upgraded));
        // SITE-JAIL-BOUNDARY.md stage 2: the errors of a pool written before go to site_logs/ (logs/ is root's, out of
        // the jails).
        String logsBefore = pool.replace("/site_logs/php_errors.log", "/logs/php_errors.log");
        String movedPool = SiteUser.withLimits(logsBefore, SiteUser.sites.resolve("example.it"));
        check("a pool written before with its errors in logs/: moved to site_logs/, nothing else changed", movedPool.equals(pool));
        check("  another site's error_log line left alone", SiteUser.withSiteLogs(logsBefore, SiteUser.sites.resolve("other.it")).equals(logsBefore));
        check("  an error_log the owner chose left alone", SiteUser.withSiteLogs(pool.replace(
                SiteUser.sites.resolve("example.it/site_logs/php_errors.log").toString(), "/var/log/mine.log"), SiteUser.sites.resolve("example.it"))
                .contains("error_log] = /var/log/mine.log"));
        check("  a pool with its own open_basedir (the owner's) keeps it", SiteUser.withLimits(oldPool + "php_admin_value[open_basedir] = /x/\n",
                SiteUser.sites.resolve("example.it")).split("open_basedir", -1).length == 2);

        System.out.println("\n== Isolating a site ==");
        JSONObject r = SiteUser.isolate("example.it");
        check("succeeded: " + r.optString("error"), r.optBoolean("success"));
        check("the real user 'example_it' (different comment) is not touched: the site becomes example_it_2", "example_it_2".equals(r.optString("user")));
        String passwd = Files.readString(SiteUser.passwd);
        check("user created with nologin, without a password, home in the site's folder",
                fake.commands.get(0).equals("/usr/sbin/pw useradd -n example_it_2 -c Panel site example.it -d " + SiteUser.sites.resolve("example.it")
                        + " -s /usr/sbin/nologin -w no") && passwd.contains("example_it:*:1001:1001:Mario"));
        check("the order: user, php-fpm -t, php-fpm reload, nginx -t, owners, nginx reload",
                fake.position("pw useradd") < fake.position("php-fpm -t")
                && fake.position("php-fpm -t") < fake.position("php_fpm reload")
                && fake.position("php_fpm reload") < fake.position("nginx -t")
                && fake.position("nginx -t") < fake.position("safetree ")
                && fake.position("safetree ") < fake.position("nginx reload"));
        Path filePool = SiteUser.pool.resolve("example_it_2.conf");
        check("the pool written in php-fpm.d", Files.isRegularFile(filePool) && Files.readString(filePool).contains("[example_it_2]"));
        String conf = Files.readString(SiteUser.vhosts.resolve("example.it.conf"));
        check("nginx sends PHP to the site's socket", conf.contains("fastcgi_pass unix:/var/run/php-fpm-example_it_2.sock;") && !conf.contains("php-fpm.sock;"));
        boolean copy;
        // The copy beside nginx's folder, never in it (VhostHistory, since 01/12/2026).
        Path history = SiteUser.vhosts.toAbsolutePath().resolveSibling("vhost-history").resolve("example.it");
        try (Stream<Path> st = Files.list(history)) { copy = st.anyMatch(p -> p.getFileName().toString().startsWith("example.it.conf.")); }
        try (Stream<Path> st = Files.list(SiteUser.vhosts)) { copy &= st.noneMatch(p -> p.getFileName().toString().contains(".backup.")); }
        check("the previous configuration saved next to it", copy);
        String homeDir = SiteUser.sites.resolve("example.it").toString();
        check("the site's root folder: root:www 751, not the site user's and not 750",
                fake.commands.contains("safetree entry " + homeDir + " root:www 751")
                && fake.commands.stream().noneMatch(c -> c.startsWith("safetree entry " + homeDir + " example_it_2")));
        // Never chown -R or chmod -R (they act on every hard link, measured on the VM 28/11/2026), and never a command
        // with full paths (a folder swapped for a link in between, 01/12/2026): SafeTree, by name inside open folders.
        check("public_html and errors: user:www through SafeTree, nothing for others",
                fake.commands.contains("safetree tree " + homeDir + "/public_html example_it_2:www u+rwX,g+rX,g-w,o-rwx")
                && fake.commands.contains("safetree tree " + homeDir + "/errors example_it_2:www u+rwX,g+rX,g-w,o-rwx"));
        check("no find, chown or chmod command on the site's folders any more",
                fake.commands.stream().noneMatch(c -> c.startsWith("/usr/bin/find") || c.startsWith("/usr/sbin/chown") || c.startsWith("/bin/chmod")));
        check("tmp created, owned by the user, 700", Files.isDirectory(Path.of(homeDir, "tmp"))
                && fake.commands.contains("safetree folder " + homeDir + "/tmp - -")
                && fake.commands.contains("safetree tree " + homeDir + "/tmp example_it_2:example_it_2 -")
                && fake.commands.contains("safetree entry " + homeDir + "/tmp - 700"));
        check("logs root:user (nginx's), and its php_errors.log and cron.log links into site_logs/",
                fake.commands.contains("safetree tree " + homeDir + "/logs root:example_it_2 u+rwX,g+rX,g-w,o-rwx")
                && fake.commands.contains("safetree link " + homeDir + "/logs/php_errors.log ../site_logs/php_errors.log -")
                && fake.commands.contains("safetree link " + homeDir + "/logs/cron.log ../site_logs/cron.log -")
                && fake.commands.stream().noneMatch(c -> c.startsWith("safetree file " + homeDir + "/logs/")));
        check("  logs/ itself 751, after its files got their rights: nginx's workers open the logs again after the night's rotation",
                fake.position("safetree entry " + homeDir + "/logs root:example_it_2 751") > fake.position("safetree tree " + homeDir + "/logs root:example_it_2 u+rwX,g+rX,g-w,o-rwx"));
        check("site_logs the user's (750), php_errors.log and cron.log made inside it and owned by the user (640)",
                fake.commands.contains("safetree folder " + homeDir + "/site_logs - -")
                && fake.commands.contains("safetree tree " + homeDir + "/site_logs example_it_2:example_it_2 u+rwX,g+rX,g-w,o-rwx")
                && fake.commands.contains("safetree file " + homeDir + "/site_logs/php_errors.log - -")
                && fake.commands.contains("safetree entry " + homeDir + "/site_logs/php_errors.log example_it_2:example_it_2 640")
                && fake.commands.contains("safetree file " + homeDir + "/site_logs/cron.log - -")
                && fake.commands.contains("safetree entry " + homeDir + "/site_logs/cron.log example_it_2:example_it_2 640"));
        check("  site_logs guarded first (a link or FIFO where a log goes removed), then its logs made",
                fake.commands.contains("safetree guard " + homeDir + "/site_logs - -")
                && fake.position("safetree guard " + homeDir + "/site_logs") < fake.position("safetree file " + homeDir + "/site_logs/php_errors.log"));
        check("  the site_logs files made before their links", fake.position("safetree file " + homeDir + "/site_logs/cron.log")
                < fake.position("safetree link " + homeDir + "/logs/cron.log"));
        check("first the guard: the site's folder, logs and ssl, before the folders inside get their owners",
                fake.commands.contains("safetree guard " + homeDir + " - -") && fake.commands.contains("safetree guard " + homeDir + "/logs - -")
                && fake.commands.contains("safetree guard " + homeDir + "/ssl - -")
                && fake.position("safetree guard " + homeDir + "/ssl") < fake.position("safetree tree " + homeDir + "/public_html"));
        check("ssl's owners not touched: the key stays root's", fake.commands.stream().noneMatch(c -> c.contains("/ssl") && !c.startsWith("safetree guard ")));
        JSONObject st = SiteUser.stateOf("example.it");
        check("state: isolated, user and socket", st.optBoolean("isolated") && "example_it_2".equals(st.optString("user"))
                && st.optString("socket").endsWith("php-fpm-example_it_2.sock"));
        check("and the root folder shows as owned by root", "root".equals(st.optString("owner")));
        // A site with the old layout: pool and socket in place, but the folder is still its own.
        // It must show as NOT isolated, because that is the signal that "Isolate" must be redone:
        // that is how existing sites are migrated, without migration code.
        fake.owners.put(Path.of(homeDir), "example_it_2");
        JSONObject old = SiteUser.stateOf("example.it");
        check("with the old layout (the site's folder) it shows as NOT isolated, and says who owns it",
                !old.optBoolean("isolated") && "example_it_2".equals(old.optString("owner")));
        fake.owners.put(Path.of(homeDir), "root");

        System.out.println("\n== Doing it again ==");
        fake.commands.clear();
        JSONObject r2 = SiteUser.isolate("example.it");
        check("succeeded, same user, no useradd", r2.optBoolean("success") && "example_it_2".equals(r2.optString("user")) && fake.count("useradd") == 0);
        check("nginx already set: no nginx -t and no reload", fake.count("nginx -t") == 0 && fake.count("nginx reload") == 0);
        check("the permissions are set again anyway", fake.count("safetree ") > 0);

        System.out.println("\n== php-fpm refuses the pool ==");
        String otherConf = Files.readString(SiteUser.vhosts.resolve("other.example.com.conf"));
        fake.commands.clear();
        fake.phpFpmOk = false;
        JSONObject r3 = SiteUser.isolate("other.example.com");
        check("failed, with the php-fpm output: " + r3.optString("error"), !r3.optBoolean("success") && r3.optString("error").contains("invalid"));
        check("the pool removed, the configuration identical, no chown, nginx not touched",
                !Files.exists(SiteUser.pool.resolve("other_example_com.conf"))
                && Files.readString(SiteUser.vhosts.resolve("other.example.com.conf")).equals(otherConf)
                && fake.count("safetree ") == 0 && fake.count("nginx") == 0);
        fake.phpFpmOk = true;

        System.out.println("\n== The socket does not appear ==");
        fake.commands.clear();
        fake.socketOk = false;
        JSONObject r4 = SiteUser.isolate("other.example.com");
        check("failed, the pool removed and php-fpm reloaded again, configuration identical",
                !r4.optBoolean("success") && !Files.exists(SiteUser.pool.resolve("other_example_com.conf"))
                && fake.count("php_fpm reload") == 2 && Files.readString(SiteUser.vhosts.resolve("other.example.com.conf")).equals(otherConf)
                && fake.count("safetree ") == 0);
        fake.socketOk = true;

        System.out.println("\n== nginx refuses the configuration ==");
        fake.commands.clear();
        fake.nginxOk = false;
        JSONObject r5 = SiteUser.isolate("other.example.com");
        check("failed, configuration put back as it was, pool removed, no chown, no nginx reload",
                !r5.optBoolean("success") && Files.readString(SiteUser.vhosts.resolve("other.example.com.conf")).equals(otherConf)
                && !Files.exists(SiteUser.pool.resolve("other_example_com.conf")) && fake.count("php_fpm reload") == 2
                && fake.count("safetree ") == 0 && fake.count("nginx reload") == 0);
        fake.nginxOk = true;

        System.out.println("\n== Names that are not sites ==");
        fake.commands.clear();
        JSONObject r6 = SiteUser.isolate("../etc");
        JSONObject r7 = SiteUser.isolate("missing.it");
        check("'../etc' and a site that does not exist: refused, no command", !r6.optBoolean("success") && !r7.optBoolean("success") && fake.commands.isEmpty());
        // A site without its folder: refused, said with the site's name, never the folder's path (rule r19, the log has it).
        Path bare = Files.writeString(SiteUser.vhosts.resolve("bare.it.conf"), "server {\n    server_name bare.it;\n}\n");
        JSONObject r8;
        try {
            r8 = SiteUser.isolate("bare.it");
        } finally {
            Files.delete(bare);
        }
        check("a site without its folder: refused, its name said, never a path, no command (" + r8.optString("error") + ")", !r8.optBoolean("success")
                && r8.optString("error").equals(org.daemoxcp.web.i18n.I18n.tr("server.site.noFolder", java.util.Map.of("site", "bare.it")))
                && !r8.toString().contains(SiteUser.sites.toString()) && fake.commands.isEmpty());

        System.out.println("\n== The state of all sites ==");
        JSONObject all = SiteUser.state();
        JSONArray sites = all.getJSONArray("sites");
        check("two sites, one isolated", sites.length() == 2 && all.getInt("isolated") == 1);

        System.out.println("\n== Fix permissions ==");
        fake.commands.clear();
        List<String> errPerm = SiteUser.fixPermissionsIfIsolated("example.it");
        check("on the isolated site it sets the isolation permissions again, never go=rX", errPerm != null && errPerm.isEmpty()
                && fake.commands.contains("safetree tree " + SiteUser.sites.resolve("example.it/public_html") + " example_it_2:www u+rwX,g+rX,g-w,o-rwx")
                && fake.commands.stream().noneMatch(c -> c.contains("go=rX")));
        check("on a site that is not isolated it does nothing (the old fix stays)", SiteUser.fixPermissionsIfIsolated("other.example.com") == null);

        check("the new site users may use crontab, the service users may not: " + Files.readString(CronAllow.allow).replace("\n", " | "),
                Files.readAllLines(CronAllow.allow).contains("example_it_2") && Files.readAllLines(CronAllow.allow).contains("root")
                        && !Files.readAllLines(CronAllow.allow).contains("www"));

        System.out.println("\n== At every start: the pools' limits, every site isolated ==");
        // The pools as the panel wrote them before 28/11/2026, and one it did not write.
        String before = SiteUser.poolText("example_it_2", "example.it").replace(SiteUser.POOL_LIMITS, "")
                .replace(SiteUser.phpLimits(SiteUser.sites.resolve("example.it")), "");
        Files.writeString(SiteUser.pool.resolve("example_it_2.conf"), before);
        HandEdits.in(Files.createTempDirectory("notes"));   // a server of then: no note of what the panel left
        Files.writeString(SiteUser.pool.resolve("www.conf"), "[www]\nuser = www\n");
        fake.commands.clear();
        fake.phpFpmOk = false;
        SiteUser.upgradePools();
        check("php-fpm -t does not pass: the pool back as it was, PHP-FPM not reloaded",
                Files.readString(SiteUser.pool.resolve("example_it_2.conf")).equals(before) && fake.count("php-fpm -t") == 1 && fake.count("php_fpm reload") == 0);
        fake.phpFpmOk = true;
        SiteUser.upgradePools();
        check("it passes: the panel's pool gets the limits, PHP-FPM reloaded once", Files.readString(SiteUser.pool.resolve("example_it_2.conf"))
                .contains("php_admin_value[open_basedir] = " + SiteUser.sites.resolve("example.it") + "/") && fake.count("php_fpm reload") == 1);
        check("  a pool the panel did not write (www.conf) is untouched", Files.readString(SiteUser.pool.resolve("www.conf")).equals("[www]\nuser = www\n"));
        SiteUser.upgradePools();
        check("  the next start: nothing to do", fake.count("php-fpm -t") == 2 && fake.count("php_fpm reload") == 1);
        Files.delete(SiteUser.pool.resolve("www.conf"));
        check("other.example.com is not isolated yet", !SiteUser.stateOf("other.example.com").optBoolean("isolated"));
        SiteUser.isolateAll();
        check("every site isolated at the start: other.example.com has its user and its pool",
                SiteUser.stateOf("other.example.com").optBoolean("isolated") && SiteUser.siteUserOf("other.example.com").isPresent());
        fake.commands.clear();
        SiteUser.isolateAll();
        check("  the next start: nothing to do", fake.count("pw") == 0 && fake.count("php-fpm -t") == 0);
        fake.commands.clear();
        SiteUser.siteLogsAll();
        String guarded = SiteUser.sites.resolve("example.it").toString();
        check("at every start, each isolated site: the guard (its folder, logs, ssl), then its own logs and their links (siteLogsAll)",
                fake.commands.contains("safetree guard " + guarded + " - -") && fake.commands.contains("safetree guard " + guarded + "/logs - -")
                        && fake.commands.contains("safetree guard " + guarded + "/ssl - -")
                        && fake.position("safetree guard " + guarded + "/ssl") < fake.position("safetree link " + guarded + "/logs/php_errors.log"));
        check("  and logs/ open to nginx's workers (751): the sites made before too",
                fake.commands.stream().anyMatch(c -> c.startsWith("safetree entry " + guarded + "/logs root:") && c.endsWith(" 751")));

        System.out.println("\n== Deleting the site ==");
        Path archive = Files.createDirectories(root.resolve("archive"));
        fake.commands.clear();
        String note = SiteUser.removePool("example.it", archive);
        check("the pool goes to the archive, php-fpm reloads, the user stays: " + note,
                !Files.exists(SiteUser.pool.resolve("example_it_2.conf")) && Files.exists(archive.resolve("php-fpm-example_it_2.conf"))
                && fake.count("php_fpm reload") == 1 && Files.readString(SiteUser.passwd).contains("example_it_2:")
                && fake.count("userdel") == 0);
        check("a site without a pool (no user of its own): nothing to remove", SiteUser.removePool("nopool.example.org", archive).isEmpty());

        System.out.println("\n== Deleting the site: its crontab kept, its user removed, its folder root's (VHOST-OVERHAUL.md stage 5) ==");
        Files.writeString(CronAllow.tabs.resolve("example_it_2"), "# DO NOT EDIT THIS FILE - edit the master and reinstall.\n"
                + "# (/tmp/crontab.x installed on Sat Dec  5 10:00:00 2026)\n# (Cron version -- $FreeBSD$)\n*/5 * * * * /usr/local/bin/php /home/panel/example.it/public_html/cron.php\n");
        note = SiteUser.saveCrontab("example.it", archive, "");
        Path cronCopy = archive.resolve("crontab-example_it_2.txt");
        check("its crontab copied into the archive without crontab's header, root's 0600 (" + note + ")", note.isEmpty() && Files.exists(cronCopy)
                && Files.readString(cronCopy).equals("*/5 * * * * /usr/local/bin/php /home/panel/example.it/public_html/cron.php\n")
                && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(cronCopy)).equals("rw-------"));
        check("  no crontab, or no user: nothing copied, nothing said", SiteUser.saveCrontab("other.example.com", archive, "").isEmpty()
                && SiteUser.saveCrontab("nopool.example.org", archive, "").isEmpty() && !Files.exists(archive.resolve("crontab-other_example_com.txt")));
        // Its PHP in a jail: the crontab is the jail's. Where the PHP runs is read before the nginx file moves (the review of
        // 05/12/2026: it was read after, a jailed site's crontab was never found and none was copied).
        String keepJails = PhpJails.jailsRoot, keepJailConf = PhpJails.confDir;
        try {
            PhpJails.jailsRoot = Files.createDirectories(root.resolve("jails")).toString();
            PhpJails.confDir = Files.createDirectories(root.resolve("jail.conf.d")).toString();
            Files.writeString(Path.of(PhpJails.confDir, "daemoxcp_php84.conf"), "");
            Path jailTab = Path.of(PhpJails.jailsRoot, "php84/var/cron/tabs/example_it_2");
            Files.createDirectories(jailTab.getParent());
            Files.writeString(jailTab, "# DO NOT EDIT THIS FILE - edit the master and reinstall.\n# (/tmp/crontab.y installed on Sat Dec  5 11:00:00 2026)\n"
                    + "# (Cron version -- $FreeBSD$)\n0 3 * * * /usr/local/bin/php /home/panel/example.it/public_html/jail.php\n");
            String inJail = "0 3 * * * /usr/local/bin/php /home/panel/example.it/public_html/jail.php\n";
            Path a84 = Files.createDirectories(archive.resolve("in-8.4")), unknown = Files.createDirectories(archive.resolve("unknown")),
                    unknownNoHost = Files.createDirectories(archive.resolve("unknown-no-host"));
            check("  its PHP in 8.4's jail: the jail's crontab copied, without its header, root's 0600",
                    SiteUser.saveCrontab("example.it", a84, "8.4").isEmpty() && Files.readString(a84.resolve("crontab-example_it_2.txt")).equals(inJail)
                            && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(a84.resolve("crontab-example_it_2.txt"))).equals("rw-------"));
            check("  where its PHP runs not known: the server's crontab first",
                    SiteUser.saveCrontab("example.it", unknown, null).isEmpty() && Files.readString(unknown.resolve("crontab-example_it_2.txt")).startsWith("*/5 * * * *"));
            Path hostTab = CronAllow.tabs.resolve("example_it_2"), aside = CronAllow.tabs.resolve("example_it_2.aside");
            Files.move(hostTab, aside);
            check("  ... and without one, each jail's: 8.4's found",
                    SiteUser.saveCrontab("example.it", unknownNoHost, null).isEmpty() && Files.readString(unknownNoHost.resolve("crontab-example_it_2.txt")).equals(inJail));
            // An empty crontab on the server (crontab's header only, as "crontab /dev/null" leaves it): the jail's is the one.
            Files.writeString(hostTab, "# DO NOT EDIT THIS FILE - edit the master and reinstall.\n# (/dev/null installed on Sat Dec  5 12:00:00 2026)\n"
                    + "# (Cron version -- $FreeBSD$)\n");
            Path unknownEmptyHost = Files.createDirectories(archive.resolve("unknown-empty-host"));
            check("  ... and with an empty one there, the jail's found all the same",
                    SiteUser.saveCrontab("example.it", unknownEmptyHost, null).isEmpty() && Files.readString(unknownEmptyHost.resolve("crontab-example_it_2.txt")).equals(inJail));
            Files.delete(hostTab);
            Files.move(aside, hostTab);
            Path jailPool = Path.of(PhpJails.jailsRoot, "php84/usr/local/etc/php-fpm.d/example_it_2.conf"), pools = Files.createDirectories(archive.resolve("pools"));
            Files.createDirectories(jailPool.getParent());
            Files.writeString(jailPool, "[example_it_2]\npm.max_children = 40\n");
            String kept = SiteUser.removePool("example.it", pools);
            Path poolCopy = pools.resolve("php-fpm-example_it_2-php8.4.conf");
            check("  its pool in the jail copied beside it, with what somebody wrote there, root's 0600: " + kept, kept.isEmpty()
                    && Files.isRegularFile(poolCopy) && Files.readString(poolCopy).contains("pm.max_children = 40")
                    && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(poolCopy)).equals("rw-------"));
        } finally {
            PhpJails.jailsRoot = keepJails;
            PhpJails.confDir = keepJailConf;
        }
        String deletion = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/VirtualHost.java"));
        int placed = deletion.indexOf("String placedAt = SitePhp.placement(vhost);"), archived = deletion.indexOf("folder = newArchiveFolder(vhost);"),
                copied = deletion.indexOf("SiteUser.saveCrontab(vhost, folder, placedAt)"), jailLeft = deletion.indexOf("SitePhp.forget(vhost);"),
                userGone = deletion.indexOf("SiteUser.removeUser(vhost);");
        check("  the deletion reads where the PHP runs before its file moves, copies the crontab before the jail's user and its own go",
                placed > 0 && placed < archived && copied > archived && copied < jailLeft && copied < userGone);
        Files.writeString(CronAllow.tabs.resolve("example_it_2"), "x".repeat(CronManagement.READ_CEILING + 10));
        Path big = archive.resolve("big");
        Files.createDirectories(big);
        check("  a crontab too large to read: not copied, nothing failed", SiteUser.saveCrontab("example.it", big, "").isEmpty()
                && !Files.exists(big.resolve("crontab-example_it_2.txt")));
        // A place that is not a version (a jail's folder named by hand): the copy fails at run time, said, and the
        // deletion goes on; until it was caught, its exception would have stopped the deletion halfway.
        String odd;
        try {
            odd = SiteUser.saveCrontab("example.it", big, "not-a-version");
        } catch (RuntimeException e) {
            odd = "thrown: " + e;
        }
        check("  a place that is not a version: not copied, said by the failure's kind only (rule r19), never thrown (" + odd + ")",
                odd.equals(I18n.tr("server.site.crontabNotKept", Map.of("user", "example_it_2", "error", "NullPointerException"))));
        Files.delete(CronAllow.tabs.resolve("example_it_2"));
        CronAllow.ensure();
        boolean allowedBefore = Files.readString(CronAllow.allow).contains("example_it_2");
        fake.commands.clear();
        fake.owners.remove(SiteUser.sites.resolve("example.it"));
        int uid = SiteUser.siteUserOf("example.it").orElseThrow().uid();
        note = SiteUser.removeUser("example.it");
        check("what the user still runs stopped first, by its real and its effective uid (" + uid + "), then the user removed with pw, never -r ("
                + note + ")", note.isEmpty() && fake.commands.contains("/bin/pkill -KILL -U " + uid) && fake.commands.contains("/bin/pkill -KILL -u " + uid)
                && fake.position("/bin/pkill -KILL -U ") < fake.position("pw userdel -n example_it_2")
                && fake.position("/bin/pkill -KILL -u ") < fake.position("pw userdel -n example_it_2")
                && fake.commands.stream().noneMatch(x -> x.contains("userdel") && x.contains("-r"))
                && !Files.readString(SiteUser.passwd).contains("example_it_2:"));
        check("  who may use crontab written again without it", allowedBefore && !Files.readString(CronAllow.allow).contains("example_it_2"));
        check("  the kept folder root's, 0700, by SafeTree (never through a link)", fake.commands.contains("safetree entry "
                + SiteUser.sites.resolve("example.it") + " root:wheel 700") && "root".equals(fake.owners.get(SiteUser.sites.resolve("example.it"))));
        check("  the site has no user any more: \"Isolate\" would make a new one", SiteUser.siteUserOf("example.it").isEmpty());
        fake.commands.clear();
        Files.createDirectories(SiteUser.sites.resolve("nopool.example.org"));
        check("a site without a user: no pkill, no pw, the folder closed all the same", SiteUser.removeUser("nopool.example.org").isEmpty()
                && fake.count("pkill") == 0 && fake.count("userdel") == 0
                && fake.commands.contains("safetree entry " + SiteUser.sites.resolve("nopool.example.org") + " root:wheel 700"));
        fake.commands.clear();
        check("a site whose folder is not there (removed by hand): nothing to close, nothing said", SiteUser.removeUser("gone.example.org").isEmpty()
                && fake.count("safetree") == 0 && fake.count("pkill") == 0);
        // pw refusing: said, the lists not written again, the folder still closed. The site's user is the one isolated at
        // the start; written only when it is not there, never twice (a second line of the same name is never the first read).
        if (!("\n" + Files.readString(SiteUser.passwd)).contains("\nother_example_com:"))
            Files.writeString(SiteUser.passwd, Files.readString(SiteUser.passwd)
                    + "other_example_com:*:2005:2005:Panel site other.example.com:" + SiteUser.sites.resolve("other.example.com") + ":/usr/sbin/nologin\n");
        fake.userdelOk = false;
        fake.commands.clear();
        note = SiteUser.removeUser("other.example.com");
        check("pw refusing: said with pw's words, the user still there, the folder closed all the same (" + note + ")",
                note.contains("other_example_com") && note.contains("pw: user busy") && SiteUser.siteUserOf("other.example.com").isPresent()
                        && fake.commands.contains("safetree entry " + SiteUser.sites.resolve("other.example.com") + " root:wheel 700"));
        fake.userdelQuiet = true;
        note = SiteUser.removeUser("other.example.com");
        fake.userdelQuiet = false;
        check("pw refusing without a word: said so, never an empty reason (" + note + ")", note.equals(org.daemoxcp.web.i18n.I18n.tr("server.site.userNotRemoved",
                java.util.Map.of("user", "other_example_com", "output", org.daemoxcp.web.i18n.I18n.tr("server.site.pwSaidNothing")))));
        fake.userdelOk = true;
        // The kept folder that cannot be closed: said, with SafeTree's words (pw refusing again, so that the user stays for
        // the case below).
        fake.entryFails = true;
        fake.userdelOk = false;
        note = SiteUser.removeUser("other.example.com");
        fake.entryFails = false;
        fake.userdelOk = true;
        check("the kept folder not closed: said (" + note + ")", note.contains(org.daemoxcp.web.i18n.I18n.tr("server.site.folderNotClosed",
                java.util.Map.of("error", "the test's refusal"))));
        // pw saying it is done while the user is still there: never taken for done, said with the user's name.
        fake.userdelKeeps = true;
        note = SiteUser.removeUser("other.example.com");
        fake.userdelKeeps = false;
        check("pw done but the user still there: said as such, never taken for removed (" + note + ")",
                note.equals(org.daemoxcp.web.i18n.I18n.tr("server.site.userStillThere", java.util.Map.of("user", "other_example_com")))
                && SiteUser.siteUserOf("other.example.com").isPresent());
        // A site's account with a system's uid (below 1000) is never stopped nor removed by a site's deletion.
        Files.writeString(SiteUser.passwd, Files.readString(SiteUser.passwd).replaceAll("(?m)^other_example_com:\\*:[0-9]+:[0-9]+:", "other_example_com:*:80:80:"));
        check("  (the test's own: other_example_com's one line has the uid 80)", ("\n" + Files.readString(SiteUser.passwd)).split("\nother_example_com:", -1).length == 2
                && Files.readString(SiteUser.passwd).contains("other_example_com:*:80:80:"));
        fake.commands.clear();
        SiteUser.removeUser("other.example.com");
        check("an account with a uid below 1000: no pkill, no pw", fake.count("pkill") == 0 && fake.count("userdel") == 0
                && Files.readString(SiteUser.passwd).contains("other_example_com:"));

        System.out.println("\n== A site deleted with its user, the whole deletion (VirtualHost.delete) ==");
        // The jails the test's own, empty: the deletion looks for the site's pool in each, and never in the server's.
        String keepJailsRoot = PhpJails.jailsRoot, keepJailsConf = PhpJails.confDir;
        try {
            PhpJails.jailsRoot = Files.createDirectories(root.resolve("no-jails")).toString();
            PhpJails.confDir = Files.createDirectories(root.resolve("no-jail.conf.d")).toString();
            VirtualHost.archive = Files.createDirectories(root.resolve("vhosts_deleted"));
            String del = "deleted.example.net";
            Files.writeString(VirtualHost.vhosts.resolve(del + ".conf"), CONF.replace("example.it", del));
            for (String sub : new String[] { "public_html", "errors", "logs", "ssl" }) Files.createDirectories(SiteUser.sites.resolve(del).resolve(sub));
            SiteUser.isolate(del);
            String delUser = SiteUser.siteUserOf(del).map(SiteUser.User::name).orElse("");
            check("  (the test's own: " + del + " has its user, " + delUser + ")", !delUser.isEmpty());
            Files.writeString(CronAllow.tabs.resolve(delUser), "# DO NOT EDIT THIS FILE - edit the master and reinstall.\n"
                    + "# (/tmp/crontab.z installed on Sat Dec  5 12:00:00 2026)\n# (Cron version -- $FreeBSD$)\n*/10 * * * * /usr/local/bin/php /home/panel/" + del + "/public_html/cron.php\n");
            VirtualHost.Reply gone = VirtualHost.delete(del, false);
            JSONObject body = gone.body();
            Path kept;
            try (Stream<Path> l = Files.list(VirtualHost.archive)) {
                kept = l.filter(x -> x.getFileName().toString().startsWith(del + "-")).findFirst().orElse(null);
            }
            check("deleted: its user removed, and said by its name (" + body + ")", gone.status() == 200 && body.optBoolean("success")
                    && body.optString("userRemoved").equals(delUser) && SiteUser.siteUserOf(del).isEmpty()
                    && !("\n" + Files.readString(SiteUser.passwd)).contains("\n" + delUser + ":"));
            check("  its crontab copied into the archive while its user was still there, without crontab's header", kept != null
                    && Files.isRegularFile(kept.resolve("crontab-" + delUser + ".txt"))
                    && Files.readString(kept.resolve("crontab-" + delUser + ".txt")).equals("*/10 * * * * /usr/local/bin/php /home/panel/" + del + "/public_html/cron.php\n"));
            check("  nothing went wrong: nothing said about the user", body.optString("userNote").isEmpty());

            // pw saying it is done while the user is still there: the deletion does not say it removed, and says why.
            String del2 = "deleted2.example.net";
            Files.writeString(VirtualHost.vhosts.resolve(del2 + ".conf"), CONF.replace("example.it", del2));
            for (String sub : new String[] { "public_html", "errors", "logs", "ssl" }) Files.createDirectories(SiteUser.sites.resolve(del2).resolve(sub));
            SiteUser.isolate(del2);
            String del2User = SiteUser.siteUserOf(del2).map(SiteUser.User::name).orElse("");
            fake.userdelKeeps = true;
            VirtualHost.Reply stays = VirtualHost.delete(del2, false);
            fake.userdelKeeps = false;
            JSONObject body2 = stays.body();
            check("pw done but the user still there: deleted, no user said removed, the note says which and why (" + body2 + ")",
                    !del2User.isEmpty() && stays.status() == 200 && body2.optString("userRemoved").isEmpty()
                    && body2.optString("userNote").equals(org.daemoxcp.web.i18n.I18n.tr("server.site.userStillThere", java.util.Map.of("user", del2User))));

            // A new site asked with a jail's version before the sites have moved: its pool goes to that jail, never the
            // server's (here the jail is not there: said, and nothing written on the server).
            String jailed = "jailed.example.net";
            Files.writeString(VirtualHost.vhosts.resolve(jailed + ".conf"), CONF.replace("example.it", jailed));
            for (String sub : new String[] { "public_html", "errors", "logs", "ssl" }) Files.createDirectories(SiteUser.sites.resolve(jailed).resolve(sub));
            // A version other than the default one: "default" for every choice would show (PhpJails.defaultVersion).
            String asked = PhpJails.defaultVersion().equals("8.4") ? "8.3" : "8.4";
            JSONObject inJail = SiteUser.isolate(jailed, asked);
            String jailedUser = SiteUser.siteUserOf(jailed).map(SiteUser.User::name).orElse("");
            JSONObject poolStep = null;
            for (int i = 0; i < inJail.getJSONArray("steps").length(); i++)
                if (inJail.getJSONArray("steps").getJSONObject(i).optString("step").equals("pool")) poolStep = inJail.getJSONArray("steps").getJSONObject(i);
            check("a new site asked with " + asked + " before the move: its pool for that jail, none on the server (" + poolStep + ")",
                    !jailedUser.isEmpty() && poolStep != null && !poolStep.getBoolean("ok")
                            && poolStep.getString("text").startsWith(I18n.tr("server.site.poolInJailFailed", Map.of("version", asked, "why", "WHY")).split("WHY")[0])
                            && !Files.exists(SiteUser.pool.resolve(jailedUser + ".conf")) && !inJail.getBoolean("success"));
        } finally {
            PhpJails.jailsRoot = keepJailsRoot;
            PhpJails.confDir = keepJailsConf;
        }

        System.out.println(failed == 0 ? "\nALL GREEN" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
