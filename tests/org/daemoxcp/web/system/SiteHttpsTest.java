package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * VHOST-OVERHAUL.md stage 3, the sites' HTTPS of today (05/12/2026):
 *
 *  1. the template: today's file byte for byte; TLS as Mozilla's intermediate profile (guidelines 6.0); h2; OCSP
 *     stapling only with a responder, its name servers only when it has a name; the headers each as the site has them,
 *     HSTS always, preload only when asked, all again where caching adds its own; immutable only for an address with a
 *     version (the regular expressions tried); fastcgi's timeout as the pool's; no HTTP_PROXY;
 *  2. the guard: set, if, add_header and resolver only as the template writes them;
 *  3. read back: the headers of a stage 3 file, the defaults for a file of before;
 *  4. TlsProfile: the groups by nginx's OpenSSL, asked once nginx has answered;
 *  5. SiteChain: the chain sent with the certificate, the stapling file (the chain and the system's roots), the
 *     responder's address read from real certificates, never through a link, the name servers;
 *  6. NginxRealIp: the file, the include of the panel's folder, nginx refusing put back, a folder that is a link left;
 *  7. the page's API: only four real booleans;
 *  8. in the sources: the route and its gate, the start's order, Cloudflare's list, the health page's single nginx.conf;
 *  9. a real nginx (root on FreeBSD, nginx and openssl there): nginx -t of the drawn files; h2; CBC, groups outside the
 *     profile and the server's order refused; a name of no site refused; the chain sent (the client knows only the
 *     root); OCSP stapling with a delegated responder; the headers on pages, errors and static files; immutable by
 *     version; the visitor's address from CF-Connecting-IP only from a trusted range; preload switched on.
 *
 * Run as root on the VM, from the project's folder (section 8 reads src/):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteHttpsTest
 */
