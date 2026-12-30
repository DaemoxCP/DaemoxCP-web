package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * The sites kept apart from each other (28/11/2026, security review, group C, part 1):
 *
 *  1. nginx serves no link to another owner's file (disable_symlinks if_not_owner) and no hidden file, HSTS stays on
 *     cached static files: SiteConfig's template, the only one (until VHOST-OVERHAUL.md stage 2 VhostHardening added
 *     the lines by text; the files already there are drawn at the start, SiteConfigTest);
 *  2. SiteKeys: a site's certificate and key root's only (ssl/ 0700, the key 0600), at its creation, its update, the
 *     SSL fixes and every start;
 *  3. ServiceLogs: nginx's log folder root's, the logs of nginx and PHP without rights for others; PhpIsolation: no
 *     site looks into or empties the shared OPcache;
 *  4. in the sources: no key given to the group www any more.
 *
 * Parts 2 and 3 change owners for real as root on FreeBSD (on the VM); elsewhere they say SKIPPED. From the project's
 * folder, or a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SitesIsolationTest
 */
public class SitesIsolationTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final boolean ROOT = "root".equals(System.getProperty("user.name"));
    static final boolean FREEBSD = System.getProperty("os.name", "").toLowerCase().contains("freebsd");
    static final Path SRC = Path.of("src/main/java/org/daemoxcp/web");

    static String describe(Path p) throws IOException {
        PosixFileAttributes a = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }

    public static void main(String[] args) throws Exception {
        hardening();
        keys();
        logs();
        opcache();
        choices();
        sources();
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    // ===================== 1 =====================

    static void hardening() throws Exception {
        System.out.println("== 1. What nginx serves of a site (SiteConfig's template) ==");
        SiteConfig.Env env = new SiteConfig.Env(Path.of("/home/panel"), true, false);
        String h = SiteConfig.render("shop.example.net", new SiteConfig.Settings("", 0, "production", null), env);
        int root = h.indexOf("    root /home/panel/shop.example.net/public_html;"), symlinks = h.indexOf("    " + SiteConfig.SYMLINKS),
                hidden = h.indexOf("    " + SiteConfig.HIDDEN), slash = h.indexOf("    location / {"), php = h.indexOf("    location ~ \\.php$ {");
        check("disable_symlinks if_not_owner from=$document_root, right after the site's root (its comment between)", symlinks > root
                && h.substring(root, symlinks).split("\n").length == 2 && SiteConfig.SYMLINKS.equals("disable_symlinks if_not_owner from=$document_root;"));
        check("the hidden files' location before every other location, the PHP one included", hidden > 0 && hidden < slash && slash < php
                && h.contains(SiteConfig.HIDDEN + "\n        deny all;\n    }\n"));
        check("the regular expression nginx gets: .well-known allowed, every other dot name denied",
                SiteConfig.HIDDEN.equals("location ~ /\\.(?!well-known/) {"));
        String hc = SiteConfig.render("shop.example.net", new SiteConfig.Settings("", 30, "production", null), env);
        check("the caching block has the server's headers again (an add_header there replaces the server's)",
                hc.contains("        add_header Cache-Control $daemoxcp_immutable;\n" + SiteConfig.HEADERS_AGAIN
                        + "        add_header Strict-Transport-Security \"max-age=63072000; includeSubDomains\" always;\n"
                        + "        " + SiteConfig.NOSNIFF + "\n        " + SiteConfig.REFERRER + "\n        " + SiteConfig.FRAMES + "\n    }"));
        check("  without caching neither, HSTS once in the server", !h.contains(SiteConfig.HEADERS_AGAIN) && h.split("Strict-Transport-Security", -1).length == 2);
        check("  the files already on the server get them at the start: SiteConfig draws them (SiteConfigTest, section 6)",
                Files.readString(SRC.resolve("RootPartStart.java")).contains("SiteConfig.ensureAtBoot();"));
    }

    // ===================== 2 =====================

    static void keys() throws Exception {
        System.out.println("\n== 2. SiteKeys ==");
        check("the key 0600, the rest 0644, the folder 0700", SiteKeys.modeOf("shop.example.net.key").equals("rw-------")
                && SiteKeys.modeOf("shop.example.net.crt").equals("rw-r--r--") && SiteKeys.FOLDER_MODE.equals("rwx------"));
        if (!(ROOT && FREEBSD)) { System.out.println("  SKIPPED the real owners (root on FreeBSD only)"); return; }
        Path base = Files.createTempDirectory("site-keys");
        try {
            Path site = Files.createDirectories(base.resolve("shop.example.net"));
            Path ssl = Files.createDirectories(site.resolve("ssl"));
            Path key = Files.writeString(ssl.resolve("shop.example.net.key"), "KEY");
            Path crt = Files.writeString(ssl.resolve("shop.example.net.crt"), "CRT");
            Path decoy = Files.writeString(base.resolve("elsewhere"), "x");
            Files.createSymbolicLink(ssl.resolve("planted.key"), decoy);
            // As the panel left them until 28/11/2026.
            run("/usr/sbin/chown", "root:www", ssl.toString(), key.toString());
            run("/bin/chmod", "750", ssl.toString());
            run("/bin/chmod", "640", key.toString());
            check("the old rights are problems: " + SiteKeys.problems(site).size(), SiteKeys.problems(site).size() >= 3);
            List<String> done = SiteKeys.secure(site);
            check("made root's: " + done, !done.isEmpty());
            check("ssl/ root:wheel 0700, the key 0600, the certificate 0644: " + describe(ssl) + ", " + describe(key) + ", " + describe(crt),
                    describe(ssl).equals("root:wheel rwx------") && describe(key).equals("root:wheel rw-------") && describe(crt).equals("root:wheel rw-r--r--"));
            check("a link in ssl/ removed, its target untouched", !Files.exists(ssl.resolve("planted.key"), LinkOption.NOFOLLOW_LINKS)
                    && Files.readString(decoy).equals("x"));
            check("no problem left, and nothing to do a second time", SiteKeys.problems(site).isEmpty() && SiteKeys.secure(site).isEmpty());
            check("the contents untouched", Files.readString(key).equals("KEY") && Files.readString(crt).equals("CRT"));
        } finally {
            delete(base);
        }
    }

    // ===================== 3 =====================

    static void logs() throws Exception {
        System.out.println("\n== 3. ServiceLogs ==");
        String script = new org.daemoxcp.web.scripts.NginxScript().getScriptContent();
        // Since PHP-JAILS.md stage 7 the installer puts no PHP on the server: no PHP log of the server's to make.
        check("the installer makes nginx's log folder root's 0755, and no PHP log on the server (PHP runs in its jail)",
                script.contains("chown root:wheel /var/log/nginx\nchmod 755 /var/log/nginx\n") && !script.contains("chown www:www /var/log/nginx")
                        && !script.contains("php_errors.log") && !script.contains("php-fpm.log"));
        if (!(ROOT && FREEBSD)) { System.out.println("  SKIPPED the real owners (root on FreeBSD only)"); return; }
        Path base = Files.createTempDirectory("service-logs");
        Path savedDir = ServiceLogs.nginxLogs;
        List<Path> savedPhp = ServiceLogs.phpLogs;
        try {
            Path dir = Files.createDirectories(base.resolve("nginx"));
            Path access = Files.writeString(dir.resolve("access.log"), "203.0.113.5 GET /\n");
            Path decoy = Files.writeString(base.resolve("roots-file"), "root's");
            Files.createSymbolicLink(dir.resolve("error.log"), decoy);
            Files.createLink(dir.resolve("other.log"), decoy);
            Path php = Files.writeString(base.resolve("php_errors.log"), "PHP Warning in /home/panel/shop/x.php\n");
            run("/usr/sbin/chown", "www:www", dir.toString(), access.toString(), php.toString());
            run("/bin/chmod", "755", dir.toString());
            run("/bin/chmod", "644", access.toString(), php.toString());
            ServiceLogs.nginxLogs = dir;
            ServiceLogs.phpLogs = List.of(php, base.resolve("missing.log"));
            List<String> done = ServiceLogs.apply();
            check("the folder root:wheel 0755 (www can no longer put a link where root writes): " + describe(dir), describe(dir).equals("root:wheel rwxr-xr-x"));
            check("the access log still www's, without rights for others: " + describe(access), describe(access).equals("www:www rw-r-----"));
            check("the PHP log the same: " + describe(php), describe(php).equals("www:www rw-r-----"));
            check("the link and the second name removed, the file of root's untouched", !Files.exists(dir.resolve("error.log"), LinkOption.NOFOLLOW_LINKS)
                    && !Files.exists(dir.resolve("other.log"), LinkOption.NOFOLLOW_LINKS) && Files.readString(decoy).equals("root's"));
            check("the next start: nothing to do (" + done.size() + " changes the first time)", ServiceLogs.apply().isEmpty() && done.size() >= 4);
            // Only root can make names there now: a log led elsewhere by whoever manages the server stays.
            Files.createSymbolicLink(dir.resolve("error.log"), decoy);
            Files.createLink(dir.resolve("other.log"), decoy);
            check("in the folder that was root's already, root's own link and second name stay", ServiceLogs.apply().isEmpty()
                    && Files.isSymbolicLink(dir.resolve("error.log")) && Files.exists(dir.resolve("other.log")) && Files.readString(decoy).equals("root's"));
            run("/usr/sbin/chown", "-h", "www:www", dir.resolve("error.log").toString());
            check("a link of somebody else's goes", ServiceLogs.apply().size() == 1 && !Files.exists(dir.resolve("error.log"), LinkOption.NOFOLLOW_LINKS));
        } finally {
            ServiceLogs.nginxLogs = savedDir;
            ServiceLogs.phpLogs = savedPhp;
            delete(base);
        }
    }

    // ===================== 3b =====================

    static void opcache() throws Exception {
        System.out.println("\n== 3b. PhpIsolation ==");
        check("the API only from /var/empty/ (no site's path), permissions checked per user",
                PhpIsolation.LINES.contains("opcache.restrict_api = /var/empty/") && PhpIsolation.LINES.contains("opcache.validate_permission = 1")
                        && PhpIsolation.LINES.contains("opcache.validate_root = 1"));
        check("read after php.ini and after every ext-NN file of the scan folder (zz-)", PhpIsolation.FILE.compareTo("ext-99-x.ini") > 0
                && PhpIsolation.FILE.endsWith(".ini"));
        Path base = Files.createTempDirectory("php-isolation");
        Path saved = PhpIsolation.scanFolder;
        try {
            PhpIsolation.scanFolder = base.resolve("missing");
            check("PHP not installed (no scan folder): nothing written", !PhpIsolation.apply());
            PhpIsolation.scanFolder = base;
            check("written", PhpIsolation.apply() && Files.readString(base.resolve(PhpIsolation.FILE)).equals(PhpIsolation.text()));
            check("  0644, and nothing to do the next time", !PhpIsolation.apply()
                    && PosixFilePermissions.toString(Files.getPosixFilePermissions(base.resolve(PhpIsolation.FILE))).equals("rw-r--r--"));
            Files.writeString(base.resolve(PhpIsolation.FILE), "opcache.restrict_api =\n");
            check("changed by hand: it stays", !PhpIsolation.apply() && Files.readString(base.resolve(PhpIsolation.FILE)).equals("opcache.restrict_api =\n"));
            Path other = Files.writeString(base.resolve("other"), "x\n");
            Files.delete(base.resolve(PhpIsolation.FILE));
            Files.createSymbolicLink(base.resolve(PhpIsolation.FILE), other);
            check("a link in its place: it stays, its target untouched", !PhpIsolation.apply()
                    && Files.isSymbolicLink(base.resolve(PhpIsolation.FILE)) && Files.readString(other).equals("x\n"));
        } finally {
            PhpIsolation.scanFolder = saved;
            delete(base);
        }
        check("the PHP page's own OPcache figures lift the restriction for that one command",
                Files.readString(SRC.resolve("handlers/php/PhpOpcache.java")).contains("\"-d\", \"opcache.restrict_api=\""));
    }

    // ===================== 3c =====================

    static void choices() throws Exception {
        System.out.println("\n== 3c. The PHP a new site may ask for (SiteUser.isolate) ==");
        SitePhp.Settings keep = SitePhp.settings;
        java.util.Map<String, String> stored = new java.util.HashMap<>();
        SitePhp.settings = new SitePhp.Settings() {
            @Override public String get(String k) { return stored.getOrDefault(k, ""); }
            @Override public void set(String k, String v) { stored.put(k, v); }
        };
        String bad = org.daemoxcp.web.i18n.I18n.tr("server.sitePhp.badChoice");
        // A site that does not exist: a choice taken goes on and says so; a choice refused is said before anything is looked at.
        String nowhere = "no-such-site.example.invalid";
        try {
            for (String c : new String[] { "nonsense", "8", "8.4.1", "../8.4", "php84", "", "HOST", "Default" })
                check("the choice \"" + c + "\" refused before anything else", bad.equals(SiteUser.isolate(nowhere, c).optString("error")));
            check("\"default\" and a version taken (the site is then looked for, and not found)",
                    !bad.equals(SiteUser.isolate(nowhere, "default").optString("error")) && !bad.equals(SiteUser.isolate(nowhere, "8.4").optString("error"))
                            && !SiteUser.isolate(nowhere, "default").optString("error").isEmpty());
            stored.put(SitesToJails.MOVED, "1");
            check("the sites moved to the jails: the server's PHP refused", bad.equals(SiteUser.isolate(nowhere, "host").optString("error")));
            stored.put(SitesToJails.MOVED, "");
            boolean hostPhp = !PhpJails.hostVersion().isEmpty();
            check("not moved: the server's PHP " + (hostPhp ? "taken (it is installed here)" : "refused (this server has none)"),
                    bad.equals(SiteUser.isolate(nowhere, "host").optString("error")) != hostPhp);
        } finally {
            SitePhp.settings = keep;
        }
    }

    // ===================== 4 =====================

    static void sources() throws IOException {
        System.out.println("\n== 4. In the sources ==");
        List<String> found = new ArrayList<>();
        try (Stream<Path> s = Files.walk(SRC)) {
            for (Path f : s.filter(p -> p.toString().endsWith(".java")).toList()) {
                String[] lines = Files.readString(f, StandardCharsets.UTF_8).split("\n");
                for (int i = 0; i < lines.length; i++) {
                    String l = lines[i].strip();
                    if (l.startsWith("//") || l.startsWith("*")) continue;
                    if ((l.contains("root:www") && (l.contains("key") || l.contains("ssl") || l.contains("sslDir"))) || l.matches(".*chmod 640 '.*key.*"))
                        found.add(SRC.relativize(f) + ":" + (i + 1));
                }
            }
        }
        check("no key or ssl folder given to the group www: " + found, found.isEmpty());
        for (String handler : List.of("system/SiteMaking.java", "system/SiteCertificateInstall.java", "system/SiteChecker.java",
                "system/SiteOps.java"))
            check(handler + " gives the rights through SiteKeys", Files.readString(SRC.resolve(handler)).contains("SiteKeys."));
        // Written with the umask (0644) and then made 0600: the rights must come AFTER the key is written.
        String create = Files.readString(SRC.resolve("system/SiteMaking.java"));
        check("the site's creation gives the rights after it writes the key", create.indexOf("DiskCopy.write(keyPath")
                < create.lastIndexOf("SiteKeys.secureQuietly(") && create.indexOf("DiskCopy.write(keyPath") > 0);
        String update = Files.readString(SRC.resolve("system/SiteCertificateInstall.java"));
        int keyWrite = update.indexOf("AtomicReplace.text(ssl.resolve(domain + \".key\"), key, SiteKeys.KEY_MODE)");
        check("a certificate's install (pasted or Let's Encrypt) gives the rights after it writes the key, the key 0600 from the start",
                keyWrite > 0 && update.indexOf("SiteKeys.secureQuietly(", keyWrite) > keyWrite);
        // The owner's decision (28/11/2026): no site on the shared pool. A site that cannot be isolated is taken away.
        // Taken away by undoCreation, which deletes it as a site is deleted (its pool, its user, VHOST-OVERHAUL.md stage 5)
        // and removes the folder this making made.
        int iso = create.indexOf("SiteUser.isolate(safeDomain, a.php())"), fails = create.indexOf("if (!isolation.optBoolean(\"success\")) {"),
                removed = create.indexOf("String undone = undoCreation(safeDomain, Paths.get(basePath, safeDomain), folderThere);", fails),
                undo = create.indexOf("public static String undoCreation(");
        check("a new site that cannot be isolated is removed again, with its reason", iso > 0 && fails > iso && removed > fails
                && create.indexOf("server.site.notCreatedNotIsolated", removed) > removed && !create.contains("server.site.createdNotIsolated")
                && undo > 0 && create.indexOf("VirtualHost.delete(domain, false", undo) > undo);
        // Whatever its host and REQUIRE (29/11/2026: 'localhost' or '%', SSL or X509), the limit is in the CREATE USER itself.
        check("a new site's MySQL user holds at most SiteUserGrants.MAX_USER_CONNECTIONS connections", Files.readString(
                SRC.resolve("handlers/mysql/CreateMysqlUserDatabase.java")).contains("+ \" WITH MAX_USER_CONNECTIONS \" + org.daemoxcp.web.system.SiteUserGrants.MAX_USER_CONNECTIONS;")
                && SiteUserGrants.MAX_USER_CONNECTIONS == 30);
        String main = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        check("the start-up steps: the sites' files drawn (SiteConfig), SiteKeys, ServiceLogs, PhpIsolation, every site isolated", main.contains("SiteConfig.ensureAtBoot();")
                && main.contains("SiteKeys.ensureAtBoot();") && main.contains("ServiceLogs.ensureAtBoot();") && main.contains("PhpIsolation.ensureAtBoot();")
                && main.contains("SiteUser.ensureAtBoot();"));
    }

    static void run(String... cmd) {
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(Duration.ofSeconds(20), cmd);
        if (!r.success()) System.out.println("  (" + String.join(" ", cmd) + ": " + r.outputTrim() + ")");
    }

    static void delete(Path base) throws IOException {
        try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
    }
}
