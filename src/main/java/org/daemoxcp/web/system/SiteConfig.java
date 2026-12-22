package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A site's nginx file drawn from its settings by one template (VHOST-OVERHAUL.md stage 2, choice 2 (a)): the file is never
 * edited in place any more. Until then seven pieces of code changed it by text and regex, two copies of the template
 * existed, and regenerating threw caching and the PHP error settings away.
 *
 * <p>The settings (aliases, the static files' caching, the PHP error settings, where its PHP is) are kept in the panel's
 * settings, one row per site ({@code site_config_<site>}). {@link #write} draws the file, checks it ({@link #guard}: only
 * the directives the template writes, the site's own paths, a socket the panel makes), keeps a copy (VhostHistory),
 * writes it atomically, runs nginx -t and, refused, puts the file and the settings of before back; then a graceful
 * reload. The template draws exactly the files the panel made until now (the creation script's text and VhostHardening's
 * lines), so the migration at the start ({@link #ensureAtBoot}) changes nothing in a site the panel made; a file with
 * lines the template does not know (edited by hand) is drawn too, its file of before kept in the history and the lines
 * not kept recorded and said, never merged.
 *
 * <p>Stage 3 (HTTPS of today): HTTP/2; Mozilla's intermediate TLS profile (TlsProfile) with a session cache and no
 * session tickets; the certificate sent with its chain and OCSP stapling where the certificate has a responder
 * (SiteChain); HSTS for two years with the subdomains on every site ("everything must always and only be https, always"),
 * {@code preload} per site; X-Content-Type-Options, Referrer-Policy and X-Frame-Options, each of which a site can turn
 * off; PHP given as long as its pool lets it run, and no Proxy header (httpoxy); {@code immutable} only for the static
 * files whose address carries a version. The visitor's real address behind Cloudflare is the http block's (NginxRealIp).
 */
public final class SiteConfig {

    private static final Logger LOGGER = Logger.getLogger(SiteConfig.class.getName());

    private SiteConfig() {}

    /** The PHP error settings a site may have, by name ("off": PHP's own, no PHP_VALUE). */
    public static final Map<String, String> PHP_ERRORS = new LinkedHashMap<>();
    static {
        PHP_ERRORS.put("production", "display_errors=Off\\nlog_errors=On\\nerror_reporting=E_ALL & ~E_DEPRECATED");
        PHP_ERRORS.put("development", "display_errors=On\\nlog_errors=On\\nerror_reporting=E_ALL");
        PHP_ERRORS.put("debug", "display_errors=On\\ndisplay_startup_errors=On\\nlog_errors=On\\nerror_reporting=E_ALL\\nhtml_errors=On");
        PHP_ERRORS.put("off", "");
    }
    /** The production settings until stage 3, with E_STRICT (deprecated since PHP 8.4): still read as production. */
    static final String PRODUCTION_BEFORE = "display_errors=Off\\nlog_errors=On\\nerror_reporting=E_ALL & ~E_DEPRECATED & ~E_STRICT";

    /** No file of another owner through a link (nginx follows links by default; the check starts after the root). */
    static final String SYMLINKS = "disable_symlinks if_not_owner from=$document_root;";
    /** Hidden files and folders (.git, .env, .user.ini) never served; .well-known/ (Let's Encrypt) still is. */
    static final String HIDDEN = "location ~ /\\.(?!well-known/) {";
    /** HSTS: two years (the length the browsers' preload list asks for), the subdomains too, on error pages as well. */
    static final String HSTS = "max-age=63072000; includeSubDomains";
    static final String NOSNIFF = "add_header X-Content-Type-Options \"nosniff\" always;";
    static final String REFERRER = "add_header Referrer-Policy \"strict-origin-when-cross-origin\" always;";
    static final String FRAMES = "add_header X-Frame-Options \"SAMEORIGIN\" always;";
    /** The static files' Cache-Control: "public, immutable" for a versioned address, none otherwise (expires gives max-age). */
    static final String CACHE_CONTROL = "add_header Cache-Control $daemoxcp_immutable;";

    /** HSTS's line, with {@code preload} or without. Pure. */
    static String hstsLine(boolean preload) {
        return "add_header Strict-Transport-Security \"" + HSTS + (preload ? "; preload" : "") + "\" always;";
    }
    /**
     * The server's headers written again where caching adds Cache-Control: nginx inherits the server's add_header "if and
     * only if there are no add_header directives defined on the current level" (ngx_http_headers_module).
     */
    static final String HEADERS_AGAIN = "        # The server's headers again: an add_header here replaces them\n";
    /**
     * A static file whose address carries a version never changes: a name with a hexadecimal hash of at least eight
     * characters, letters and digits (app.3f9a1c2b.js, main-0123abcd.css; a date such as -20241201 is not taken for one),
     * or ?v= or ?ver= (WordPress) in its query. Only those are {@code immutable}: before, every static file was, and a
     * reload kept showing an old style.css after it changed. Server-level {@code if} with {@code set} only, the use nginx
     * documents as safe (no {@code map}: it would need nginx.conf).
     */
    static final String IMMUTABLE_UNSET = "set $daemoxcp_immutable \"\";";
    static final String IMMUTABLE_BY_NAME = "if ($uri ~* \"[.-](?=[0-9a-f]*[a-f])(?=[0-9a-f]*[0-9])[0-9a-f]{8,}\\.[a-z0-9]+$\") { set $daemoxcp_immutable \"public, immutable\"; }";
    static final String IMMUTABLE_BY_QUERY = "if ($args ~* \"(^|&)(v|ver)=[^&]\") { set $daemoxcp_immutable \"public, immutable\"; }";

    /**
     * The response headers a site may turn off (each on by default), and HSTS's {@code preload} (off by default: the
     * browsers' list makes the whole domain HTTPS-only for good, and leaving it takes months).
     */
    public record Headers(boolean noSniff, boolean referrerPolicy, boolean frameOptions, boolean hstsPreload) {
        public static final Headers DEFAULT = new Headers(true, true, true, false);

        public JSONObject json() {
            return new JSONObject().put("noSniff", noSniff).put("referrerPolicy", referrerPolicy).put("frameOptions", frameOptions)
                    .put("hstsPreload", hstsPreload);
        }

        /** The four switches as an audit line says them: nosniff,referrer,frames,preload each 1 or 0. Pure. */
        public String switches() {
            return "nosniff:" + (noSniff ? 1 : 0) + ",referrer:" + (referrerPolicy ? 1 : 0) + ",frames:" + (frameOptions ? 1 : 0)
                    + ",preload:" + (hstsPreload ? 1 : 0);
        }

        /** The four switches of a request, each a true boolean (anything else, or one missing: null). Pure. */
        public static Headers strict(JSONObject r) {
            if (r == null) return null;
            for (String k : new String[] { "noSniff", "referrerPolicy", "frameOptions", "hstsPreload" })
                if (!(r.opt(k) instanceof Boolean)) return null;
            return new Headers(r.getBoolean("noSniff"), r.getBoolean("referrerPolicy"), r.getBoolean("frameOptions"), r.getBoolean("hstsPreload"));
        }

        static Headers of(JSONObject j) {
            return new Headers(j.optBoolean("noSniff", true), j.optBoolean("referrerPolicy", true), j.optBoolean("frameOptions", true),
                    j.optBoolean("hstsPreload", false));
        }
    }

    /** What a site's file is drawn from. */
    public record Settings(String aliases, int cachingDays, String phpErrors, String phpSocket, Headers headers) {
        /** A site with the default headers. */
        public Settings(String aliases, int cachingDays, String phpErrors, String phpSocket) {
            this(aliases, cachingDays, phpErrors, phpSocket, Headers.DEFAULT);
        }

        public Settings {
            // Only host names with a dot (or *.host), lowercase, each once: an alias goes into nginx's file, which root's
            // nginx reads. One that is not ("www.", a name without a dot, any other text) is left out and said in the log,
            // never carried into the file; until 01/12/2026 the site check found them and fixed them by text.
            Set<String> names = new LinkedHashSet<>();
            for (String a : aliases == null ? new String[0] : aliases.trim().split("[,\\s]+")) {
                if (a.isEmpty()) continue;
                String n = a.toLowerCase(java.util.Locale.ROOT);
                String host = n.startsWith("*.") ? n.substring(2) : n;
                if (org.daemoxcp.web.security.SafeNames.hostName(host) && host.contains(".") && !host.endsWith(".")) names.add(n);
                else LOGGER.warning("[SiteConfig] an alias that is not a host name left out");
            }
            aliases = String.join(" ", names);
            cachingDays = Math.max(0, Math.min(365, cachingDays));
            phpErrors = phpErrors == null || !PHP_ERRORS.containsKey(phpErrors) ? "production" : phpErrors;
            phpSocket = phpSocket == null || phpSocket.isBlank() ? SiteUser.SHARED_SOCKET : phpSocket;
            headers = headers == null ? Headers.DEFAULT : headers;
        }
        public Settings withAliases(String a) { return new Settings(a, cachingDays, phpErrors, phpSocket, headers); }
        public Settings withCaching(int days) { return new Settings(aliases, days, phpErrors, phpSocket, headers); }
        public Settings withPhpErrors(String p) { return new Settings(aliases, cachingDays, p, phpSocket, headers); }
        public Settings withPhpSocket(String s) { return new Settings(aliases, cachingDays, phpErrors, s, headers); }
        public Settings withHeaders(Headers h) { return new Settings(aliases, cachingDays, phpErrors, phpSocket, h); }

        JSONObject json() {
            JSONObject j = new JSONObject().put("aliases", aliases).put("cachingDays", cachingDays).put("phpErrors", phpErrors).put("phpSocket", phpSocket);
            for (String k : headers.json().keySet()) j.put(k, headers.json().get(k));
            return j;
        }

        /** Settings stored before stage 3 have no headers: the defaults. */
        static Settings of(JSONObject j) {
            return new Settings(j.optString("aliases", ""), j.optInt("cachingDays", 0), j.optString("phpErrors", "production"), j.optString("phpSocket", ""),
                    Headers.of(j));
        }
    }

    /**
     * The machine's facts a file depends on: where the sites are, IPv6, the chain sent with the certificate, the key
     * exchange groups nginx's OpenSSL knows, and the name servers for OCSP stapling (null: no stapling; empty: the
     * responder's address is a number).
     */
    record Env(Path sitesRoot, boolean ipv6, boolean chain, String groups, List<String> stapling) {
        Env(Path sitesRoot, boolean ipv6, boolean chain) {
            this(sitesRoot, ipv6, chain, TlsProfile.GROUPS, null);
        }
    }

    /** The site's facts, its chain and stapling files made first (SiteChain). */
    static Env env(String domain) {
        Path root = VirtualHost.sitesRoot();
        boolean v6 = VhostIpv6.available();
        SiteChain.State st = SiteChain.sync(root, domain, v6);
        return new Env(root, v6, st.chainSent(), TlsProfile.groups(), st.stapling());
    }

    // ===================== drawing =====================

    /** The file for a site. Pure. */
    public static String render(String domain, Settings s, Env e) {
        String site = e.sitesRoot().resolve(domain).toString();
        String ssl = site + "/ssl/" + domain;
        StringBuilder c = new StringBuilder();
        c.append("server {\n");
        c.append("    listen 443 ssl;\n");
        if (e.ipv6()) c.append("    listen [::]:443 ssl;\n");
        c.append("    http2 on;\n");
        c.append("    server_name ").append(domain).append(s.aliases().isEmpty() ? "" : " " + s.aliases()).append(";\n");
        c.append("    \n");
        c.append("    # The certificate").append(e.chain() ? " with its chain" : "").append(", and its key\n");
        c.append("    ssl_certificate ").append(ssl).append(e.chain() ? ".fullchain.crt" : ".crt").append(";\n");
        c.append("    ssl_certificate_key ").append(ssl).append(".key;\n");
        c.append("    \n");
        c.append("    # TLS: Mozilla's intermediate profile (guidelines 6.0)\n");
        for (String l : TlsProfile.lines(e.groups())) c.append(l).append('\n');
        c.append("    ssl_session_timeout 1d;\n");
        c.append("    ssl_session_cache shared:MozSSL:10m;\n");
        c.append("    ssl_session_tickets off;\n");
        if (e.stapling() != null) {
            c.append("    # OCSP stapling: the certificate names a responder, whose signed answer goes with the handshake\n");
            c.append("    ssl_stapling on;\n");
            c.append("    ssl_stapling_verify on;\n");
            c.append("    ssl_trusted_certificate ").append(ssl).append(".ocsp.crt;\n");
            if (!e.stapling().isEmpty())
                c.append("    resolver ").append(String.join(" ", e.stapling())).append(" valid=300s").append(e.ipv6() ? "" : " ipv6=off").append(";\n");
        }
        c.append("    \n");
        c.append("    # Always and only HTTPS, the subdomains too, for two years").append(s.headers().hstsPreload() ? "; in the browsers' preload list" : "").append('\n');
        headers(c, s.headers(), "    ");
        if (s.cachingDays() > 0) {
            c.append("    # A static file whose address carries a version (a hash in its name, ?v= or ?ver=) never changes: immutable\n");
            c.append("    ").append(IMMUTABLE_UNSET).append('\n');
            c.append("    ").append(IMMUTABLE_BY_NAME).append('\n');
            c.append("    ").append(IMMUTABLE_BY_QUERY).append('\n');
        }
        c.append("    \n");
        c.append("    # Root folder of the website (HTTPS)\n");
        c.append("    root ").append(site).append("/public_html;\n");
        c.append("    # Never another owner's file through a link (nginx follows links by default)\n");
        c.append("    ").append(SYMLINKS).append('\n');
        c.append("    index index.php index.html index.htm;\n");
        c.append("    \n");
        c.append("    # Hidden files and folders (.git, .env, .user.ini) are never served; .well-known/ (Let's Encrypt) still is\n");
        c.append("    ").append(HIDDEN).append('\n');
        c.append("        deny all;\n");
        c.append("    }\n");
        c.append("    \n");
        c.append("    # Traffic to the host (works with CMSs and frameworks)\n");
        c.append("    location / {\n");
        c.append("        try_files $uri $uri/ /index.php$is_args$args;\n");
        c.append("    }\n");
        c.append("    \n");
        c.append("    # PHP configuration\n");
        c.append("    location ~ \\.php$ {\n");
        c.append("        fastcgi_split_path_info ^(.+\\.php)(/.+)$;\n");
        c.append("        try_files $fastcgi_script_name =404;\n");
        c.append("        fastcgi_pass unix:").append(s.phpSocket()).append(";\n");
        c.append("        fastcgi_index index.php;\n");
        c.append("        # As long as the site's pool lets a request run (request_terminate_timeout); nginx's own is 60 s\n");
        c.append("        fastcgi_read_timeout ").append(SiteUser.REQUEST_SECONDS).append("s;\n");
        String phpValue = PHP_ERRORS.get(s.phpErrors());
        if (!phpValue.isEmpty()) c.append("        fastcgi_param PHP_VALUE \"").append(phpValue).append("\";\n");
        c.append("        fastcgi_param SCRIPT_FILENAME $document_root$fastcgi_script_name;\n");
        c.append("        include fastcgi_params;\n");
        c.append("        # A request's Proxy header never reaches PHP as HTTP_PROXY (httpoxy)\n");
        c.append("        fastcgi_param HTTP_PROXY \"\";\n");
        c.append("    }\n");
        c.append("    \n");
        c.append("    # Static files\n");
        c.append("    location ~* \\.(js|css|png|jpg|jpeg|gif|ico|svg|woff|woff2|ttf|otf|eot|mp3|mp4|wav|webm|ogg|ogv|pdf|webp)$ {\n");
        c.append("        try_files $uri =404;\n");
        if (s.cachingDays() > 0) {
            c.append("        expires ").append(s.cachingDays()).append("d;\n");
            c.append("        ").append(CACHE_CONTROL).append('\n');
            c.append(HEADERS_AGAIN);
            headers(c, s.headers(), "        ");
        }
        c.append("    }\n");
        c.append("    \n");
        c.append("    error_page 404 /404.html;\n");
        c.append("    error_page 500 502 503 504 /50x.html;\n");
        c.append("    error_page 401 /401.html;\n");
        c.append("    error_page 403 /403.html;\n");
        c.append("    error_page 410 /410.html;\n");
        for (String page : List.of("404", "50x", "401", "403", "410")) {
            c.append("    location = /").append(page).append(".html {\n");
            c.append("        root ").append(site).append("/errors;\n");
            c.append("        internal;\n");
            c.append("    }\n");
        }
        c.append("    \n");
        c.append("    # Error and access logs\n");
        c.append("    access_log ").append(site).append("/logs/").append(domain).append(".access.log;\n");
        c.append("    error_log ").append(site).append("/logs/").append(domain).append(".error.log;\n");
        c.append("}\n");
        return c.toString();
    }

    /** The response headers' lines: HSTS always, the others as the site has them. */
    private static void headers(StringBuilder c, Headers h, String indent) {
        c.append(indent).append(hstsLine(h.hstsPreload())).append('\n');
        if (h.noSniff()) c.append(indent).append(NOSNIFF).append('\n');
        if (h.referrerPolicy()) c.append(indent).append(REFERRER).append('\n');
        if (h.frameOptions()) c.append(indent).append(FRAMES).append('\n');
    }

    // ===================== reading a file of before =====================

    private static final Pattern EXPIRES = Pattern.compile("(?m)^\\s*expires\\s+([0-9]{1,3})d;");
    private static final Pattern PHP_VALUE = Pattern.compile("(?m)^\\s*fastcgi_param\\s+PHP_VALUE\\s+\"([^\"]*)\";");

    /** A file's settings, as the writers of before left them. Pure but for the aliases' check (SafeNames). */
    public static Settings read(String text, String domain) {
        int days = 0;
        Matcher m = EXPIRES.matcher(text);
        if (m.find()) days = Integer.parseInt(m.group(1));
        String errors = "off";
        Matcher p = PHP_VALUE.matcher(text);
        if (p.find()) {
            errors = "production";
            for (var e : PHP_ERRORS.entrySet()) if (e.getValue().equals(p.group(1))) errors = e.getKey();
        }
        String socket = SiteUser.socketInConf(text);
        return new Settings(aliasesIn(text, domain), days, errors, socket, headersIn(text));
    }

    /**
     * The headers of a file: as it says when the panel drew it with them (stage 3, its {@code http2 on;}), the defaults
     * for a file of before, which had none of them to turn off. Pure.
     */
    static Headers headersIn(String text) {
        if (!lines(text).contains("http2 on;")) return Headers.DEFAULT;
        List<String> l = lines(text);
        return new Headers(l.contains(NOSNIFF), l.contains(REFERRER), l.contains(FRAMES), l.contains(hstsLine(true)));
    }

    /**
     * The other names of a file's server_name, the site's own name left out (Settings keeps only host names). Before,
     * the domain was removed as a piece of text, also from inside the other names (with a.com, the alias a.com.au became
     * .au, and www.a.com became www.), and any text between server_name and ; went back as it was (stage 3 of the
     * privilege separation). Pure.
     */
    public static String aliasesIn(String text, String domain) {
        Matcher m = Pattern.compile("server_name\\s+([^;]+);").matcher(text);
        if (!m.find()) return "";
        List<String> out = new ArrayList<>();
        for (String n : m.group(1).trim().split("\\s+"))
            if (!n.isEmpty() && !n.equalsIgnoreCase(domain)) out.add(n);
        return String.join(" ", out);
    }

    /** A file's meaningful lines (no blank line, no comment, spaces at the ends removed). Pure. */
    static List<String> lines(String text) {
        List<String> out = new ArrayList<>();
        for (String l : text.split("\n")) {
            String t = l.strip();
            if (!t.isEmpty() && !t.startsWith("#")) out.add(t.replaceAll("\\s+", " "));
        }
        return out;
    }

    /** The lines of a file of before the drawn file does not have: what drawing it again would not keep. Pure. */
    public static List<String> notKept(String before, String drawn) {
        Set<String> d = new LinkedHashSet<>(lines(drawn));
        List<String> out = new ArrayList<>();
        for (String l : lines(before)) if (!d.contains(l) && !out.contains(l)) out.add(l);
        return out;
    }

    /**
     * The lines the panel's own template wrote until stage 3, which a drawing replaces: never said as lost (a file the
     * old panel made, met for the first time by this one). Pure.
     */
    static Set<String> templateLinesBefore(String domain, Path sitesRoot) {
        String ssl = sitesRoot.resolve(domain) + "/ssl/" + domain;
        return Set.of("ssl_certificate " + ssl + ".crt;", "ssl_trusted_certificate " + ssl + ".ca-bundle.crt;",
                "ssl_ciphers HIGH:!aNULL:!MD5;", "ssl_prefer_server_ciphers on;",
                "add_header Strict-Transport-Security \"max-age=31536000; includeSubDomains\" always;",
                "add_header Cache-Control \"public, immutable\";", "fastcgi_param PHP_VALUE \"" + PRODUCTION_BEFORE + "\";");
    }

    /** notKept without the panel's own lines of before. Pure. */
    static List<String> notKept(String before, String drawn, String domain, Path sitesRoot) {
        Set<String> ours = templateLinesBefore(domain, sitesRoot);
        List<String> out = new ArrayList<>(notKept(before, drawn));
        out.removeIf(ours::contains);
        return out;
    }

    // ===================== the guard =====================

    /** The directives the template writes, and nothing else. */
    static final Set<String> DIRECTIVES = Set.of("server", "listen", "http2", "server_name", "ssl_certificate", "ssl_certificate_key",
            "ssl_trusted_certificate", "ssl_protocols", "ssl_ecdh_curve", "ssl_ciphers", "ssl_prefer_server_ciphers", "ssl_session_timeout",
            "ssl_session_cache", "ssl_session_tickets", "ssl_stapling", "ssl_stapling_verify", "resolver", "add_header", "set", "if", "root",
            "disable_symlinks", "index", "location", "deny", "try_files", "fastcgi_split_path_info", "fastcgi_pass", "fastcgi_index",
            "fastcgi_read_timeout", "fastcgi_param", "include", "expires", "error_page", "internal", "access_log", "error_log");

    /**
     * A name server as resolver takes it: an IPv4 address in dotted digits, or an IPv6 one in brackets of hexadecimal
     * digits and colons only (no zone such as %vtnet0, which Java's parser takes and nginx does not). Pure.
     */
    static boolean nameServer(String w) {
        if (w.matches("\\[[0-9A-Fa-f:]{2,39}]")) return TrustedProxy.address(w.substring(1, w.length() - 1)) instanceof java.net.Inet6Address;
        return w.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") && TrustedProxy.address(w) instanceof java.net.Inet4Address;
    }

    /**
     * What is wrong with a drawn file, or an empty list: only the template's directives, `include` only of
     * fastcgi_params, every path inside the site's own folder, PHP's socket one the panel makes (the server's shared
     * or the site's own, on the server or in a PHP jail), one server block. Checked before nginx is asked: nginx's
     * master runs as root and opens what the file names. Pure.
     */
    public static List<String> guard(String text, String domain, Path sitesRoot, String user) {
        List<String> bad = new ArrayList<>();
        String site = sitesRoot.resolve(domain).toString() + "/";
        int servers = 0;
        for (String l : lines(text)) {
            if (l.equals("}")) continue;
            String word = l.split("[\\s;{]", 2)[0];
            if (!DIRECTIVES.contains(word)) { bad.add("not the template's: " + l); continue; }
            if (word.equals("server")) servers++;
            if (word.equals("include") && !l.equals("include fastcgi_params;")) bad.add("include: " + l);
            // set, if and add_header only as the template writes them (a variable of the panel's, its own headers)
            if ((word.equals("set") || word.equals("if")) && !List.of(IMMUTABLE_UNSET, IMMUTABLE_BY_NAME, IMMUTABLE_BY_QUERY).contains(l))
                bad.add("not the template's " + word + ": " + l);
            if (word.equals("add_header") && !List.of(hstsLine(false), hstsLine(true), NOSNIFF, REFERRER, FRAMES, CACHE_CONTROL).contains(l))
                bad.add("not the template's add_header: " + l);
            if (word.equals("resolver")) {
                String[] w = l.replaceAll(";$", "").split(" ");
                for (int i = 1; i < w.length; i++)
                    if (!nameServer(w[i]) && !w[i].equals("valid=300s") && !w[i].equals("ipv6=off")) bad.add("resolver: " + l);
                if (w.length < 2 || !nameServer(w[1])) bad.add("resolver without a name server: " + l);
            }
            if (List.of("ssl_certificate", "ssl_certificate_key", "ssl_trusted_certificate", "access_log", "error_log").contains(word)
                    || word.equals("root")) {
                String path = l.substring(word.length()).trim().replaceAll(";$", "");
                if (!path.startsWith(site) || path.contains("..") || path.contains("$")) bad.add("a path outside the site: " + l);
            }
            if (word.equals("fastcgi_pass")) {
                String sock = l.replaceAll("^fastcgi_pass unix:|;$", "");
                boolean own = sock.equals(SiteUser.SHARED_SOCKET) || (user != null && (sock.equals(SiteUser.socketOf(user))
                        || sock.matches(Pattern.quote(PhpJails.jailsRoot) + "/php[0-9]{2,3}/var/run/php-fpm-" + Pattern.quote(user) + "\\.sock")));
                if (!own) bad.add("a socket the panel does not make: " + l);
            }
        }
        if (servers != 1) bad.add("server blocks: " + servers);
        return bad;
    }

    // ===================== stored settings =====================

    /** The panel's settings, one row per site; tests replace them. */
    static SitePhp.Settings store = new SitePhp.Settings() {
        @Override public String get(String key) { return SitePhp.settings.get(key); }
        @Override public void set(String key, String value) { SitePhp.settings.set(key, value); }
    };
    static final String KEY = "site_config_";

    /** A site's stored settings, or null when none are stored yet. */
    public static Settings stored(String domain) {
        String v = store.get(KEY + domain);
        if (v == null || v.isBlank()) return null;
        try {
            return Settings.of(new JSONObject(v));
        } catch (Exception e) {
            return null;
        }
    }

    /** The settings and the fingerprint of the file drawn from them (how the start knows the panel's own file). */
    static void save(String domain, Settings s, String drawn) {
        store.set(KEY + domain, s == null ? "" : s.json().put("drawn", sha256(drawn)).toString());
    }

    /** The fingerprint of the last file drawn for the site, "" when none is stored. */
    static String drawnFingerprint(String domain) {
        String v = store.get(KEY + domain);
        if (v == null || v.isBlank()) return "";
        try {
            return new JSONObject(v).optString("drawn", "");
        } catch (Exception e) {
            return "";
        }
    }

    static String sha256(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The lines of a hand-edited file the start did not keep (one per line), "" when none. */
    public static String notKeptNote(String domain) {
        String v = store.get(KEY + "notkept_" + domain);
        return v == null ? "" : v;
    }

    /** The lines not kept seen by the administrator: no longer said. */
    public static void notKeptSeen(String domain) {
        store.set(KEY + "notkept_" + domain, "");
    }

    /** A site deleted (VirtualHost.delete): its settings and its note forgotten. */
    public static void forget(String domain) {
        store.set(KEY + domain, "");
        notKeptSeen(domain);
    }

    /** A site's settings: the stored ones, else read from its file as it is. */
    public static Settings settings(String domain) throws IOException {
        Settings s = stored(domain);
        if (s != null) return s;
        return read(Files.readString(conf(domain), StandardCharsets.UTF_8), domain);
    }

    static Path conf(String domain) {
        return VirtualHost.vhosts.resolve(domain + ".conf");
    }

    // ===================== writing =====================

    /** What a write did: null when nginx took it (and reloaded, if asked), otherwise why not, all put back. */
    public record Outcome(String why, String before) {
        public boolean ok() { return why == null; }
    }

    /**
     * The site's file drawn from these settings and written: checked, a copy kept, nginx -t, refused put back (the file
     * and the stored settings of before). With {@code reload}, a graceful reload after (a caller that moves PHP reloads
     * when its own steps are ready). The file of before is in the outcome, for a caller that undoes more.
     */
    public static synchronized Outcome write(String domain, Settings s, boolean reload) throws IOException {
        if (!VirtualHost.acceptableName(domain)) return new Outcome("not a site's name: " + domain, null);
        Path conf = conf(domain);
        String before = Files.isRegularFile(conf, LinkOption.NOFOLLOW_LINKS) ? Files.readString(conf, StandardCharsets.UTF_8) : null;
        String storedBefore = store.get(KEY + domain);
        String user = SiteUser.siteUserOf(domain).map(SiteUser.User::name).orElse(null);
        String text = render(domain, s, env(domain));
        List<String> bad = guard(text, domain, VirtualHost.sitesRoot(), user);
        if (!bad.isEmpty()) return new Outcome("the drawn file is not the template's: " + String.join("; ", bad), before);
        if (text.equals(before)) {
            save(domain, s, text);
            return new Outcome(null, before);
        }
        VhostHistory.keep(domain, conf);
        AtomicReplace.text(conf, text, "rw-r--r--");
        save(domain, s, text);
        String refused = NginxControl.test.get();
        if (refused != null) {
            if (before == null) Files.deleteIfExists(conf); else AtomicReplace.text(conf, before, "rw-r--r--");
            store.set(KEY + domain, storedBefore == null ? "" : storedBefore);
            return new Outcome("nginx refused it, put back as it was: " + refused, before);
        }
        if (reload && !NginxControl.reload.getAsBoolean()) return new Outcome("nginx tested it but did not reload", before);
        return new Outcome(null, before);
    }

    // ===================== the start =====================

    /** What the start did to a site's file. */
    public record Drawn(String domain, String what, List<String> notKept) {}

    /**
     * At every start, each site's file compared with the one its settings draw (the stored ones, else read from the file):
     * the same, nothing written. Different, it is drawn again (a copy kept, nginx -t, put back if refused): a file the
     * panel drew itself (its fingerprint stored) only follows the template or the machine (IPv6, a chain), with nothing to
     * say; any other file (made before this stage, or edited by hand) has its lines the drawing does not keep recorded
     * ({@code site_config_notkept_<site>}) and said on the site check. One reload when something was drawn. The second
     * start: nothing. Never an error of its own.
     */
    public static List<Drawn> ensureAtBoot() {
        List<Drawn> out = new ArrayList<>();
        try {
            for (String domain : VirtualHost.inventory()) {
                try {
                    Path conf = conf(domain);
                    String before = Files.readString(conf, StandardCharsets.UTF_8);
                    Settings kept = stored(domain);
                    Settings s = kept != null ? kept : read(before, domain);
                    Env e = env(domain);
                    String drawn = render(domain, s, e);
                    if (drawn.equals(before)) {
                        if (kept == null || !drawnFingerprint(domain).equals(sha256(drawn))) save(domain, s, drawn);
                        continue;
                    }
                    List<String> lost = kept != null && drawnFingerprint(domain).equals(sha256(before)) ? List.of()
                            : notKept(before, drawn, domain, e.sitesRoot());
                    Outcome o = write(domain, s, false);
                    if (!o.ok()) {
                        out.add(new Drawn(domain, "NOT drawn: " + o.why(), lost));
                        continue;
                    }
                    if (!lost.isEmpty()) store.set(KEY + "notkept_" + domain, String.join("\n", lost));
                    out.add(new Drawn(domain, lost.isEmpty() ? "drawn again" : "drawn again, lines not kept", lost));
                } catch (Exception e) {
                    out.add(new Drawn(domain, "NOT drawn: " + e.getMessage(), List.of()));
                }
            }
            if (out.stream().anyMatch(d -> d.what().startsWith("drawn again"))) NginxControl.reload.getAsBoolean();
            for (Drawn d : out) {
                if (d.what().startsWith("drawn again"))
                    LOGGER.info("[SiteConfig] DONE: " + d.domain() + ": " + d.what() + (d.notKept().isEmpty() ? "" : " " + d.notKept()));
                else
                    LOGGER.warning("[SiteConfig] " + d.domain() + ": " + d.what());
            }
        } catch (Throwable t) {
            LOGGER.warning("[SiteConfig] not checked at this start: " + t.getMessage());
        }
        return out;
    }
}