public class SiteHttpsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final boolean ROOT = "root".equals(System.getProperty("user.name"));
    static final boolean FREEBSD = System.getProperty("os.name", "").toLowerCase().contains("freebsd");
    static final Path SRC = Path.of("src/main/java/org/daemoxcp/web");
    static final Path NGINX = Path.of("/usr/local/sbin/nginx");
    static final String D = "shop.example.net";
    static final String USER = "shop_example_net";
    static final Path HP = Path.of("/home/panel");

    /** Today's file for shop.example.net: an alias, no IPv6, a chain, stapling with two name servers, caching 30 days. */
    static final String TODAY = String.join("\n",
            "server {",
            "    listen 443 ssl;",
            "    http2 on;",
            "    server_name shop.example.net www.shop.example.net;",
            "    ",
            "    # The certificate with its chain, and its key",
            "    ssl_certificate /home/panel/shop.example.net/ssl/shop.example.net.fullchain.crt;",
            "    ssl_certificate_key /home/panel/shop.example.net/ssl/shop.example.net.key;",
            "    ",
            "    # TLS: Mozilla's intermediate profile (guidelines 6.0)",
            "    ssl_protocols TLSv1.2 TLSv1.3;",
            "    ssl_ecdh_curve X25519MLKEM768:X25519:prime256v1:secp384r1;",
            "    ssl_ciphers ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:"
                    + "ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305;",
            "    ssl_prefer_server_ciphers off;",
            "    ssl_session_timeout 1d;",
            "    ssl_session_cache shared:MozSSL:10m;",
            "    ssl_session_tickets off;",
            "    # OCSP stapling: the certificate names a responder, whose signed answer goes with the handshake",
            "    ssl_stapling on;",
            "    ssl_stapling_verify on;",
            "    ssl_trusted_certificate /home/panel/shop.example.net/ssl/shop.example.net.ocsp.crt;",
            "    resolver 1.1.1.1 1.0.0.1 valid=300s ipv6=off;",
            "    ",
            "    # Always and only HTTPS, the subdomains too, for two years",
            "    add_header Strict-Transport-Security \"max-age=63072000; includeSubDomains\" always;",
            "    add_header X-Content-Type-Options \"nosniff\" always;",
            "    add_header Referrer-Policy \"strict-origin-when-cross-origin\" always;",
            "    add_header X-Frame-Options \"SAMEORIGIN\" always;",
            "    # A static file whose address carries a version (a hash in its name, ?v= or ?ver=) never changes: immutable",
            "    set $daemoxcp_immutable \"\";",
            "    if ($uri ~* \"[.-](?=[0-9a-f]*[a-f])(?=[0-9a-f]*[0-9])[0-9a-f]{8,}\\.[a-z0-9]+$\") { set $daemoxcp_immutable \"public, immutable\"; }",
            "    if ($args ~* \"(^|&)(v|ver)=[^&]\") { set $daemoxcp_immutable \"public, immutable\"; }",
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
            "        # As long as the site's pool lets a request run (request_terminate_timeout); nginx's own is 60 s",
            "        fastcgi_read_timeout 300s;",
            "        fastcgi_param PHP_VALUE \"display_errors=Off\\nlog_errors=On\\nerror_reporting=E_ALL & ~E_DEPRECATED\";",
            "        fastcgi_param SCRIPT_FILENAME $document_root$fastcgi_script_name;",
            "        include fastcgi_params;",
            "        # A request's Proxy header never reaches PHP as HTTP_PROXY (httpoxy)",
            "        fastcgi_param HTTP_PROXY \"\";",
            "    }",
            "    ",
            "    # Static files",
            "    location ~* \\.(js|css|png|jpg|jpeg|gif|ico|svg|woff|woff2|ttf|otf|eot|mp3|mp4|wav|webm|ogg|ogv|pdf|webp)$ {",
            "        try_files $uri =404;",
            "        expires 30d;",
            "        add_header Cache-Control $daemoxcp_immutable;",
            "        # The server's headers again: an add_header here replaces them",
            "        add_header Strict-Transport-Security \"max-age=63072000; includeSubDomains\" always;",
            "        add_header X-Content-Type-Options \"nosniff\" always;",
            "        add_header Referrer-Policy \"strict-origin-when-cross-origin\" always;",
            "        add_header X-Frame-Options \"SAMEORIGIN\" always;",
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

    /** Mozilla's intermediate profile, guidelines 6.0 (ciphers.openssl, tls_versions, tls_curves), as published. */
    static final List<String> MOZILLA_CIPHERS = List.of("ECDHE-ECDSA-AES128-GCM-SHA256", "ECDHE-RSA-AES128-GCM-SHA256", "ECDHE-ECDSA-AES256-GCM-SHA384",
            "ECDHE-RSA-AES256-GCM-SHA384", "ECDHE-ECDSA-CHACHA20-POLY1305", "ECDHE-RSA-CHACHA20-POLY1305");

    static Path base;

    public static void main(String[] args) throws Exception {
        base = Files.createTempDirectory(Path.of(Files.isDirectory(Path.of("/var/tmp")) ? "/var/tmp" : System.getProperty("java.io.tmpdir")), "site-https");
        Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwxr-xr-x"));
        List<Path> keepRoots = SiteChain.systemRoots;
        Path keepResolv = SiteChain.resolvConf;
        try {
            template();
            guard();
            readBack();
            tlsProfile();
            Pki pki = Pki.make(base.resolve("pki"));
            siteChain(pki);
            anchorInChain();
            realIp();
            api();
            sources();
            realNginx(pki);
        } finally {
            SiteChain.systemRoots = keepRoots;
            SiteChain.resolvConf = keepResolv;
            delete(base);
        }
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    static String render(SiteConfig.Settings s, SiteConfig.Env e) {
        return SiteConfig.render(D, s, e);
    }

    // ===================== 1 =====================

    static void template() {
        System.out.println("== 1. The template ==");
        SiteConfig.Settings s = new SiteConfig.Settings("www." + D, 30, "production", null);
        String t = render(s, new SiteConfig.Env(HP, false, true, TlsProfile.GROUPS, List.of("1.1.1.1", "1.0.0.1")));
        check("today's file, byte for byte (h2, the chain, Mozilla's profile, stapling, the headers, caching by version, fastcgi)", t.equals(TODAY));
        if (!t.equals(TODAY)) {
            String[] a = t.split("\n", -1), b = TODAY.split("\n", -1);
            for (int i = 0; i < Math.min(a.length, b.length); i++)
                if (!a[i].equals(b[i])) { System.out.println("    line " + (i + 1) + ": drawn [" + a[i] + "] expected [" + b[i] + "]"); break; }
        }
        check("Mozilla's intermediate profile 6.0: TLS 1.2 and 1.3, its six suites in its order, its four groups",
                TlsProfile.PROTOCOLS.equals("TLSv1.2 TLSv1.3") && List.of(TlsProfile.CIPHERS.split(":")).equals(MOZILLA_CIPHERS)
                        && TlsProfile.GROUPS.equals("X25519MLKEM768:X25519:prime256v1:secp384r1")
                        && TlsProfile.GROUPS_CLASSIC.equals("X25519:prime256v1:secp384r1"));
        check("  every suite with forward secrecy and an AEAD (ECDHE, GCM or ChaCha20): no CBC, no RSA key exchange, no DHE",
                MOZILLA_CIPHERS.stream().allMatch(c -> c.startsWith("ECDHE-") && (c.contains("-GCM-") || c.endsWith("-CHACHA20-POLY1305"))));
        check("  the client's order (ssl_prefer_server_ciphers off), sessions of a day in a shared cache, no tickets",
                t.contains("    ssl_prefer_server_ciphers off;\n    ssl_session_timeout 1d;\n    ssl_session_cache shared:MozSSL:10m;\n    ssl_session_tickets off;\n"));
        String classic = render(s, new SiteConfig.Env(HP, false, true, TlsProfile.GROUPS_CLASSIC, null));
        check("an nginx with an OpenSSL before 3.5: the groups without X25519MLKEM768", classic.contains("    ssl_ecdh_curve X25519:prime256v1:secp384r1;\n"));
        check("h2 right after the addresses, on IPv6 too", t.contains("    listen 443 ssl;\n    http2 on;\n")
                && render(s, new SiteConfig.Env(HP, true, false)).contains("    listen 443 ssl;\n    listen [::]:443 ssl;\n    http2 on;\n"));

        String none = render(s, new SiteConfig.Env(HP, false, false, TlsProfile.GROUPS, null));
        check("no chain: the certificate as it is; no responder: neither stapling, nor its file, nor a resolver",
                none.contains("    ssl_certificate /home/panel/" + D + "/ssl/" + D + ".crt;\n") && none.contains("    # The certificate, and its key\n")
                        && !none.contains("ssl_stapling") && !none.contains("ssl_trusted_certificate") && !none.contains("resolver"));
        String byNumber = render(s, new SiteConfig.Env(HP, false, true, TlsProfile.GROUPS, List.of()));
        check("a responder at an address: stapling without a resolver",
                byNumber.contains("    ssl_stapling on;\n    ssl_stapling_verify on;\n    ssl_trusted_certificate /home/panel/" + D + "/ssl/" + D + ".ocsp.crt;\n    \n")
                        && !byNumber.contains("resolver"));
        check("  IPv6 on the machine: the resolver may answer with IPv6 addresses (no ipv6=off)",
                render(s, new SiteConfig.Env(HP, true, true, TlsProfile.GROUPS, List.of("1.1.1.1", "[2606:4700:4700::1111]")))
                        .contains("    resolver 1.1.1.1 [2606:4700:4700::1111] valid=300s;\n"));

        int combos = 0, right = 0;
        for (int bits = 0; bits < 16; bits++)
            for (int days : new int[] { 0, 7 }) {
                SiteConfig.Headers h = new SiteConfig.Headers((bits & 1) != 0, (bits & 2) != 0, (bits & 4) != 0, (bits & 8) != 0);
                String f = render(s.withCaching(days).withHeaders(h), new SiteConfig.Env(HP, false, false));
                int times = days > 0 ? 2 : 1;
                combos++;
                if (count(f, "add_header Strict-Transport-Security \"max-age=63072000; includeSubDomains" + (h.hstsPreload() ? "; preload" : "") + "\" always;") == times
                        && count(f, "Strict-Transport-Security") == times
                        && count(f, SiteConfig.NOSNIFF) == (h.noSniff() ? times : 0) && count(f, SiteConfig.REFERRER) == (h.referrerPolicy() ? times : 0)
                        && count(f, SiteConfig.FRAMES) == (h.frameOptions() ? times : 0)
                        && f.contains("    # Always and only HTTPS, the subdomains too, for two years" + (h.hstsPreload() ? "; in the browsers' preload list" : "") + "\n"))
                    right++;
            }
        check(combos + " combinations of headers and caching: HSTS always (preload only when asked), each other header only when on, all of them again in the caching block (" + right + ")",
                right == combos);
        check("the defaults: the three headers on, preload off", SiteConfig.Headers.DEFAULT.equals(new SiteConfig.Headers(true, true, true, false)));

        String noCache = render(s.withCaching(0), new SiteConfig.Env(HP, false, false));
        check("no caching: no expires, no immutable lines, no Cache-Control", !noCache.contains("expires") && !noCache.contains("daemoxcp_immutable")
                && !noCache.contains("Cache-Control"));
        check("  caching: Cache-Control from the variable only (never immutable for every static file, as before)",
                !t.contains("\"public, immutable\";\n") && count(t, "add_header Cache-Control") == 1 && t.contains("        " + SiteConfig.CACHE_CONTROL + "\n"));

        Pattern name = Pattern.compile(between(SiteConfig.IMMUTABLE_BY_NAME, "~* \"", "\") {"), Pattern.CASE_INSENSITIVE);
        Pattern query = Pattern.compile(between(SiteConfig.IMMUTABLE_BY_QUERY, "~* \"", "\") {"), Pattern.CASE_INSENSITIVE);
        List<String> versioned = List.of("/app.3f9a1c2b.js", "/assets/main-0123abcd.css", "/x/chunk.0a1b2c3d4e5f.woff2", "/LOGO.ABCDEF12.PNG");
        List<String> plain = List.of("/style.css", "/photo-20241201.jpg", "/deadbeef1.js", "/a.abcdefab.js", "/build.1234567.js", "/img/0a1b2c3d.svg.bak",
                "/report-2025.pdf", "/a.0a1b2c3d/style.css");
        check("immutable by name: a hash of at least 8 hexadecimal characters, letters and digits, after . or - (" + versioned + ")",
                versioned.stream().allMatch(u -> name.matcher(u).find()));
        check("  not a plain name, a date, a word of letters, a short hash, a hash in a folder (" + plain + ")",
                plain.stream().noneMatch(u -> name.matcher(u).find()));
        check("immutable by query: v= or ver= with a value, anywhere in the query",
                List.of("v=1", "ver=6.4.2", "x=1&v=abc", "a=b&ver=1&c=d").stream().allMatch(q -> query.matcher(q).find())
                        && List.of("", "v=", "nav=1", "v2=1", "x=1&ver=", "version=1").stream().noneMatch(q -> query.matcher(q).find()));

        int php = t.indexOf("    location ~ \\.php$ {"), include = t.indexOf("        include fastcgi_params;", php), proxy = t.indexOf("        fastcgi_param HTTP_PROXY \"\";", php),
                end = t.indexOf("    }", php);
        check("PHP: HTTP_PROXY set empty after fastcgi_params, in its location (httpoxy)", php > 0 && include > php && proxy > include && proxy < end);
        check("  nginx waits for PHP as long as the pool lets a request run (" + SiteUser.REQUEST_SECONDS + " s)",
                t.contains("        fastcgi_read_timeout " + SiteUser.REQUEST_SECONDS + "s;\n")
                        && SiteUser.POOL_LIMITS.startsWith("request_terminate_timeout = " + SiteUser.REQUEST_SECONDS + "s\n"));
        check("  PHP's production settings without E_STRICT (deprecated since PHP 8.4); the old text still read as production",
                SiteConfig.PHP_ERRORS.get("production").equals("display_errors=Off\\nlog_errors=On\\nerror_reporting=E_ALL & ~E_DEPRECATED")
                        && SiteConfig.read(t.replace(SiteConfig.PHP_ERRORS.get("production"), SiteConfig.PRODUCTION_BEFORE), D).phpErrors().equals("production"));
        check("the default server for 443 has the same profile (it meets the handshake first)",
                DefaultTlsServer.text(false, TlsProfile.GROUPS).contains(String.join("\n", TlsProfile.lines(TlsProfile.GROUPS)) + "\n}"));
    }

    static String between(String s, String from, String to) {
        int a = s.indexOf(from) + from.length();
        return s.substring(a, s.indexOf(to, a));
    }

    static int count(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) n++;
        return n;
    }

    // ===================== 2 =====================

    static void guard() {
        System.out.println("\n== 2. The guard ==");
        SiteConfig.Settings s = new SiteConfig.Settings("www." + D, 30, "production", null, new SiteConfig.Headers(true, true, true, true));
        String ok = render(s, new SiteConfig.Env(HP, true, true, TlsProfile.GROUPS, List.of("1.1.1.1", "[2606:4700:4700::1111]")));
        check("the template's file with every line of stage 3: nothing to say (" + SiteConfig.guard(ok, D, HP, USER) + ")", SiteConfig.guard(ok, D, HP, USER).isEmpty());
        String[][] bad = {
                { "a set of another variable", ok.replace(SiteConfig.IMMUTABLE_UNSET, "set $document_root \"/etc\";") },
                { "the panel's set with more after it", ok.replace(SiteConfig.IMMUTABLE_UNSET, SiteConfig.IMMUTABLE_UNSET + " root /;") },
                { "an if of its own", ok.replace(SiteConfig.IMMUTABLE_BY_QUERY, "if ($args ~* \"x\") { return 302 https://example.org/; }") },
                { "the panel's if with another expression", ok.replace(SiteConfig.IMMUTABLE_BY_NAME, SiteConfig.IMMUTABLE_BY_NAME.replace("{8,}", "{1,}")) },
                { "an add_header of its own", ok.replace(SiteConfig.NOSNIFF, "add_header Set-Cookie \"admin=1\" always;") },
                { "HSTS shorter", ok.replace("max-age=63072000; includeSubDomains; preload", "max-age=60") },
                { "a resolver by name", ok.replace("resolver 1.1.1.1", "resolver dns.example.net") },
                { "a resolver with an option the template does not write", ok.replace("valid=300s", "valid=300s status_zone=x") },
                { "a resolver with a zone", ok.replace("resolver 1.1.1.1", "resolver fe80::1%vtnet0") },
                { "a resolver's IPv6 address without brackets", ok.replace("[2606:4700:4700::1111]", "2606:4700:4700::1111") },
                { "a resolver of options only", ok.replace("resolver 1.1.1.1 [2606:4700:4700::1111] valid=300s;", "resolver valid=300s;") },
                { "the stapling file outside the site", ok.replace("ssl_trusted_certificate " + HP + "/" + D + "/ssl/" + D + ".ocsp.crt;", "ssl_trusted_certificate /etc/ssl/cert.pem;") },
                { "a responder of its own (ssl_stapling_responder)", ok.replace("    ssl_stapling_verify on;", "    ssl_stapling_verify on;\n    ssl_stapling_responder http://127.0.0.1:2096/;") },
                { "a stapling answer from a file (ssl_stapling_file)", ok.replace("    ssl_stapling on;", "    ssl_stapling on;\n    ssl_stapling_file /etc/master.passwd;") } };
        for (String[] b : bad) {
            List<String> why = SiteConfig.guard(b[1], D, HP, USER);
            check(b[0] + ": refused (" + why + ")", !b[1].equals(ok) && !why.isEmpty());
        }
        check("name servers: an IPv4 address, an IPv6 one in brackets; nothing else",
                SiteConfig.nameServer("1.1.1.1") && SiteConfig.nameServer("[2606:4700:4700::1111]") && !SiteConfig.nameServer("2606:4700:4700::1111")
                        && !SiteConfig.nameServer("[1.1.1.1]") && !SiteConfig.nameServer("localhost") && !SiteConfig.nameServer("[fe80::1%vtnet0]")
                        && !SiteConfig.nameServer("1.1.1.1;") && !SiteConfig.nameServer("[::ffff:1.1.1.1]") && !SiteConfig.nameServer(" 1.1.1.1")
                        && !SiteConfig.nameServer("[]") && !SiteConfig.nameServer("1.1.1"));
    }

    // ===================== 3 =====================

    static void readBack() {
        System.out.println("\n== 3. Read back ==");
        int right = 0;
        for (int bits = 0; bits < 16; bits++) {
            SiteConfig.Headers h = new SiteConfig.Headers((bits & 1) != 0, (bits & 2) != 0, (bits & 4) != 0, (bits & 8) != 0);
            if (SiteConfig.read(render(new SiteConfig.Settings("", bits % 2 == 0 ? 0 : 30, "production", null, h), new SiteConfig.Env(HP, false, false)), D).headers().equals(h))
                right++;
        }
        check("the 16 combinations of headers read back from their files (" + right + ")", right == 16);
        String before = SiteConfigTest.FIXTURE.replace("    add_header Strict-Transport-Security", "    add_header X-Frame-Options \"SAMEORIGIN\" always;\n    add_header Strict-Transport-Security");
        check("a file of before (no h2): the defaults, whatever headers it has", SiteConfig.read(SiteConfigTest.FIXTURE, D).headers().equals(SiteConfig.Headers.DEFAULT)
                && SiteConfig.read(before, D).headers().equals(SiteConfig.Headers.DEFAULT));
    }

    // ===================== 4 =====================

    static void tlsProfile() {
        System.out.println("\n== 4. TlsProfile ==");
        String v359 = "nginx version: nginx/1.30.7\nbuilt with OpenSSL 3.5.9 1 Jul 2026\nTLS SNI support enabled\n";
        check("nginx -V of the VM (OpenSSL 3.5.9): the profile's groups", TlsProfile.groupsFor(v359).equals(TlsProfile.GROUPS));
        check("  built with 3.5, running with 3.0: the classic ones (the running one decides)",
                TlsProfile.groupsFor("built with OpenSSL 3.5.0 8 Apr 2025 (running with OpenSSL 3.0.15 3 Sep 2024)").equals(TlsProfile.GROUPS_CLASSIC));
        check("  built with 3.0 running with 3.5: the profile's", TlsProfile.groupsFor("built with OpenSSL 3.0.15 (running with OpenSSL 3.5.1)").equals(TlsProfile.GROUPS));
        check("  OpenSSL 3.4, 1.1.1: classic; 4.0: the profile's; nothing said, null: classic",
                TlsProfile.groupsFor("built with OpenSSL 3.4.1").equals(TlsProfile.GROUPS_CLASSIC) && TlsProfile.groupsFor("built with OpenSSL 1.1.1w").equals(TlsProfile.GROUPS_CLASSIC)
                        && TlsProfile.groupsFor("built with OpenSSL 4.0.0").equals(TlsProfile.GROUPS) && TlsProfile.groupsFor("").equals(TlsProfile.GROUPS_CLASSIC)
                        && TlsProfile.groupsFor(null).equals(TlsProfile.GROUPS_CLASSIC));
        var keep = TlsProfile.nginxVersion;
        int[] asked = { 0 };
        String[] answer = { "" };
        try {
            TlsProfile.nginxVersion = () -> { asked[0]++; return answer[0]; };
            TlsProfile.forget();
            String g1 = TlsProfile.groups(), g2 = TlsProfile.groups();
            boolean again = asked[0] == 2;
            answer[0] = v359;
            String g3 = TlsProfile.groups(), g4 = TlsProfile.groups();
            check("nginx not there yet: classic, asked again each time; once it answers: its groups, asked no more",
                    g1.equals(TlsProfile.GROUPS_CLASSIC) && g2.equals(TlsProfile.GROUPS_CLASSIC) && again && g3.equals(TlsProfile.GROUPS) && g4.equals(TlsProfile.GROUPS)
                            && asked[0] == 3);
            TlsProfile.nginxVersion = () -> { throw new IllegalStateException("no nginx"); };
            TlsProfile.forget();
            check("  nginx -V failing: classic", TlsProfile.groups().equals(TlsProfile.GROUPS_CLASSIC));
        } finally {
            TlsProfile.nginxVersion = keep;
            TlsProfile.forget();
        }
        check("the profile's lines as a server's", TlsProfile.lines("G").equals(List.of("    ssl_protocols TLSv1.2 TLSv1.3;", "    ssl_ecdh_curve G;",
                "    ssl_ciphers " + TlsProfile.CIPHERS + ";", "    ssl_prefer_server_ciphers off;")));
    }

    // ===================== 5 =====================

    /** A root, an intermediate, leaves and an OCSP responder's certificate, made with openssl. */
    record Pki(Path dir, String root, String inter, String leaf, String named, String bare, String ftp) {
        static final String SITE = "site.https.test";

        static Pki make(Path dir) throws Exception {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("ext.cnf"), String.join("\n",
                    "[ca]", "basicConstraints=critical,CA:true", "keyUsage=critical,keyCertSign,cRLSign",
                    "[leaf]", "basicConstraints=CA:false", "subjectAltName=DNS:" + SITE, "authorityInfoAccess=OCSP;URI:http://127.0.0.1:18899",
                    "extendedKeyUsage=serverAuth",
                    "[named]", "basicConstraints=CA:false", "subjectAltName=DNS:named.https.test", "authorityInfoAccess=OCSP;URI:http://ocsp.https.test/path,caIssuers;URI:http://ca.https.test/inter.crt",
                    "[bare]", "basicConstraints=CA:false", "subjectAltName=DNS:bare.https.test",
                    "[ftp]", "basicConstraints=CA:false", "subjectAltName=DNS:ftp.https.test", "authorityInfoAccess=OCSP;URI:ftp://ocsp.https.test/",
                    "[resp]", "basicConstraints=CA:false", "extendedKeyUsage=OCSPSigning", "keyUsage=critical,digitalSignature", ""));
            ssl(dir, "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", "root.key", "-out", "root.crt",
                    "-subj", "/CN=Https Test Root", "-days", "30", "-addext", "basicConstraints=critical,CA:true", "-addext", "keyUsage=critical,keyCertSign,cRLSign");
            issue(dir, "inter", "/CN=Https Test Intermediate", "root", "ca");
            issue(dir, "leaf", "/CN=" + SITE, "inter", "leaf");
            issue(dir, "named", "/CN=named.https.test", "inter", "named");
            issue(dir, "bare", "/CN=bare.https.test", "inter", "bare");
            issue(dir, "resp", "/CN=Https Test Responder", "inter", "resp");
            issue(dir, "ftp", "/CN=ftp.https.test", "inter", "ftp");
            String serial = ssl(dir, "x509", "-in", "leaf.crt", "-noout", "-serial").trim().replace("serial=", "");
            String expiry = ZonedDateTime.now(ZoneOffset.UTC).plusDays(20).format(DateTimeFormatter.ofPattern("yyMMddHHmmss")) + "Z";
            Files.writeString(dir.resolve("index.txt"), "V\t" + expiry + "\t\t" + serial + "\tunknown\t/CN=" + SITE + "\n");
            return new Pki(dir, read(dir.resolve("root.crt")), read(dir.resolve("inter.crt")), read(dir.resolve("leaf.crt")), read(dir.resolve("named.crt")),
                    read(dir.resolve("bare.crt")), read(dir.resolve("ftp.crt")));
        }

        static void issue(Path dir, String name, String subject, String ca, String ext) throws Exception {
            ssl(dir, "req", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", name + ".key", "-out", name + ".csr", "-subj", subject);
            ssl(dir, "x509", "-req", "-in", name + ".csr", "-CA", ca + ".crt", "-CAkey", ca + ".key", "-CAcreateserial", "-out", name + ".crt", "-days", "20",
                    "-extfile", "ext.cnf", "-extensions", ext);
        }

        static String ssl(Path dir, String... args) throws Exception {
            List<String> cmd = new ArrayList<>(List.of("openssl"));
            cmd.addAll(List.of(args));
            Run r = run(dir, null, 30, cmd.toArray(new String[0]));
            if (r.code != 0) throw new IllegalStateException("openssl " + args[0] + " failed: " + r.out);
            return r.out;
        }
    }

    /**
     * A chain that ends with the trusted root itself (Let's Encrypt's may), the root's own dates past: the path stops
     * before it, so the trust store decides, as for any anchor (PKIX does not read an anchor's dates). With the root kept
     * in the path its dates would refuse a certificate every browser takes.
     */
    static void anchorInChain() throws Exception {
        System.out.println("\n== 5b. A chain ending with its root ==");
        Path dir = Files.createDirectories(base.resolve("anchor"));
        Files.writeString(dir.resolve("ext.cnf"), String.join("\n", "[ca]", "basicConstraints=critical,CA:true", "keyUsage=critical,keyCertSign,cRLSign",
                "[leaf]", "basicConstraints=CA:false", "subjectAltName=DNS:anchor.https.test", "extendedKeyUsage=serverAuth", ""));
        Pki.ssl(dir, "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", "root.key", "-out", "root.crt",
                "-subj", "/CN=Anchor Test Root", "-days", "2", "-addext", "basicConstraints=critical,CA:true", "-addext", "keyUsage=critical,keyCertSign,cRLSign");
        for (String[] c : new String[][] { { "inter", "/CN=Anchor Test Intermediate", "root", "ca" }, { "leaf", "/CN=anchor.https.test", "inter", "leaf" } }) {
            Pki.ssl(dir, "req", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", c[0] + ".key", "-out", c[0] + ".csr", "-subj", c[1]);
            Pki.ssl(dir, "x509", "-req", "-in", c[0] + ".csr", "-CA", c[2] + ".crt", "-CAkey", c[2] + ".key", "-CAcreateserial", "-out", c[0] + ".crt",
                    "-days", "20", "-extfile", "ext.cnf", "-extensions", c[3]);
        }
        String root = read(dir.resolve("root.crt")), inter = read(dir.resolve("inter.crt")), leaf = read(dir.resolve("leaf.crt"));
        List<Path> keep = SiteChain.systemRoots;
        Instant later = Instant.now().plus(Duration.ofDays(5));
        try {
            SiteChain.systemRoots = List.of(dir.resolve("root.crt"));
            check("the root trusted, its dates past, the others' not: trusted with the chain, and with the root at its end too",
                    SiteCertificateCheck.untrusted(leaf, inter, later) == null && SiteCertificateCheck.untrusted(leaf, inter + root, later) == null);
            check("  the leaf's own dates past: refused", SiteCertificateCheck.untrusted(leaf, inter + root, Instant.now().plus(Duration.ofDays(30))) != null);
            SiteChain.systemRoots = List.of(base.resolve("pki").resolve("root.crt"));
            check("  that root not trusted: refused, with or without it in the chain", SiteCertificateCheck.untrusted(leaf, inter + root, Instant.now()) != null
                    && SiteCertificateCheck.untrusted(leaf, inter, Instant.now()) != null);
        } finally {
            SiteChain.systemRoots = keep;
        }
    }

    static void siteChain(Pki pki) throws Exception {
        System.out.println("\n== 5. SiteChain ==");
        check("the responder read from a real certificate (" + SiteChain.ocspUrl(pki.leaf) + "), with caIssuers beside it, none, a root's none",
                "http://127.0.0.1:18899".equals(SiteChain.ocspUrl(pki.leaf)) && "http://ocsp.https.test/path".equals(SiteChain.ocspUrl(pki.named))
                        && SiteChain.ocspUrl(pki.bare) == null && SiteChain.ocspUrl(pki.root) == null);
        check("  a responder that is not http(s) (ftp://): none", SiteChain.ocspUrl(pki.ftp) == null);
        check("  a block that is no certificate, a text without one: none",
                SiteChain.ocspUrl("-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n") == null && SiteChain.ocspUrl("garbage") == null);
        check("the responder's host: a name, an IPv6 address without brackets, none for a bad address",
                "ocsp.https.test".equals(SiteChain.host("http://ocsp.https.test/path")) && "2001:db8::1".equals(SiteChain.host("http://[2001:db8::1]:8080/x"))
                        && SiteChain.host("http://") == null);
        String b64 = pki.leaf.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s+", "");
        StringBuilder wide = new StringBuilder("junk before\r\n-----BEGIN CERTIFICATE-----\r\n");
        for (int i = 0; i < b64.length(); i += 76) wide.append(b64, i, Math.min(b64.length(), i + 76)).append("\r\n");
        wide.append("-----END CERTIFICATE-----\r\n");
        check("blocks: CRLF and 76 columns read as the same block in 64 columns, each once, nothing outside them",
                SiteChain.blocks(wide.toString()).equals(SiteChain.blocks(pki.leaf)) && SiteChain.blocks(pki.leaf).size() == 1
                        && SiteChain.blocks(pki.leaf + wide + pki.inter).size() == 2 && SiteChain.blocks("no certificate").isEmpty() && SiteChain.blocks(null).isEmpty()
                        && SiteChain.blocks(pki.leaf).get(0).equals(pki.leaf));

        Path resolv = Files.writeString(base.resolve("resolv.conf"),
                "# a comment\nsearch example.net\nnameserver 192.0.2.53\nnameserver fe80::1%vtnet0\nnameserver 2001:db8::53\nnameserver\nnameserver dns.example.net\n"
                        + "nameserver ::ffff:192.0.2.9\n");
        SiteChain.resolvConf = resolv;
        SiteChain.systemRoots = List.of(base.resolve("missing.pem"), pki.dir.resolve("root.crt"));
        check("name servers: addresses only, no zone, no IPv4 written as IPv6, IPv6 in brackets only with IPv6",
                SiteChain.resolvers(resolv, false).equals(List.of("192.0.2.53")) && SiteChain.resolvers(resolv, true).equals(List.of("192.0.2.53", "[2001:db8::53]")));
        Path four = Files.writeString(base.resolve("resolv4.conf"), "nameserver 192.0.2.1\nnameserver 192.0.2.2\nnameserver 192.0.2.3\nnameserver 192.0.2.4\n");
        check("  at most three; a missing file none", SiteChain.resolvers(four, false).size() == 3 && SiteChain.resolvers(base.resolve("nothing"), true).isEmpty());
        check("the system's roots from the first bundle there", SiteChain.roots().equals(SiteChain.blocks(pki.root)));

        Path sites = Files.createDirectories(base.resolve("chain-sites"));
        String d = Pki.SITE;
        Path ssl = Files.createDirectories(sites.resolve(d).resolve("ssl"));
        Path crt = ssl.resolve(d + ".crt"), ca = ssl.resolve(d + ".ca-bundle.crt"), full = ssl.resolve(d + ".fullchain.crt"), ocsp = ssl.resolve(d + ".ocsp.crt");
        Files.writeString(crt, pki.leaf);
        SiteChain.State st = SiteChain.sync(sites, d, false);
        check("the certificate alone: no chain sent, no stapling (its issuer unknown), neither file", !st.chainSent() && st.stapling() == null
                && !Files.exists(full) && !Files.exists(ocsp));
        Files.writeString(ca, pki.inter);
        st = SiteChain.sync(sites, d, false);
        check("with its chain apart: sent (the certificate's block, then the chain's); stapling at an address, no resolver",
                st.chainSent() && st.stapling() != null && st.stapling().isEmpty() && read(full).equals(pki.leaf + pki.inter));
        check("  the stapling file: the chain and the system's roots; both files root's rw-r--r--, as the certificate",
                read(ocsp).equals(pki.inter + pki.root) && perms(full).equals("rw-r--r--") && perms(ocsp).equals("rw-r--r--"));
        long when = Files.getLastModifiedTime(full).toMillis();
        Thread.sleep(1100);
        SiteChain.sync(sites, d, false);
        check("  the same again: not written again", Files.getLastModifiedTime(full).toMillis() == when);
        Files.writeString(ca, pki.leaf + "\n" + pki.inter + pki.inter);
        st = SiteChain.sync(sites, d, false);
        check("a chain pasted with the certificate in it, a block twice: each block once", st.chainSent() && read(full).equals(pki.leaf + pki.inter));
        Files.writeString(ca, pki.leaf);
        st = SiteChain.sync(sites, d, false);
        check("a chain that is only the certificate: nothing sent, no stapling, both files removed", !st.chainSent() && st.stapling() == null
                && !Files.exists(full) && !Files.exists(ocsp));
        Files.writeString(crt, pki.named);
        Files.writeString(ca, pki.inter);
        st = SiteChain.sync(sites, d, false);
        SiteChain.State st6 = SiteChain.sync(sites, d, true);
        check("a responder by name: the name servers (" + st.stapling() + ", with IPv6 " + st6.stapling() + ")",
                List.of("192.0.2.53").equals(st.stapling()) && List.of("192.0.2.53", "[2001:db8::53]").equals(st6.stapling()));
        SiteChain.resolvConf = Files.writeString(base.resolve("resolv-zone.conf"), "nameserver fe80::1%vtnet0\n");
        st = SiteChain.sync(sites, d, true);
        check("  no name server nginx can use: no stapling, its file removed, the chain still sent", st.chainSent() && st.stapling() == null
                && !Files.exists(ocsp) && Files.exists(full));
        SiteChain.resolvConf = resolv;
        Files.writeString(crt, pki.bare);
        st = SiteChain.sync(sites, d, false);
        check("a certificate without a responder: the chain sent, no stapling", st.chainSent() && st.stapling() == null && !Files.exists(ocsp));

        Files.writeString(crt, pki.leaf);
        Path outside = Files.writeString(base.resolve("outside.txt"), "not a certificate\n");
        Files.delete(full);
        Files.createSymbolicLink(full, outside);
        st = SiteChain.sync(sites, d, false);
        check("a link where the chain goes: replaced by the file, never followed (the file it named as it was)",
                st.chainSent() && !Files.isSymbolicLink(full) && read(full).equals(pki.leaf + pki.inter) && read(outside).equals("not a certificate\n"));
        Files.delete(ca);
        st = SiteChain.sync(sites, d, false);
        check("the chain removed: nothing sent, no stapling, both files gone", !st.chainSent() && st.stapling() == null && !Files.exists(full) && !Files.exists(ocsp));

        Path elsewhere = Files.createDirectories(base.resolve("elsewhere"));
        Files.writeString(elsewhere.resolve(d + ".crt"), pki.leaf);
        Files.writeString(elsewhere.resolve(d + ".ca-bundle.crt"), pki.inter);
        Path moved = sites.resolve(d).resolve("ssl-real");
        Files.move(ssl, moved);
        Files.createSymbolicLink(ssl, elsewhere);
        st = SiteChain.sync(sites, d, false);
        boolean nothing;
        try (Stream<Path> s = Files.list(elsewhere)) { nothing = s.count() == 2; }
        check("ssl/ swapped for a link (a jail's root can): nothing read or written through it, drawn without a chain",
                st.equals(SiteChain.State.NONE) && nothing);
        Files.delete(ssl);
        Files.move(moved, ssl);
        Files.writeString(ca, pki.inter + "\n".repeat((int) SiteChain.MAX_PEM));
        st = SiteChain.sync(sites, d, false);
        check("a chain larger than a megabyte: not read, drawn without a chain", st.equals(SiteChain.State.NONE) && !Files.exists(full));
        Files.delete(ca);
        Files.delete(crt);
        check("no certificate: nothing", SiteChain.sync(sites, d, false).equals(SiteChain.State.NONE));
    }

    // ===================== 6 =====================

    static final class FakeNginx implements VirtualHost.Nginx {
        boolean ok = true;
        int probes = 0, reloads = 0;
        @Override public VirtualHost.Outcome probe() { probes++; return new VirtualHost.Outcome(ok, ok ? "test is successful" : "nginx: [emerg] planted"); }
        @Override public VirtualHost.Outcome reload() { reloads++; return new VirtualHost.Outcome(true, ""); }
    }

    static void realIp() throws Exception {
        System.out.println("\n== 6. NginxRealIp ==");
        String t = NginxRealIp.text(List.of("173.245.48.0/20", "1.2.3.4/33", "10.0.0.0/8;evil", "104.16.0.0/13"), List.of("2400:cb00::/32", "::/129", "2a06:98c0::/29 x"));
        check("the file: CF-Connecting-IP, believed only from each range that is one",
                t.endsWith("real_ip_header CF-Connecting-IP;\nset_real_ip_from 173.245.48.0/20;\nset_real_ip_from 104.16.0.0/13;\nset_real_ip_from 2400:cb00::/32;\n")
                        && count(t, "set_real_ip_from") == 3 && !t.contains("evil") && t.startsWith("# Written by "));
        check("  no real_ip_recursive (only the connection's address decides)", !t.contains("recursive"));

        Path dir = base.resolve("realip");
        Path keepDir = NginxRealIp.dir, keepConf = HttpRedirect.nginxConf, keepState = CloudflareRanges.STATE;
        VirtualHost.Nginx keepNginx = VirtualHost.nginx;
        FakeNginx nginx = new FakeNginx();
        try {
            Files.createDirectories(dir);
            HandEdits.in(dir.resolve("notes"));
            NginxRealIp.dir = dir.resolve("daemoxcp-http.d");
            HttpRedirect.nginxConf = dir.resolve("nginx.conf");
            CloudflareRanges.STATE = dir.resolve("cloudflare-ranges.json");
            CloudflareRanges.reload();
            VirtualHost.nginx = nginx;
            Path file = NginxRealIp.dir.resolve(NginxRealIp.FILE);
            check("no nginx.conf (nginx not installed): nothing", NginxRealIp.apply() == null && !Files.exists(NginxRealIp.dir));
            String conf = "http {\n    include mime.types;\n\n    # Include virtual hosts\n    include " + VirtualHost.VHOSTS + "/*.conf;\n}\n";
            Files.writeString(HttpRedirect.nginxConf, conf);
            String r = NginxRealIp.apply();
            check("the panel's nginx.conf (" + r + "): the file with Cloudflare's ranges, the include added once, nginx tested and reloaded",
                    r != null && r.startsWith("DONE") && read(file).equals(NginxRealIp.text(CloudflareRanges.v4(), CloudflareRanges.v6()))
                            && read(HttpRedirect.nginxConf).equals(HttpRedirect.withInclude(conf)) && count(read(HttpRedirect.nginxConf), HttpRedirect.INCLUDE) == 1
                            && nginx.probes == 2 && nginx.reloads == 2);
            check("  the file and nginx.conf rw-r--r--, the folder rwxr-xr-x", perms(file).equals("rw-r--r--") && perms(HttpRedirect.nginxConf).equals("rw-r--r--")
                    && perms(NginxRealIp.dir).equals("rwxr-xr-x"));
            check("  again: nothing, nginx not asked", NginxRealIp.apply() == null && nginx.probes == 2);
            check("  Cloudflare's list unchanged: nothing said after it", NginxRealIp.afterRangesChanged().isEmpty());
            Files.writeString(CloudflareRanges.STATE, new JSONObject().put("v4", new JSONArray(CloudflareRanges.v4().subList(1, CloudflareRanges.v4().size())))
                    .put("v6", new JSONArray(CloudflareRanges.v6())).toString());
            CloudflareRanges.reload();
            String after = NginxRealIp.afterRangesChanged();
            check("Cloudflare's list changed: the file follows (" + after + ")", after.startsWith("; nginx: DONE")
                    && read(file).equals(NginxRealIp.text(CloudflareRanges.v4(), CloudflareRanges.v6())) && nginx.reloads == 3);
            String withInclude = read(HttpRedirect.nginxConf);
            Files.writeString(HttpRedirect.nginxConf, conf);
            r = NginxRealIp.apply();
            check("the include taken out by hand: it stays out (" + r + ")", read(HttpRedirect.nginxConf).equals(conf) && nginx.reloads == 3);
            Files.writeString(HttpRedirect.nginxConf, withInclude);
            Files.writeString(file, read(file) + "# mine\nset_real_ip_from 10.9.0.0/16;\n");
            CloudflareRanges.STATE.toFile().delete();
            CloudflareRanges.reload();
            NginxRealIp.afterRangesChanged();
            check("a range of somebody's in the file: it stays while Cloudflare's change", read(file).endsWith("# mine\nset_real_ip_from 10.9.0.0/16;\n")
                    && read(file).contains("set_real_ip_from " + CloudflareRanges.v4().get(0) + ";"));
            HandEdits.in(dir.resolve("notes-2"));
            Files.delete(file);
            Files.writeString(HttpRedirect.nginxConf, conf);
            nginx.reloads = 2;
            nginx.ok = false;
            r = NginxRealIp.apply();
            check("nginx refusing (" + r + "): the file not left, nginx.conf as it was, not reloaded", r != null && r.startsWith("LEFT")
                    && !Files.exists(file) && read(HttpRedirect.nginxConf).equals(conf) && nginx.reloads == 2);
            nginx.ok = true;
            String foreign = "http {\n    include mime.types;\n}\n";
            Files.writeString(HttpRedirect.nginxConf, foreign);
            r = NginxRealIp.apply();
            check("an nginx.conf that is not the panel's (" + r + "): left as it is, no file", r != null && r.startsWith("LEFT") && read(HttpRedirect.nginxConf).equals(foreign)
                    && !Files.exists(file));
            Files.writeString(HttpRedirect.nginxConf, conf);
            Path target = Files.createDirectories(dir.resolve("target"));
            delete(NginxRealIp.dir);
            Files.createSymbolicLink(NginxRealIp.dir, target);
            r = NginxRealIp.apply();
            boolean empty;
            try (Stream<Path> s = Files.list(target)) { empty = s.findAny().isEmpty(); }
            check("the panel's folder a link (" + r + "): left, nothing written through it", r != null && r.startsWith("LEFT") && empty && read(HttpRedirect.nginxConf).equals(conf));
        } finally {
            NginxRealIp.dir = keepDir;
            HttpRedirect.nginxConf = keepConf;
            CloudflareRanges.STATE = keepState;
            CloudflareRanges.reload();
            VirtualHost.nginx = keepNginx;
        }
    }

    // ===================== 7 =====================

    static void api() throws Exception {
        System.out.println("\n== 7. The page's API ==");
        Class<?> c = Class.forName("org.daemoxcp.web.handlers.vhost.VhostHttpsApi");
        Method answer = c.getDeclaredMethod("answer", SiteConfig.Headers.class);
        answer.setAccessible(true);
        // The page reads the name as every site's page does (SiteApi.param, ExchangeHelpers.param's).
        java.util.function.Function<String, String> domain = q -> org.daemoxcp.web.handlers.vhost.SiteApi.param(q, "domain");
        JSONObject all = new JSONObject().put("domain", D).put("noSniff", false).put("referrerPolicy", true).put("frameOptions", false).put("hstsPreload", true);
        check("four booleans: the headers (SiteConfig.Headers.strict, the page's and root's)",
                new SiteConfig.Headers(false, true, false, true).equals(SiteConfig.Headers.strict(all)));
        boolean refused = true;
        for (Object v : new Object[] { "true", 1, JSONObject.NULL }) refused &= SiteConfig.Headers.strict(new JSONObject(all.toString()).put("frameOptions", v)) == null;
        JSONObject missing = new JSONObject(all.toString());
        missing.remove("hstsPreload");
        check("  a string, a number, null or a missing one, or none at all: refused", refused && SiteConfig.Headers.strict(missing) == null
                && SiteConfig.Headers.strict(null) == null);
        check("  as an audit line says them", new SiteConfig.Headers(true, false, true, false).switches().equals("nosniff:1,referrer:0,frames:1,preload:0")
                && new SiteConfig.Headers(false, true, false, true).switches().equals("nosniff:0,referrer:1,frames:0,preload:1"));
        JSONObject a = (JSONObject) answer.invoke(null, new SiteConfig.Headers(true, false, true, false));
        check("what the page reads: success and the four", a.getBoolean("success") && a.getBoolean("noSniff") && !a.getBoolean("referrerPolicy")
                && a.getBoolean("frameOptions") && !a.getBoolean("hstsPreload") && a.length() == 5);
        check("the site's name from the query", D.equals(domain.apply("x=1&domain=" + D)) && domain.apply("x=1") == null && domain.apply(null) == null
                && domain.apply("domain=%zz") == null && D.equals(domain.apply("domain=" + D + "&domain=other.test")));
        check("  never trimmed: a name with a space at its edge comes as it is, and the site's checks refuse it (rule r4)",
                (" " + D).equals(domain.apply("domain=%20" + D)) && (D + " ").equals(domain.apply("domain=" + D + "+"))
                        && !VirtualHost.exists(" " + D));
    }

    // ===================== 8 =====================

    static void sources() throws Exception {
        System.out.println("\n== 8. In the sources ==");
        String routes = read(SRC.resolve("webserver/Routes.java")), gate = read(SRC.resolve("webserver/RootGate.java"));
        check("the route: sites.view to read, sites.manage to change; the root part takes GET and POST",
                routes.contains("r.add(new Route(\"/api/vhost_https\", Access.api(SITES_VIEW, SITES_MANAGE), VhostHttpsApi::new));")
                        && gate.contains("Map.entry(\"/api/vhost_https\", GET_POST)"));
        String api = read(SRC.resolve("handlers/vhost/VhostHttpsApi.java"));
        String ops = read(SRC.resolve("system/SiteOps.java"));
        check("  the API: the pages' frame (a session, the method), the X-CSRF-Token header (compared in constant time by the sessions),"
                        + " a body at most 4 KiB, the site's file through SiteConfig in root",
                api.contains("ExchangeHelpers.serve(exchange, LOGGER,") && api.contains("if (!SiteApi.csrf(exchange, sessionId)) return;")
                        && api.contains("ExchangeHelpers.request(exchange, MAX_BODY)") && api.contains("MAX_BODY = 4096")
                        && api.contains("WorkOps.call(\"site_setting\"") && ops.contains("after = before.withHeaders(h);")
                        && ops.contains("SiteConfig.write(domain, after, true)"));
        String start = read(SRC.resolve("RootPartStart.java"));
        int realip = start.indexOf("NginxRealIp.ensureAtBoot();"), sites = start.indexOf("SiteConfig.ensureAtBoot();"), def = start.indexOf("DefaultTlsServer.ensureAtBoot();");
        check("every start: the panel's folder and its include before the sites are drawn and before the default server", realip > 0 && sites > realip && def > realip);
        String main = read(SRC.resolve("ServerSetup.java"));
        String places = read(SRC.resolve("system/HandPlaces.java"));
        check("  after NGINX's installation too, before the default server", main.contains("HandPlaces.installed(\"nginx\")")
                && places.indexOf("NginxRealIp.") > 0 && places.indexOf("NginxRealIp.") < places.indexOf("DefaultTlsServer."));
        String cf = read(SRC.resolve("system/CloudflareRanges.java"));
        check("Cloudflare's list changed: nginx's file follows, after pf, wherever the list changes (check and accept)",
                cf.contains("CloudflareRanges.touchSystem ? reloadPfTable() + NginxRealIp.afterRangesChanged() : \"\";") && count(cf, "String pf = handOver(after, state);") == 2 && !cf.contains("touchPf"));
        String health = read(SRC.resolve("system/NginxHealth.java")) + read(SRC.resolve("system/NginxRepair.java")),
                script = read(SRC.resolve("scripts/NginxScript.java"));
        check("nginx.conf in one place: the installer and the health page's repair (NginxRepair) write NginxScript.NGINX_CONF",
                health.contains("return new Repaired(org.daemoxcp.web.scripts.NginxScript.NGINX_CONF, fixed, failed);") && !health.contains("worker_processes")
                        && script.contains(".replace(\"@NGINX_CONF@\", NGINX_CONF)") && count(script, "worker_processes") == 1);
        check("  it includes the panel's folder of the http block, and nothing in it sets TLS for the sites",
                org.daemoxcp.web.scripts.NginxScript.NGINX_CONF.contains("    " + HttpRedirect.INCLUDE + "\n}")
                        && !org.daemoxcp.web.scripts.NginxScript.NGINX_CONF.contains("ssl_") && new org.daemoxcp.web.scripts.NginxScript().getScriptContent()
                                .contains("<< 'NGINXEOF'\n" + org.daemoxcp.web.scripts.NginxScript.NGINX_CONF + "NGINXEOF\n"));
        String checker = read(SRC.resolve("system/SiteChecker.java")), diag = read(SRC.resolve("system/SslDiagnostics.java"));
        check("the site check and the SSL diagnostics read the chain from the file nginx names", checker.contains("ssl_trusted_certificate")
                && diag.contains("domain + \".fullchain.crt;\""));
        Path page = Path.of("src/main/resources/pages/vhost-edit.html"), js = Path.of("src/main/resources/assets/pages/vhost-edit.js");
        String html = read(page), script2 = read(js);
        check("the page: four switches with their help, a button, a message read by screen readers",
                List.of("httpsNoSniff", "httpsReferrer", "httpsFrames", "httpsPreload").stream().allMatch(id -> html.contains("id=\"" + id + "\"")
                        && html.contains("aria-describedby=\"" + id + "Help\"") && html.contains("id=\"" + id + "Help\""))
                        && html.contains("data-action=\"saveHttpsSettings\"") && html.contains("id=\"httpsMessage\"") && html.contains("role=\"status\""));
        // The token rides in the header of the panel's one POST (panelPost, PAGES-SHAPE.md section 17), never in a body.
        String panelJs = read(Path.of("src/main/resources/assets/panel.js"));
        check("  its script: GET /api/vhost_https, the save a POST of the panel's with the CSRF token in its header, preload asked for again",
                script2.contains("fetch('/api/vhost_https?domain=") && script2.contains("panelPost('/api/vhost_https', ")
                        && !script2.contains("csrf_token") && panelJs.contains("'X-CSRF-Token': panelToken()")
                        && script2.contains("vhostMod.https.preloadConfirm"));
        for (String lang : List.of("it", "en")) {
            JSONObject j = new JSONObject(read(Path.of("src/main/resources/lang/" + lang + ".json")));
            List<String> keys = List.of("vhostMod.https.title", "vhostMod.https.intro", "vhostMod.https.preload", "vhostMod.https.preloadConfirm", "vhostMod.https.preloadHelp",
                    "vhostMod.https.noSniffHelp", "vhostMod.https.referrerHelp", "vhostMod.https.framesHelp", "vhostMod.https.badgeAll", "vhostMod.https.badgeSome",
                    "vhostMod.https.hsts.html", "server.vhost.httpsSaved", "server.vhost.httpsNotSet", "server.diag.chainWithoutCa", "server.vhost.fix.chainRedrawn");
            check("  " + lang + ".json has every text of the stage", keys.stream().allMatch(k -> j.has(k) && !j.getString(k).isBlank()));
        }
    }

    // ===================== 9 =====================

    static void realNginx(Pki pki) throws Exception {
        System.out.println("\n== 9. A real nginx ==");
        if (!(ROOT && FREEBSD && Files.isExecutable(NGINX))) {
            System.out.println("  SKIPPED (root on FreeBSD with nginx installed only)");
            return;
        }
        String d = Pki.SITE;
        Path sites = Files.createDirectories(base.resolve("sites"));
        Path site = sites.resolve(d);
        for (String sub : List.of("public_html/assets", "errors", "logs")) Files.createDirectories(site.resolve(sub));
        Path ssl = Files.createDirectories(site.resolve("ssl"));
        for (Path p : List.of(sites, site, site.resolve("public_html"), site.resolve("public_html/assets"), site.resolve("errors"), site.resolve("logs")))
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(ssl, PosixFilePermissions.fromString("rwx------"));
        Files.writeString(site.resolve("public_html/index.html"), "hello\n");
        Files.writeString(site.resolve("public_html/.env"), "SECRET=1\n");
        Files.writeString(site.resolve("public_html/assets/app.3f9a1c2b.js"), "var a = 1;\n");
        Files.writeString(site.resolve("public_html/assets/style.css"), "body {}\n");
        Files.writeString(site.resolve("errors/404.html"), "not here\n");
        Files.writeString(site.resolve("errors/403.html"), "forbidden\n");
        Files.copy(pki.dir.resolve("leaf.crt"), ssl.resolve(d + ".crt"));
        Files.copy(pki.dir.resolve("leaf.key"), ssl.resolve(d + ".key"));
        Files.copy(pki.dir.resolve("inter.crt"), ssl.resolve(d + ".ca-bundle.crt"));
        SiteChain.systemRoots = List.of(pki.dir.resolve("root.crt"));
        SiteChain.State st = SiteChain.sync(sites, d, false);
        check("the site's chain and stapling files made (" + st + ")", st.chainSent() && st.stapling() != null && st.stapling().isEmpty());

        Path conf = Files.createDirectories(base.resolve("conf"));
        Path httpD = Files.createDirectories(conf.resolve("http.d")), vhosts = Files.createDirectories(conf.resolve("sites"));
        Files.copy(Path.of("/usr/local/etc/nginx/mime.types"), conf.resolve("mime.types"));
        Files.copy(Path.of("/usr/local/etc/nginx/fastcgi_params"), conf.resolve("fastcgi_params"));
        Files.writeString(conf.resolve("nginx.conf"), String.join("\n",
                "worker_processes 1;", "pid " + base + "/nginx.pid;", "error_log " + base + "/error.log info;", "events { worker_connections 64; }",
                "http {", "    include mime.types;", "    default_type application/octet-stream;", "    access_log " + base + "/access.log;",
                "    include " + httpD + "/*.conf;", "    include " + vhosts + "/*.conf;", "}", ""));
        String groups = TlsProfile.groups();
        Files.writeString(httpD.resolve("default-tls.conf"), DefaultTlsServer.text(false, groups).replace("listen 443 ssl default_server;", "listen 127.0.0.1:18443 ssl default_server;"));
        Files.writeString(httpD.resolve(NginxRealIp.FILE), NginxRealIp.text(List.of("127.0.0.1/32"), List.of()));
        SiteConfig.Settings s = new SiteConfig.Settings("", 30, "production", null);
        Path vhost = vhosts.resolve(d + ".conf");
        String drawn = SiteConfig.render(d, s, new SiteConfig.Env(sites, false, st.chainSent(), groups, st.stapling()));
        check("the drawn file passes the guard", SiteConfig.guard(drawn, d, sites, null).isEmpty());
        Files.writeString(vhost, drawn.replace("    listen 443 ssl;\n", "    listen 127.0.0.1:18443 ssl;\n"));
        Run test = nginx(conf, "-t");
        check("nginx -t takes it, with the default server and the visitors' addresses (" + last(test.out) + ")", test.code == 0);

        Process ocsp = new ProcessBuilder("openssl", "ocsp", "-index", "index.txt", "-port", "18899", "-rsigner", "resp.crt", "-rkey", "resp.key", "-CA", "inter.crt",
                "-ignore_err").directory(pki.dir.toFile()).redirectErrorStream(true).redirectOutput(base.resolve("ocsp.log").toFile()).start();
        long nginxPid = -1;
        try {
            Run started = nginx(conf);
            // The file is there an instant before the number is in it.
            for (int i = 0; i < 50 && (!Files.exists(base.resolve("nginx.pid")) || read(base.resolve("nginx.pid")).isBlank()); i++) Thread.sleep(100);
            nginxPid = Files.exists(base.resolve("nginx.pid")) ? Long.parseLong(read(base.resolve("nginx.pid")).trim()) : -1;
            check("nginx started (" + last(started.out) + ")", started.code == 0 && nginxPid > 0);

            Run hello = client(pki, d, "-alpn", "h2", "-status");
            for (int i = 0; i < 15 && !hello.out.contains("OCSP Response Status: successful"); i++) {
                Thread.sleep(1000);
                hello = client(pki, d, "-alpn", "h2", "-status");
            }
            check("the chain sent: verified knowing only the root", shook(hello) && hello.out.contains("Verify return code: 0 (ok)"));
            check("h2 offered (ALPN)", hello.out.contains("ALPN protocol: h2"));
            check("OCSP stapled, signed by a delegated responder, the certificate good", hello.out.contains("OCSP Response Status: successful")
                    && hello.out.contains("Cert Status: good") && hello.out.contains("Https Test Responder"));
            Run gcm = client(pki, d, "-tls1_2", "-cipher", "ECDHE-ECDSA-AES128-GCM-SHA256");
            check("TLS 1.2 with an AEAD suite: taken", shook(gcm) && gcm.out.contains("Cipher is ECDHE-ECDSA-AES128-GCM-SHA256"));
            for (String cbc : List.of("ECDHE-ECDSA-AES128-SHA", "ECDHE-ECDSA-AES256-SHA384")) {
                Run r = client(pki, d, "-tls1_2", "-cipher", cbc);
                check("  " + cbc + " (CBC, which nginx's old default took): refused", !shook(r) && r.out.contains("Cipher is (NONE)"));
            }
            Run order = client(pki, d, "-tls1_2", "-cipher", "ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-ECDSA-AES128-GCM-SHA256");
            check("the client's order: ChaCha20 when it comes first (the server's order would give AES-GCM)", shook(order)
                    && order.out.contains("Cipher is ECDHE-ECDSA-CHACHA20-POLY1305"));
            Run pq = client(pki, d, "-tls1_3", "-groups", "X25519MLKEM768");
            boolean pqWanted = groups.equals(TlsProfile.GROUPS);
            check("TLS 1.3 with X25519MLKEM768: " + (pqWanted ? "taken" : "not in the classic groups"), shook(pq) == pqWanted);
            for (String g : List.of("ffdhe2048", "secp521r1")) {
                Run r = client(pki, d, "-tls1_3", "-groups", g);
                check("  TLS 1.3 with " + g + " (OpenSSL's default groups have it): refused", !shook(r) && r.out.contains("Cipher is (NONE)"));
            }
            String profiled = read(httpD.resolve("default-tls.conf"));
            Files.writeString(httpD.resolve("default-tls.conf"), String.join("\n", profiled.lines().filter(l -> !TlsProfile.lines(groups).contains(l)).toList()) + "\n");
            reload(conf, base.resolve("error.log"));
            Run without = client(pki, d, "-tls1_3", "-groups", "secp521r1");
            Files.writeString(httpD.resolve("default-tls.conf"), profiled);
            reload(conf, base.resolve("error.log"));
            Run with = client(pki, d, "-tls1_3", "-groups", "secp521r1");
            check("the groups are the default server's (measured): without its profile the site took secp521r1, with it refused",
                    shook(without) && !shook(with) && with.out.contains("Cipher is (NONE)"));
            Run unknown = client(pki, "unknown.https.test");
            check("a name of no site: the handshake refused (the default server)", !shook(unknown) && unknown.out.contains("unrecognized name"));

            String page = get(pki, d, "/", "");
            check("a page: 200 with HSTS two years with the subdomains, nosniff, Referrer-Policy, X-Frame-Options; no Cache-Control",
                    page.startsWith("HTTP/1.1 200") && page.contains("\nStrict-Transport-Security: max-age=63072000; includeSubDomains\r")
                            && page.contains("\nX-Content-Type-Options: nosniff\r") && page.contains("\nReferrer-Policy: strict-origin-when-cross-origin\r")
                            && page.contains("\nX-Frame-Options: SAMEORIGIN\r") && !page.contains("Cache-Control"));
            String hashed = get(pki, d, "/assets/app.3f9a1c2b.js", "");
            check("a file with a hash in its name: max-age and immutable, the headers again",
                    hashed.startsWith("HTTP/1.1 200") && hashed.contains("\nCache-Control: max-age=2592000\r") && hashed.contains("\nCache-Control: public, immutable\r")
                            && hashed.contains("\nStrict-Transport-Security: max-age=63072000; includeSubDomains\r") && hashed.contains("\nX-Frame-Options: SAMEORIGIN\r")
                            && hashed.contains("\nX-Content-Type-Options: nosniff\r") && hashed.contains("\nReferrer-Policy: strict-origin-when-cross-origin\r"));
            String plain = get(pki, d, "/assets/style.css", "");
            check("  style.css: max-age only, never immutable (a change shows at the next visit)", plain.startsWith("HTTP/1.1 200")
                    && plain.contains("\nCache-Control: max-age=2592000\r") && !plain.contains("immutable") && plain.contains("\nStrict-Transport-Security: "));
            String ver = get(pki, d, "/assets/style.css?ver=6.4.2", "");
            check("  style.css?ver=6.4.2: immutable", ver.contains("\nCache-Control: public, immutable\r"));
            String missing = get(pki, d, "/assets/missing.js", ""), hidden = get(pki, d, "/.env", "");
            check("errors keep HSTS and the headers (always): a missing file 404, a hidden file 403",
                    missing.startsWith("HTTP/1.1 404") && missing.contains("\nStrict-Transport-Security: ") && missing.contains("\nX-Frame-Options: ")
                            && hidden.startsWith("HTTP/1.1 403") && hidden.contains("\nStrict-Transport-Security: ") && !hidden.contains("SECRET"));

            Path log = site.resolve("logs/" + d + ".access.log");
            String fromTrusted = logged(pki, d, log, "CF-Connecting-IP: 203.0.113.7\r\n"), noHeader = logged(pki, d, log, "");
            check("the visitor's address from CF-Connecting-IP when the connection comes from a trusted range (" + fromTrusted.split(" ")[0] + ")",
                    fromTrusted.startsWith("203.0.113.7 ") && noHeader.startsWith("127.0.0.1 "));
            Files.writeString(httpD.resolve(NginxRealIp.FILE), NginxRealIp.text(TrustedProxy.builtInV4(), TrustedProxy.builtInV6()));
            reload(conf, base.resolve("error.log"));
            String fromOther = logged(pki, d, log, "CF-Connecting-IP: 203.0.113.7\r\n");
            check("  from an address of no range (Cloudflare's list): the header ignored, the connection's address (" + fromOther.split(" ")[0] + ")",
                    fromOther.startsWith("127.0.0.1 "));

            String preload = SiteConfig.render(d, s.withHeaders(new SiteConfig.Headers(false, false, false, true)),
                    new SiteConfig.Env(sites, false, st.chainSent(), groups, st.stapling()));
            Files.writeString(vhost, preload.replace("    listen 443 ssl;\n", "    listen 127.0.0.1:18443 ssl;\n"));
            reload(conf, base.resolve("error.log"));
            String pre = get(pki, d, "/", ""), preStatic = get(pki, d, "/assets/app.3f9a1c2b.js", "");
            check("preload on, the three headers off: HSTS with preload on pages and static files, none of the three",
                    pre.contains("\nStrict-Transport-Security: max-age=63072000; includeSubDomains; preload\r")
                            && preStatic.contains("\nStrict-Transport-Security: max-age=63072000; includeSubDomains; preload\r")
                            && !pre.contains("X-Frame-Options") && !pre.contains("nosniff") && !pre.contains("Referrer-Policy") && !preStatic.contains("X-Frame-Options"));
        } finally {
            if (nginxPid > 0) {
                run(base, null, 10, "kill", "-TERM", Long.toString(nginxPid));
                for (int i = 0; i < 50 && ProcessHandle.of(nginxPid).isPresent(); i++) Thread.sleep(100);
            }
            ocsp.destroy();
            ocsp.waitFor(5, TimeUnit.SECONDS);
        }
        check("nginx and the responder stopped", nginxPid <= 0 || ProcessHandle.of(nginxPid).isEmpty());
    }

    static Run nginx(Path conf, String... more) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(NGINX.toString(), "-p", base + "/", "-c", conf.resolve("nginx.conf").toString()));
        cmd.addAll(List.of(more));
        return run(base, null, 20, cmd.toArray(new String[0]));
    }

    /** nginx reloaded and its new workers answering. */
    static void reload(Path conf, Path errorLog) throws Exception {
        long before = Files.size(errorLog);
        Run r = nginx(conf, "-s", "reload");
        if (r.code != 0) throw new IllegalStateException("reload: " + r.out);
        for (int i = 0; i < 50; i++) {
            Thread.sleep(100);
            String text = read(errorLog);
            if (text.length() > before && text.substring((int) before).contains("start worker process")) break;
        }
        Thread.sleep(500);
    }

    static Run client(Pki pki, String name, String... more) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("openssl", "s_client", "-connect", "127.0.0.1:18443", "-servername", name, "-CAfile", pki.dir.resolve("root.crt").toString()));
        cmd.addAll(List.of(more));
        return run(base, "", 15, cmd.toArray(new String[0]));
    }

    /** A request over TLS (HTTP/1.1): the answer's head and body. */
    static String get(Pki pki, String name, String path, String headers) throws Exception {
        String req = "GET " + path + " HTTP/1.1\r\nHost: " + name + "\r\n" + headers + "Connection: close\r\n\r\n";
        Run r = run(base, req, 15, "openssl", "s_client", "-quiet", "-ign_eof", "-connect", "127.0.0.1:18443", "-servername", name, "-CAfile",
                pki.dir.resolve("root.crt").toString());
        int at = r.out.indexOf("HTTP/1.1 ");
        return at < 0 ? r.out : r.out.substring(at);
    }

    /** The access log's line of one more request of "/" with these headers. */
    static String logged(Pki pki, String name, Path log, String headers) throws Exception {
        int before = Files.exists(log) ? Files.readAllLines(log, StandardCharsets.UTF_8).size() : 0;
        get(pki, name, "/", headers);
        for (int i = 0; i < 30; i++) {
            List<String> l = Files.exists(log) ? Files.readAllLines(log, StandardCharsets.UTF_8) : List.of();
            if (l.size() > before) return l.get(before);
            Thread.sleep(100);
        }
        return "";
    }

    /** A handshake that went through: the server's certificate received and a suite agreed. */
    static boolean shook(Run r) {
        return r.out.contains("Server certificate") && r.out.contains(", Cipher is ") && !r.out.contains("Cipher is (NONE)");
    }

    static String last(String out) {
        String[] l = out.strip().split("\n");
        return l[l.length - 1];
    }

    // ===================== helpers =====================

    record Run(int code, String out) {}

    static Run run(Path dir, String input, int seconds, String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        if (input == null) pb.redirectInput(new File("/dev/null"));
        Process p = pb.start();
        if (input != null) {
            try (OutputStream o = p.getOutputStream()) { o.write(input.getBytes(StandardCharsets.UTF_8)); }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = p.getInputStream()) { in.transferTo(out); } catch (Exception ignored) { }
        });
        reader.start();
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            p.waitFor(5, TimeUnit.SECONDS);
        }
        reader.join(5000);
        return new Run(p.isAlive() ? -1 : p.exitValue(), out.toString(StandardCharsets.UTF_8));
    }

    static String read(Path p) throws Exception {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    static String perms(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    static void delete(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(p)) { Files.delete(p); return; }
        try (Stream<Path> s = Files.walk(p)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
    }
}
