package org.daemoxcp.web.system;


import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * VHOST-OVERHAUL.md stage 2: a site's nginx file drawn from its settings by one template (SiteConfig), the only writer.
 *
 *  1. the template: the creation script's file of before read back as its settings and drawn again losing only the
 *     panel's own lines of before; every combination of settings passes the guard and reads back as its settings; the
 *     settings keep only what may go into nginx's file;
 *  2. the reader: files of the forms the old writers made, the lines a drawing would not keep (the panel's own lines of
 *     before never said);
 *  3. the guard: what it refuses (an include, a path outside the site, a directive the template does not write, a socket
 *     the panel does not make, two server blocks);
 *  4. write: the copy kept, nginx refusing (the file and the settings of before, nginx's own words), a new file refused
 *     removed, the reload's outcome, a name that is not a site's;
 *  5. the changes from the pages: caching, PHP's error settings, regenerate keeping them, a certificate change put back
 *     with its settings;
 *  6. the start: a file the template draws left alone, files of before drawn, those edited by hand left and shown, nginx
 *     refusing them put back, the second start silent, a later hand edit left too, the machine changing (IPv6, a chain)
 *     drawn again without a word, a deleted site forgotten; then a page's change in a file edited by hand: only its lines;
 *  7. in the sources: nothing but SiteConfig writes a site's file.
 *
 * Stage 3's lines (HTTPS: TLS, the chain sent, stapling, the headers, caching by version) are SiteHttpsTest's.
 *
 * Everything in a folder of its own, nginx a fake. Run as root on the VM (the key's rights), from the project's folder.
 */
public class SiteConfigTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String D = "shop.example.net";
    static final String USER = "shop_example_net";
    static final Path HP = Path.of("/home/panel");

    /**
     * The file the creation script wrote for shop.example.net with the alias www (IPv6, no chain), as of 01/12/2026, and
     * the template's until stage 3: a file of before, which the old panel leaves on a server it upgrades.
     */
    static final String FIXTURE = String.join("\n",
            "server {",
            "    listen 443 ssl;",
            "    listen [::]:443 ssl;",
            "    server_name shop.example.net www.shop.example.net;",
            "    ",
            "    # Paths to the SSL certificates",
            "    ssl_certificate /home/panel/shop.example.net/ssl/shop.example.net.crt;",
            "    ssl_certificate_key /home/panel/shop.example.net/ssl/shop.example.net.key;",
            "    ",
            "    ",
            "    # SSL configuration",
            "    ssl_protocols TLSv1.2 TLSv1.3;",
            "    ssl_ciphers HIGH:!aNULL:!MD5;",
            "    ssl_prefer_server_ciphers on;",
            "    ",
            "    # HSTS security (optional, recommended)",
            "    add_header Strict-Transport-Security \"max-age=31536000; includeSubDomains\" always;",
            "    ",
            "    # Root folder of the website (HTTPS)",
            "    root /home/panel/shop.example.net/public_html;",
            "    # Never another owner's file through a link (nginx follows links by default)",
            "    disable_symlinks if_not_owner from=$document_root;",
            "    index index.php index.html index.htm;",
            "    ",
            "    # Hidden files and folders (.git, .env, .user.ini) are never served; .well-known/ (Let's Encrypt) still is",
            "    location ~ /\\.(?!well-known/) {",
            "        deny all;",
            "    }",
            "    ",
            "    # Traffic to the host (works with CMSs and frameworks)",
            "    location / {",
            "        try_files $uri $uri/ /index.php$is_args$args;",
            "    }",
            "    ",
            "    # PHP configuration",
            "    location ~ \\.php$ {",
            "        fastcgi_split_path_info ^(.+\\.php)(/.+)$;",
            "        try_files $fastcgi_script_name =404;",
            "        fastcgi_pass unix:/var/run/php-fpm.sock;",
            "        fastcgi_index index.php;",
            "        fastcgi_param PHP_VALUE \"display_errors=Off\\nlog_errors=On\\nerror_reporting=E_ALL & ~E_DEPRECATED & ~E_STRICT\";",
            "        fastcgi_param SCRIPT_FILENAME $document_root$fastcgi_script_name;",
            "        include fastcgi_params;",
            "    }",
            "    ",
            "    # Static files",
            "    location ~* \\.(js|css|png|jpg|jpeg|gif|ico|svg|woff|woff2|ttf|otf|eot|mp3|mp4|wav|webm|ogg|ogv|pdf|webp)$ {",
            "        try_files $uri =404;",
            "    }",
            "    ",
            "    error_page 404 /404.html;",
            "    error_page 500 502 503 504 /50x.html;",
            "    error_page 401 /401.html;",
            "    error_page 403 /403.html;",
            "    error_page 410 /410.html;",
            "    location = /404.html {",
            "        root /home/panel/shop.example.net/errors;",
            "        internal;",
            "    }",
            "    location = /50x.html {",
            "        root /home/panel/shop.example.net/errors;",
            "        internal;",
            "    }",
            "    location = /401.html {",
            "        root /home/panel/shop.example.net/errors;",
            "        internal;",
            "    }",
            "    location = /403.html {",
            "        root /home/panel/shop.example.net/errors;",
            "        internal;",
            "    }",
            "    location = /410.html {",
            "        root /home/panel/shop.example.net/errors;",
            "        internal;",
            "    }",
            "    ",
            "    # Error and access logs",
            "    access_log /home/panel/shop.example.net/logs/shop.example.net.access.log;",
            "    error_log /home/panel/shop.example.net/logs/shop.example.net.error.log;",
            "}",
            "");

    static final Map<String, String> STORE = new HashMap<>();
    static int storeWrites = 0;

    static final class FakeNginx implements VirtualHost.Nginx {
        boolean ok = true, reloadOk = true;
        int probes = 0, reloads = 0;
        @Override public VirtualHost.Outcome probe() { probes++; return new VirtualHost.Outcome(ok, ok ? "syntax is ok" : "nginx: [emerg] unknown directive \"planted\""); }
        @Override public VirtualHost.Outcome reload() { reloads++; return new VirtualHost.Outcome(reloadOk, reloadOk ? "" : "nginx not running"); }
    }

    static FakeNginx nginx = new FakeNginx();
    static boolean ipv6 = true;

    static String read(Path p) throws Exception { return Files.readString(p, StandardCharsets.UTF_8); }

    static String perms(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    static long count(Path dir) throws Exception {
        if (!Files.isDirectory(dir)) return 0;
        try (Stream<Path> s = Files.list(dir)) { return s.count(); }
    }

    static void delete(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> s = Files.walk(p)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
    }

    /** The fixture for another site, at another folder of sites. */
    static String fixture(String domain, Path root) {
        return FIXTURE.replace("/home/panel/", root + "/").replace(D, domain);
    }

    /** A file as the panel left it before the start added IPv6 and the hardening lines (until 26/11 and 28/11/2026). */
    static String before(String file) {
        return file.replace("    listen [::]:443 ssl;\n", "")
                .replace("    # Never another owner's file through a link (nginx follows links by default)\n    " + SiteConfig.SYMLINKS + "\n", "")
                .replace("    # Hidden files and folders (.git, .env, .user.ini) are never served; .well-known/ (Let's Encrypt) still is\n    "
                        + SiteConfig.HIDDEN + "\n        deny all;\n    }\n    \n", "");
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("site-config");
        Path keepV = VirtualHost.vhosts, keepA = VirtualHost.archive, keepS = VirtualHost.sites, keepUS = SiteUser.sites, keepPw = SiteUser.passwd;
        VirtualHost.Nginx keepN = VirtualHost.nginx;
        var keepK = VhostIpv6.kernelHasIpv6;
        SitePhp.Settings keepStore = SiteConfig.store;
        try {
            VirtualHost.nginx = nginx;
            VhostIpv6.kernelHasIpv6 = () -> ipv6;
            SiteConfig.store = new SitePhp.Settings() {
                @Override public String get(String k) { return STORE.getOrDefault(k, ""); }
                @Override public void set(String k, String v) { STORE.put(k, v); storeWrites++; }
            };
            template();
            reader();
            guard();
            Path sites = place(base.resolve("one"));
            write(sites);
            pages(sites);
            start(place(base.resolve("two")));
        } finally {
            VirtualHost.vhosts = keepV; VirtualHost.archive = keepA; VirtualHost.sites = keepS; SiteUser.sites = keepUS; SiteUser.passwd = keepPw;
            VirtualHost.nginx = keepN; VhostIpv6.kernelHasIpv6 = keepK; SiteConfig.store = keepStore;
            delete(base);
        }
        sources();
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    /** The sites' folders, nginx's folder and the users in a folder of the test's; the store emptied. */
    static Path place(Path base) throws Exception {
        Path sites = Files.createDirectories(base.resolve("sites"));
        VirtualHost.vhosts = Files.createDirectories(base.resolve("configurations_files/vhosts"));
        VirtualHost.archive = base.resolve("configurations_files/vhosts_deleted");
        VirtualHost.sites = sites;
        SiteUser.sites = sites;
        SiteUser.passwd = Files.writeString(base.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n"
                + USER + ":*:2001:2001:" + SiteUser.COMMENT + D + ":" + sites.resolve(D) + ":/usr/sbin/nologin\n");
        STORE.clear();
        nginx.ok = true; nginx.reloadOk = true;
        ipv6 = true;
        return sites;
    }

    // ===================== 1 =====================

    static void template() {
        System.out.println("== 1. The template ==");
        SiteConfig.Settings s = new SiteConfig.Settings("www." + D, 0, "production", null);
        String today = SiteConfig.render(D, s, new SiteConfig.Env(HP, true, false));
        check("the creation script's file of before read back as its settings (IPv6, an alias, PHP's production with E_STRICT on the shared socket)",
                SiteConfig.read(FIXTURE, D).equals(s));
        List<String> replaced = SiteConfig.notKept(FIXTURE, today);
        check("  drawn again, it loses only the panel's own lines of before (" + replaced + "), never said",
                replaced.size() == 4 && SiteConfig.templateLinesBefore(D, HP).containsAll(replaced) && SiteConfig.notKept(FIXTURE, today, D, HP).isEmpty());
        int combos = 0, guarded = 0, back = 0, lines = 0;
        String jailSocket = PhpJails.jailsRoot + "/php85/var/run/php-fpm-" + USER + ".sock";
        for (boolean v6 : new boolean[] { true, false })
            for (boolean chain : new boolean[] { true, false })
                for (List<String> stapling : java.util.Arrays.asList(null, List.<String>of(), List.of("1.1.1.1", "[2606:4700:4700::1111]")))
                    for (SiteConfig.Headers headers : List.of(SiteConfig.Headers.DEFAULT, new SiteConfig.Headers(false, true, false, true),
                            new SiteConfig.Headers(true, false, true, false), new SiteConfig.Headers(false, false, false, false)))
                        for (int days : new int[] { 0, 30 })
                            for (String errors : SiteConfig.PHP_ERRORS.keySet())
                                for (String aliases : new String[] { "", "www." + D + " blog.example.net" })
                                    for (String socket : new String[] { null, SiteUser.socketOf(USER), jailSocket }) {
                                        SiteConfig.Settings c = new SiteConfig.Settings(aliases, days, errors, socket, headers);
                                        String t = SiteConfig.render(D, c, new SiteConfig.Env(HP, v6, chain, TlsProfile.GROUPS, stapling));
                                        combos++;
                                        if (SiteConfig.guard(t, D, HP, USER).isEmpty()) guarded++;
                                        if (SiteConfig.read(t, D).equals(c)) back++;
                                        if (v6 == t.contains("    listen [::]:443 ssl;\n")
                                                && chain == t.contains("    ssl_certificate " + HP + "/" + D + "/ssl/" + D + ".fullchain.crt;\n")
                                                && (stapling != null) == t.contains("    ssl_stapling on;\n")
                                                && (stapling != null && !stapling.isEmpty()) == t.contains("    resolver ")
                                                && (days > 0) == (t.contains("        expires " + days + "d;\n") && t.contains(SiteConfig.HEADERS_AGAIN)
                                                        && t.contains(SiteConfig.IMMUTABLE_BY_NAME))
                                                && headers.noSniff() == t.contains(SiteConfig.NOSNIFF) && headers.hstsPreload() == t.contains("; preload")
                                                && errors.equals("off") == !t.contains("PHP_VALUE")
                                                && t.contains("fastcgi_pass unix:" + c.phpSocket() + ";\n")
                                                && t.contains("    server_name " + D + (aliases.isEmpty() ? "" : " " + aliases) + ";\n")) lines++;
                                    }
        check(combos + " combinations of settings: each passes the guard (" + guarded + ")", guarded == combos);
        check("  each read back gives its settings (" + back + ")", back == combos);
        check("  each with its own lines and no other (" + lines + ")", lines == combos);
        SiteConfig.Settings n = new SiteConfig.Settings("WWW.Shop.Example.net, www. blog $(id) www.shop.example.net *.cdn.example.net a;b", -5, "nonsense", " ");
        check("aliases: host names with a dot (or *.host) only, lowercase, each once (" + n.aliases() + ")",
                n.aliases().equals("www.shop.example.net *.cdn.example.net"));
        check("caching from 0 to 365 days, an unknown PHP setting is production, no socket is the shared one",
                n.cachingDays() == 0 && new SiteConfig.Settings("", 999, null, null).cachingDays() == 365 && n.phpErrors().equals("production")
                        && n.phpSocket().equals(SiteUser.SHARED_SOCKET));
        SiteConfig.Settings full = new SiteConfig.Settings("www." + D, 30, "debug", SiteUser.socketOf(USER), new SiteConfig.Headers(false, true, false, true));
        check("settings stored and read back as they were, the headers too", SiteConfig.Settings.of(full.json()).equals(full));
        org.json.JSONObject stage2 = new SiteConfig.Settings("www." + D, 30, "debug", null).json();
        for (String k : List.of("noSniff", "referrerPolicy", "frameOptions", "hstsPreload")) stage2.remove(k);
        check("  settings stored before stage 3 (no headers): the defaults", SiteConfig.Settings.of(stage2).headers().equals(SiteConfig.Headers.DEFAULT));
    }

    // ===================== 2 =====================

    static void reader() {
        System.out.println("\n== 2. Files of before read ==");
        String old = before(FIXTURE).replace("        try_files $uri =404;\n    }",
                "        try_files $uri =404;\n        expires 7d;\n        add_header Cache-Control \"public, immutable\";\n    }")
                .replace(SiteConfig.PRODUCTION_BEFORE, SiteConfig.PHP_ERRORS.get("development"));
        SiteConfig.Settings r = SiteConfig.read(old, D);
        check("caching as the old switch wrote it (no HSTS again): 7 days; PHP's development settings; the alias; the shared socket; the default headers",
                r.cachingDays() == 7 && r.phpErrors().equals("development") && r.aliases().equals("www." + D) && r.phpSocket().equals(SiteUser.SHARED_SOCKET)
                        && r.headers().equals(SiteConfig.Headers.DEFAULT));
        String drawn = SiteConfig.render(D, r, new SiteConfig.Env(HP, true, false));
        List<String> ours = SiteConfig.notKept(old, drawn);
        check("  drawn again: nothing of it lost but the panel's own lines of before (" + ours + "), the lines of today added (IPv6, no link, no hidden file, the headers with caching)",
                ours.equals(List.of("ssl_ciphers HIGH:!aNULL:!MD5;", "ssl_prefer_server_ciphers on;",
                        "add_header Strict-Transport-Security \"max-age=31536000; includeSubDomains\" always;", "add_header Cache-Control \"public, immutable\";"))
                        && SiteConfig.notKept(old, drawn, D, HP).isEmpty() && drawn.contains("listen [::]:443 ssl;") && drawn.contains(SiteConfig.SYMLINKS)
                        && drawn.contains(SiteConfig.HIDDEN) && drawn.contains(SiteConfig.HEADERS_AGAIN));
        check("a PHP_VALUE the panel never wrote is production; none is off; production of before (E_STRICT) is production, drawn without E_STRICT",
                SiteConfig.read(FIXTURE.replace(SiteConfig.PRODUCTION_BEFORE, "display_errors=On"), D).phpErrors().equals("production")
                        && SiteConfig.read(FIXTURE.replaceAll("(?m)^.*PHP_VALUE.*\n", ""), D).phpErrors().equals("off")
                        && FIXTURE.contains(SiteConfig.PRODUCTION_BEFORE) && !today().contains("E_STRICT") && !SiteConfig.PHP_ERRORS.get("production").contains("E_STRICT"));
        String hand = FIXTURE.replace("    index index.php index.html index.htm;\n", "    index index.php index.html index.htm;\n    # mine\n    gzip on;\n\n    gzip on;\n"
                + "    location /api/ {\n        proxy_pass http://127.0.0.1:8080;\n    }\n");
        List<String> lost = SiteConfig.notKept(hand, FIXTURE);
        check("a file edited by hand: the lines a drawing would not keep, each once, no comment, no blank line, no brace (" + lost + ")",
                lost.equals(List.of("gzip on;", "location /api/ {", "proxy_pass http://127.0.0.1:8080;")));
    }

    /** Today's file for the fixture's settings. */
    static String today() {
        return SiteConfig.render(D, new SiteConfig.Settings("www." + D, 0, "production", null), new SiteConfig.Env(HP, true, false));
    }

    // ===================== 3 =====================

    static void guard() {
        System.out.println("\n== 3. The guard ==");
        String ok = SiteConfig.render(D, new SiteConfig.Settings("www." + D, 30, "production", null), new SiteConfig.Env(HP, true, true));
        check("the template's file: nothing to say", SiteConfig.guard(ok, D, HP, USER).isEmpty());
        String site = HP + "/" + D;
        String[][] bad = {
                { "an include other than fastcgi_params", ok.replace("include fastcgi_params;", "include /usr/local/etc/nginx/fastcgi_params;") },
                { "a key outside the site", ok.replace("ssl_certificate_key " + site + "/ssl/" + D + ".key;", "ssl_certificate_key /root/.ssh/id_ed25519;") },
                { "the site's root outside it", ok.replace("root " + site + "/public_html;", "root /;") },
                { "a path climbing out with ..", ok.replace("access_log " + site + "/logs/", "access_log " + site + "/../../../etc/") },
                { "a variable in a path", ok.replace("error_log " + site + "/logs/" + D + ".error.log;", "error_log " + site + "/logs/$host.log;") },
                { "a directive the template does not write (proxy_pass)", ok.replace("    index index.php", "    proxy_pass http://127.0.0.1:2096;\n    index index.php") },
                { "a directive the template does not write (alias)", ok.replace("        deny all;", "        alias /etc/;") },
                { "another user's socket", ok.replace("unix:" + SiteUser.SHARED_SOCKET, "unix:" + SiteUser.socketOf("other_example_net")) },
                { "another user's socket in a jail", ok.replace("unix:" + SiteUser.SHARED_SOCKET, "unix:" + PhpJails.jailsRoot + "/php85/var/run/php-fpm-other_example_net.sock") },
                { "a socket in a folder of its own", ok.replace("unix:" + SiteUser.SHARED_SOCKET, "unix:/tmp/php-fpm-" + USER + ".sock") },
                { "two server blocks", ok + "server {\n    listen 80;\n}\n" } };
        for (String[] b : bad) {
            List<String> why = SiteConfig.guard(b[1], D, HP, USER);
            check(b[0] + ": refused (" + why + ")", !why.isEmpty());
        }
        String jailed = ok.replace("unix:" + SiteUser.SHARED_SOCKET, "unix:" + PhpJails.jailsRoot + "/php85/var/run/php-fpm-" + USER + ".sock");
        check("the site's own socket in a jail: taken; without a user of its own: refused",
                SiteConfig.guard(jailed, D, HP, USER).isEmpty() && !SiteConfig.guard(jailed, D, HP, null).isEmpty());
    }

    // ===================== 4 =====================

    static void write(Path sites) throws Exception {
        System.out.println("\n== 4. Writing a site's file ==");
        Files.createDirectories(sites.resolve(D).resolve("ssl"));
        Path conf = VirtualHost.vhosts.resolve(D + ".conf");
        Path history = VirtualHost.vhosts.resolveSibling("vhost-history").resolve(D);
        SiteConfig.Settings s0 = new SiteConfig.Settings("www." + D, 0, "production", null);
        SiteConfig.Outcome o = SiteConfig.write(D, s0, true);
        check("a new site's file (" + o.why() + "): the template's text, rw-r--r--, nginx tested and reloaded once",
                o.ok() && read(conf).equals(SiteConfig.render(D, s0, SiteConfig.env(D))) && perms(conf).equals("rw-r--r--") && nginx.probes == 1 && nginx.reloads == 1);
        check("  its settings stored with the file's fingerprint", s0.equals(SiteConfig.stored(D)) && SiteConfig.drawnFingerprint(D).equals(SiteConfig.sha256(read(conf))));
        o = SiteConfig.write(D, s0, true);
        check("the same settings again: nothing written, nginx not asked", o.ok() && nginx.probes == 1 && nginx.reloads == 1 && count(history) == 0);
        String text = read(conf), stored = STORE.get(SiteConfig.KEY + D);
        nginx.ok = false;
        o = SiteConfig.write(D, s0.withCaching(30), true);
        check("nginx refusing a change: said with nginx's words (" + o.why() + "), the file and the stored settings as they were",
                !o.ok() && o.why().contains("[emerg]") && read(conf).equals(text) && STORE.get(SiteConfig.KEY + D).equals(stored) && nginx.reloads == 1);
        check("  a copy kept before it, beside nginx's folder and not in it", count(history) == 1 && count(VirtualHost.vhosts) == 1);
        nginx.ok = true;
        nginx.reloadOk = false;
        o = SiteConfig.write(D, s0.withCaching(30), true);
        check("nginx tested it but did not reload: said (" + o.why() + "), the file kept for its next start",
                !o.ok() && o.why().contains("did not reload") && read(conf).contains("expires 30d;") && s0.withCaching(30).equals(SiteConfig.stored(D)));
        nginx.reloadOk = true;
        for (int d = 1; d <= 4; d++) SiteConfig.write(D, s0.withCaching(d), false);
        check("five changes: three copies kept", count(history) == 3);
        int probes = nginx.probes;
        text = read(conf);
        o = SiteConfig.write(D, s0.withPhpSocket(SiteUser.socketOf("other_example_net")), true);
        check("another user's socket: refused before nginx is asked (" + o.why() + "), nothing written",
                !o.ok() && o.why().contains("socket") && nginx.probes == probes && read(conf).equals(text));
        nginx.ok = false;
        o = SiteConfig.write("new.example.net", s0, true);
        check("a new site's file nginx refuses: removed, nothing stored", !o.ok() && !Files.exists(VirtualHost.vhosts.resolve("new.example.net.conf"))
                && SiteConfig.stored("new.example.net") == null);
        nginx.ok = true;
        o = SiteConfig.write("../etc", s0, true);
        SiteConfig.Outcome o2 = SiteConfig.write("a;b.example.net", s0, true);
        check("names that are not a site's (../etc, a;b.example.net): refused, nothing written", !o.ok() && !o2.ok()
                && !Files.exists(VirtualHost.vhosts.resolveSibling("etc.conf")) && !Files.exists(VirtualHost.vhosts.resolve("a;b.example.net.conf")));
    }

    // ===================== 5 =====================

    /** A site's caching set as the caching page has root set it (SiteOps "site_setting"): null, or why not. */
    static String caching(String domain, int days) throws Exception {
        return SiteConfig.write(domain, SiteConfig.settings(domain).withCaching(days), true).why();
    }

    static void pages(Path sites) throws Exception {
        System.out.println("\n== 5. The changes from the pages ==");
        Path conf = VirtualHost.vhosts.resolve(D + ".conf");
        SiteConfig.write(D, new SiteConfig.Settings("www." + D, 0, "debug", null), true);
        int reloads = nginx.reloads;
        String why = caching(D, 30);
        String t = read(conf);
        check("caching on (" + why + "): its block with the headers again, immutable by version, nginx reloaded; PHP's debug settings and the alias kept",
                why == null && nginx.reloads == reloads + 1 && t.contains("        expires 30d;\n        add_header Cache-Control $daemoxcp_immutable;\n" + SiteConfig.HEADERS_AGAIN)
                        && t.contains("    " + SiteConfig.IMMUTABLE_BY_QUERY + "\n") && t.contains(SiteConfig.PHP_ERRORS.get("debug"))
                        && t.contains("    server_name " + D + " www." + D + ";\n"));
        why = caching(D, 0);
        t = read(conf);
        check("caching off (" + why + "): neither the block, nor its headers, nor the immutable lines; the rest kept", why == null && !t.contains("expires")
                && !t.contains(SiteConfig.HEADERS_AGAIN) && !t.contains("daemoxcp_immutable") && t.contains(SiteConfig.PHP_ERRORS.get("debug")));
        nginx.ok = false;
        why = caching(D, 30);
        check("caching nginx refuses: said, the file as it was", why != null && read(conf).equals(t));
        nginx.ok = true;
        SiteConfig.write(D, SiteConfig.settings(D).withCaching(7), false);
        Files.writeString(conf, read(conf).replace("    server_name", "    # touched\n    server_name"));
        SiteConfig.Outcome o = SiteConfig.drawWhole(D, true);
        check("regenerate draws from the settings: caching and PHP kept (until stage 2 it threw them away)", o.ok()
                && read(conf).equals(SiteConfig.render(D, new SiteConfig.Settings("www." + D, 7, "debug", null), SiteConfig.env(D))));

        Path ssl = sites.resolve(D).resolve("ssl");
        Path crt = Files.writeString(ssl.resolve(D + ".crt"), "CERT OLD\n"), key = Files.writeString(ssl.resolve(D + ".key"), "KEY OLD\n");
        Path ca = ssl.resolve(D + ".ca-bundle.crt");
        SiteConfig.Settings before = SiteConfig.settings(D);
        String fileBefore = read(conf);
        Map<Path, byte[]> snap = SiteCertificateInstall.snapshot(SiteCertificateInstall.certificateFiles(D));
        Files.writeString(crt, "CERT NEW\n");
        Files.writeString(key, "KEY NEW\n");
        Files.writeString(ca, "-----BEGIN CERTIFICATE-----\nNEW\n-----END CERTIFICATE-----\n");
        SiteConfig.write(D, before.withAliases("www." + D + " shop2.example.net"), false);
        String back = SiteCertificateInstall.putBack(sites.resolve(D), snap, D, before);
        check("a certificate change refused (" + back + "): the certificate and the key as they were, the chain that was not there gone, the file and the settings of before",
                back.equals("put back as it was") && read(crt).equals("CERT OLD\n") && read(key).equals("KEY OLD\n") && !Files.exists(ca)
                        && before.equals(SiteConfig.stored(D)) && read(conf).equals(fileBefore));
        check("  the key root's alone (rw-------)", perms(key).equals("rw-------"));
    }

    // ===================== 6 =====================

    static void start(Path sites) throws Exception {
        System.out.println("\n== 6. At every start ==");
        Path v = VirtualHost.vhosts;
        String a = SiteConfig.render("a.example.net", new SiteConfig.Settings("", 0, "production", null), new SiteConfig.Env(sites, true, false));
        String e = fixture("e.example.net", sites);
        String b = before(fixture("b.example.net", sites)).replace("        try_files $uri =404;\n    }",
                "        try_files $uri =404;\n        expires 30d;\n        add_header Cache-Control \"public, immutable\";\n    }")
                .replace(SiteConfig.PRODUCTION_BEFORE, SiteConfig.PHP_ERRORS.get("development"));
        String c = fixture("c.example.net", sites).replace("    index index.php index.html index.htm;\n", "    index index.php index.html index.htm;\n    gzip on;\n"
                + "    location /api/ {\n        proxy_pass http://127.0.0.1:8080;\n    }\n");
        for (String[] f : new String[][] { { "a.example.net", a }, { "b.example.net", b }, { "c.example.net", c }, { "e.example.net", e } }) {
            Files.writeString(v.resolve(f[0] + ".conf"), f[1]);
            Files.createDirectories(sites.resolve(f[0]).resolve("ssl"));
        }
        nginx.probes = 0; nginx.reloads = 0;
        nginx.ok = false;
        List<SiteConfig.Drawn> d = SiteConfig.ensureAtBoot();
        check("nginx refusing them: b and e NOT drawn (" + d + "), every file as it was, nginx not reloaded, b, c and e stored nowhere (the next start tries again)",
                d.size() == 2 && d.stream().allMatch(x -> x.what().startsWith("NOT drawn")) && read(v.resolve("b.example.net.conf")).equals(b)
                        && read(v.resolve("c.example.net.conf")).equals(c) && read(v.resolve("e.example.net.conf")).equals(e) && nginx.reloads == 0
                        && SiteConfig.stored("b.example.net") == null && SiteConfig.stored("c.example.net") == null && SiteConfig.stored("e.example.net") == null);
        check("  a file the template draws as it is (its settings lost): left alone, its settings stored", read(v.resolve("a.example.net.conf")).equals(a)
                && SiteConfig.stored("a.example.net") != null && SiteConfig.drawnFingerprint("a.example.net").equals(SiteConfig.sha256(a)));
        nginx.ok = true;
        d = SiteConfig.ensureAtBoot();
        String bNow = read(v.resolve("b.example.net.conf"));
        check("nginx taking them: b and e drawn again (" + d + "), nginx reloaded once", d.size() == 2 && d.stream().allMatch(x -> x.what().equals("drawn again"))
                && nginx.reloads == 1);
        check("  e, the creation script's file of before: drawn as today's template",
                read(v.resolve("e.example.net.conf")).equals(SiteConfig.render("e.example.net", new SiteConfig.Settings("www.e.example.net", 0, "production", null),
                        new SiteConfig.Env(sites, true, false))) && !SiteConfig.byHand("e.example.net"));
        check("  b, a file of before: IPv6, no link, no hidden file, HSTS with its caching, its PHP settings",
                bNow.contains("listen [::]:443 ssl;") && bNow.contains(SiteConfig.SYMLINKS) && bNow.contains(SiteConfig.HIDDEN)
                        && bNow.contains("expires 30d;") && bNow.contains(SiteConfig.HEADERS_AGAIN) && bNow.contains(SiteConfig.PHP_ERRORS.get("development"))
                        && !SiteConfig.byHand("b.example.net"));
        check("  c, edited by hand before this panel first saw it: as it was, and shown", read(v.resolve("c.example.net.conf")).equals(c)
                && SiteConfig.byHand("c.example.net") && shown("c.example.net") != null && shown("c.example.net").getJSONArray("yours").toString().contains("gzip on;"));
        int probes = nginx.probes, reloads = nginx.reloads, writes = storeWrites;
        d = SiteConfig.ensureAtBoot();
        check("the second start: nothing (" + d + "), nginx neither tested nor reloaded, nothing written in the panel's settings",
                d.isEmpty() && nginx.probes == probes && nginx.reloads == reloads && storeWrites == writes);

        String bHand = bNow.replace("    index index.php", "    gzip on;\n    index index.php").replace("expires 30d;", "expires 7d;");
        Files.writeString(v.resolve("b.example.net.conf"), bHand);
        d = SiteConfig.ensureAtBoot();
        check("b edited by hand after (a line added, its caching changed): left as it is (" + d + "), nginx not asked",
                d.isEmpty() && read(v.resolve("b.example.net.conf")).equals(bHand) && nginx.probes == probes && nginx.reloads == reloads);
        check("  the page reads what is written there: 7 days", SiteConfig.settings("b.example.net").cachingDays() == 7 && SiteConfig.settings("b.example.net").phpErrors().equals("development"));
        JSONObject said = shown("b.example.net");
        check("  and says the two lines that are not the panel's, with the panel's (" + said + ")", said != null
                && said.getJSONArray("yours").toList().stream().map(l -> l.toString().strip()).toList().equals(List.of("gzip on;", "expires 7d;"))
                && said.getJSONArray("panels").toList().stream().map(l -> l.toString().strip()).toList().equals(List.of("expires 30d;")) && said.getString("where").equals(v.resolve("b.example.net.conf").toString()));

        ipv6 = false;
        Path aSsl = sites.resolve("a.example.net/ssl");
        Files.writeString(aSsl.resolve("a.example.net.crt"), "-----BEGIN CERTIFICATE-----\nMIIA\n-----END CERTIFICATE-----\n");
        Files.writeString(aSsl.resolve("a.example.net.ca-bundle.crt"), "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n");
        d = SiteConfig.ensureAtBoot();
        check("the machine without IPv6, a chain for a: a and e drawn again (" + d + "), b and c as they were",
                d.size() == 2 && d.stream().allMatch(x -> x.what().equals("drawn again"))
                        && !read(v.resolve("a.example.net.conf")).contains("[::]") && read(v.resolve("a.example.net.conf")).contains("a.example.net.fullchain.crt;")
                        && read(aSsl.resolve("a.example.net.fullchain.crt")).equals("-----BEGIN CERTIFICATE-----\nMIIA\n-----END CERTIFICATE-----\n"
                                + "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n")
                        && read(v.resolve("b.example.net.conf")).equals(bHand) && read(v.resolve("c.example.net.conf")).equals(c));
        probes = nginx.probes;
        check("  and the start after: nothing", SiteConfig.ensureAtBoot().isEmpty() && nginx.probes == probes);

        String eNow = read(v.resolve("e.example.net.conf"));
        Files.writeString(v.resolve("e.example.net.conf"), eNow.replace("server_name e.example.net www.e.example.net;", "server_name e.example.net;"));
        check("a value the page has too, changed by hand: the page reads the file's, which stays, and the change is said",
                SiteConfig.ensureAtBoot().isEmpty() && SiteConfig.settings("e.example.net").aliases().isEmpty()
                && shown("e.example.net").getJSONArray("yours").toList().stream().allMatch(l -> l.toString().strip().equals("server_name e.example.net;")));

        STORE.put(SiteConfig.KEY + "notkept_c.example.net", "gzip on;");
        check("the lines an earlier version lost: still said by the site check, until seen", SiteConfig.notKeptNote("c.example.net").equals("gzip on;"));
        SiteConfig.notKeptSeen("c.example.net");
        check("  then no longer", SiteConfig.notKeptNote("c.example.net").isEmpty());
        ipv6 = true;
        SiteConfig.ensureAtBoot();
        byHandChanges(sites, v, c);
        SiteConfig.forget("b.example.net");
        check("a deleted site forgotten: no settings, no note", SiteConfig.stored("b.example.net") == null && SiteConfig.notKeptNote("b.example.net").isEmpty()
                && SiteConfig.drawnFingerprint("b.example.net").isEmpty());
    }

    /** What the page of the changes made by hand says of a site; null when it says nothing. */
    static JSONObject shown(String domain) {
        org.json.JSONArray all = HandEdits.shown(List.of(SiteConfig.place(domain)));
        return all.isEmpty() ? null : all.getJSONObject(0);
    }

    // ===================== a page's change in a file changed by hand =====================

    static void byHandChanges(Path sites, Path v, String c) throws Exception {
        System.out.println("\n== A page's change in a file changed by hand ==");
        String site = "b.example.net";
        Path conf = v.resolve(site + ".conf");
        SiteConfig.Settings s = SiteConfig.settings(site);
        String was = read(conf);
        nginx.ok = true;
        int reloads = nginx.reloads;
        SiteConfig.Outcome o = SiteConfig.write(site, s.withCaching(14), true);
        check("the caching: only its line changes, their gzip stays (" + o.why() + ")", o.ok() && read(conf).equals(was.replace("expires 7d;", "expires 14d;")) && nginx.reloads == reloads + 1);
        check("  and it is still somebody's file", SiteConfig.byHand(site));
        o = SiteConfig.write(site, SiteConfig.settings(site).withCaching(7), true);
        check("  back: the file of before, letter by letter", o.ok() && read(conf).equals(was));
        int probes = nginx.probes;
        check("the same settings again: nothing written, nginx not asked", SiteConfig.write(site, SiteConfig.settings(site), true).ok() && nginx.probes == probes && read(conf).equals(was));

        o = SiteConfig.write(site, s.withAliases("www." + site + " shop." + site), true);
        check("an alias added: in its line only", o.ok() && read(conf).contains("server_name " + site + " www." + site + " shop." + site + ";") && read(conf).contains("    gzip on;\n"));
        o = SiteConfig.write(site, s, true);
        check("  and taken away", o.ok() && read(conf).equals(was));

        String regex = was.replaceAll("server_name [^;]+;", "server_name " + site + " www." + site + " ~^m[0-9]+;");
        Files.writeString(conf, regex);
        o = SiteConfig.write(site, SiteConfig.settings(site).withAliases("www." + site + " shop." + site), true);
        check("an alias where they wrote names of their own: refused, the line said (" + o.why() + ")", !o.ok() && read(conf).equals(regex)
                && SiteConfig.said(o.why()).contains("server_name " + site + " www." + site + " shop." + site + ";") && !SiteConfig.said(o.why()).equals(o.why()));

        String elsewhere = was.replace("unix:" + s.phpSocket() + ";", "unix:/var/run/mine.sock;").replace("    gzip on;\n", "    gzip on;\n    location /old/ {\n        fastcgi_pass unix:/var/run/mine.sock;\n    }\n");
        Files.writeString(conf, elsewhere);
        check("PHP sent elsewhere by hand: known", SiteConfig.phpByHand(site) && !SiteConfig.phpByHand("a.example.net"));
        o = SiteConfig.write(site, SiteConfig.settings(site).withCaching(14), true);
        check("  the caching still changes, their socket stays (" + o.why() + ")", o.ok() && read(conf).equals(elsewhere.replace("expires 7d;", "expires 14d;")));
        o = SiteConfig.write(site, SiteConfig.settings(site).withPhpSocket(SiteUser.SHARED_SOCKET), true);
        check("  PHP moved from the page: in both places that ask it (" + o.why() + ")", o.ok() && !read(conf).contains("mine.sock") && read(conf).split(java.util.regex.Pattern.quote("unix:" + SiteUser.SHARED_SOCKET + ";"), -1).length == 3);

        String errors = was.replace(SiteConfig.PHP_ERRORS.get("development"), "display_errors=On\nmemory_limit=512M").replace("expires 7d;", "expires 1h;")
                .replace(SiteConfig.FRAMES, "add_header X-Frame-Options \"DENY\" always;");
        Files.writeString(conf, errors);
        check("what no choice of the page says is shown as it is written: " + SiteConfig.own(site, SiteConfig.Part.CACHING) + SiteConfig.own(site, SiteConfig.Part.HEADERS),
                SiteConfig.own(site, SiteConfig.Part.CACHING).equals(List.of("expires 1h;")) && SiteConfig.own(site, SiteConfig.Part.HEADERS).equals(List.of("add_header X-Frame-Options \"DENY\" always;"))
                        && !SiteConfig.own(site, SiteConfig.Part.PHP_ERRORS).isEmpty() && SiteConfig.own("a.example.net", SiteConfig.Part.HEADERS).isEmpty() && SiteConfig.own("a.example.net", SiteConfig.Part.PHP_ERRORS).isEmpty());
        o = SiteConfig.write(site, SiteConfig.settings(site).withHeaders(SiteConfig.Headers.DEFAULT), true);
        check("  a header of the page's beside theirs of the same name: refused and said (" + o.why() + ")", !o.ok() && read(conf).equals(errors) && o.why().contains(SiteConfig.FRAMES));
        o = SiteConfig.writePhpErrors(site, SiteConfig.settings(site).withPhpErrors("production"), true);
        check("  PHP's errors chosen on the page: in the place of theirs", o.ok() && read(conf).contains(SiteConfig.PHP_ERRORS.get("production")) && !read(conf).contains("memory_limit=512M") && read(conf).contains("expires 1h;"));

        Files.writeString(conf, was);
        nginx.ok = false;
        o = SiteConfig.write(site, SiteConfig.settings(site).withCaching(14), true);
        check("nginx refusing the change: their file put back", !o.ok() && read(conf).equals(was) && SiteConfig.byHand(site));
        nginx.ok = true;

        // A certificate: renewed, the file is not touched; with a chain it had not, its line only
        Path ssl = sites.resolve(site).resolve("ssl");
        Files.writeString(ssl.resolve(site + ".crt"), "-----BEGIN CERTIFICATE-----\nMIIA\n-----END CERTIFICATE-----\n");
        o = SiteConfig.writeCertificate(site, SiteConfig.settings(site), false);
        check("a certificate renewed: their file as it is (" + o.why() + ")", o.ok() && read(conf).equals(was));
        Files.writeString(ssl.resolve(site + ".ca-bundle.crt"), "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n");
        o = SiteConfig.writeCertificate(site, SiteConfig.settings(site), false);
        check("  one with a chain: the line of the certificate only (" + o.why() + " " + HandEdits.only(HandEdits.lines(read(conf)), HandEdits.lines(was)) + ")", o.ok() && read(conf).replace("    # The certificate with its chain, and its key", "    # The certificate, and its key").equals(was.replace("/ssl/" + site + ".crt;", "/ssl/" + site + ".fullchain.crt;"))
                && Files.exists(ssl.resolve(site + ".fullchain.crt")));
        String other = read(conf).replaceAll("ssl_certificate [^;]+;", "ssl_certificate /usr/local/etc/ssl/mine.crt;");
        Files.writeString(conf, other);
        o = SiteConfig.writeCertificate(site, SiteConfig.settings(site), false);
        check("  where the file names a certificate of their own: refused and said (" + o.why() + ")", !o.ok() && read(conf).equals(other) && o.why().contains("ssl_certificate "));

        // The button
        Files.writeString(conf, was);
        String copy = HandEdits.use(SiteConfig.place(site));
        check("\"Use the panel's\": the whole file drawn from what was written in it, theirs in " + copy, !read(conf).contains("gzip on;") && read(conf).contains("expires 7d;")
                && !SiteConfig.byHand(site) && read(Path.of(copy).resolve(site + ".conf")).equals(was) && historyHas(site, "gzip on;") && shown(site) == null);
        check("  and the start after: nothing", SiteConfig.ensureAtBoot().isEmpty());

        // Their file kept elsewhere (their configuration in git), and a link to it in nginx's folder
        Path kept = Files.writeString(Files.createDirectories(sites.getParent().resolve("git")).resolve("site.conf"), was);
        Files.setPosixFilePermissions(kept.getParent(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.delete(conf);
        Files.createSymbolicLink(conf, kept);
        check("a link to a file of theirs: still a site, and shown", VirtualHost.exists(site) && SiteConfig.byHand(site) && shown(site) != null);
        check("  the start leaves it", SiteConfig.ensureAtBoot().isEmpty() && Files.isSymbolicLink(conf) && read(kept).equals(was));
        o = SiteConfig.write(site, SiteConfig.settings(site).withCaching(14), true);
        check("  a change from the page goes in their file, and the link stays (" + o.why() + ")", o.ok() && Files.isSymbolicLink(conf) && read(kept).equals(was.replace("expires 7d;", "expires 14d;")));
        nginx.ok = false;
        o = SiteConfig.write(site, SiteConfig.settings(site).withCaching(7), true);
        nginx.ok = true;
        check("  one nginx refuses: their file as it was", !o.ok() && Files.isSymbolicLink(conf) && read(kept).equals(was.replace("expires 7d;", "expires 14d;")));
        HandEdits.use(SiteConfig.place(site));
        check("  \"Use the panel's\": the panel's file in the link's place, theirs not touched", !Files.isSymbolicLink(conf) && !read(conf).contains("gzip on;")
                && read(kept).equals(was.replace("expires 7d;", "expires 14d;")) && shown(site) == null);
        check("c, the panel's lines changed from a page before it was ever drawn: only those", SiteConfig.write("c.example.net", SiteConfig.settings("c.example.net").withCaching(3), true).ok()
                && read(v.resolve("c.example.net.conf")).contains("expires 3d;") && read(v.resolve("c.example.net.conf")).contains("proxy_pass http://127.0.0.1:8080;"));
    }

    static boolean historyHas(String domain, String text) throws Exception {
        Path h = VirtualHost.vhosts.resolveSibling("vhost-history").resolve(domain);
        if (!Files.isDirectory(h)) return false;
        try (Stream<Path> s = Files.list(h)) {
            for (Path p : s.toList()) if (read(p).contains(text)) return true;
        }
        return false;
    }

    // ===================== 7 =====================

    static void sources() throws Exception {
        System.out.println("\n== 7. In the sources (run from the project's folder) ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web");
        Pattern writes = Pattern.compile("(Files\\.write(String)?|writeAtomically|AtomicReplace\\.text)\\(\\s*(conf|vhostPath|confPath|configPath|vhostFile)\\b");
        List<String> writers = new ArrayList<>();
        try (Stream<Path> s = Files.walk(src)) {
            for (Path p : s.filter(x -> x.toString().endsWith(".java")).toList()) {
                String t = read(p), name = p.getFileName().toString();
                if (name.equals("SiteConfig.java")) continue;
                if (writes.matcher(t).find() && (t.contains("vhosts.resolve(") || t.contains("VirtualHost.VHOSTS"))) writers.add(name);
                if (t.contains("withSocket(") || t.contains("Nginx_VhostScript") || t.contains("VhostHardening") || t.contains("VhostIpv6.run(")) writers.add(name + " (an old writer)");
            }
        }
        check("nothing but SiteConfig writes a site's nginx file: " + writers, writers.isEmpty());
        String start = read(src.resolve("RootPartStart.java"));
        check("every start draws the sites' files, after their copies of before are moved", start.indexOf("SiteConfig.ensureAtBoot();") > start.indexOf("VhostHistory.ensureAtBoot(")
                && start.indexOf("VhostHistory.ensureAtBoot(") > 0);
        check("  SiteUpdate and the Let's Encrypt renewals through SiteCertificateInstall, which draws with SiteConfig",
                read(src.resolve("system/SiteUpdate.java")).contains("SiteCertificateInstall.install(")
                        && read(src.resolve("system/SiteAcme.java")).contains("SiteCertificateInstall.install(")
                        && read(src.resolve("system/SiteCertificateInstall.java")).contains("SiteConfig.writeCertificate(domain, settings, false)"));
        for (String f : List.of("system/SiteMaking", "system/SiteOps", "system/SiteChecker"))
            check("  " + f + " changes a site's file through SiteConfig", read(src.resolve(f + ".java")).contains("SiteConfig.write("));
        check("  isolation and the PHP move too", read(src.resolve("system/SiteUser.java")).contains("SiteConfig.write(domain, settings.withPhpSocket(socket), false)")
                && read(src.resolve("system/SitePhp.java")).contains("SiteConfig.write(domain, drawnFrom.withPhpSocket(socket(to, u.name())), false)"));
        check("a deleted site's settings forgotten", read(src.resolve("system/VirtualHost.java")).contains("SiteConfig.forget(vhost);"));
        String create = read(src.resolve("system/SiteMaking.java"));
        int drawn = create.indexOf("SiteConfig.Outcome drawn = SiteConfig.write(safeDomain,"), ok = create.indexOf("if (!drawn.ok()) {", drawn),
                undo = create.indexOf("String undone = undoCreation(safeDomain, Paths.get(basePath, safeDomain), folderThere);", ok);
        check("a new site's file nginx refuses: the making undone", drawn > 0 && ok > drawn && undo > ok);
        String checker = read(src.resolve("system/SiteChecker.java"));
        check("the site check says the lines not kept, and its fix notes them as seen", checker.contains("SiteConfig.notKeptNote(domain)")
                && checker.contains("SiteConfig.notKeptSeen(domain)"));
    }
}
