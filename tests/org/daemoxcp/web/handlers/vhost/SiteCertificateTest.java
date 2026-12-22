package org.daemoxcp.web.handlers.vhost;

import org.daemoxcp.web.system.SiteCertificateCheck;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * VHOST-OVERHAUL.md stage 1, the parts in the vhost handlers: a site's certificate checked before anything is written
 * (real certificates made with openssl: the right one, another name, an alias it does not cover, another key, expired).
 * A refused certificate change put back and caching tested before it is said done write the site's nginx file through
 * SiteConfig: they are in SiteConfigTest, which moves the sites' folders. Run as root on the VM (openssl).
 */
public class SiteCertificateTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static void openssl(Path dir, String name, String cn, String san, int days) throws Exception {
        Process p = new ProcessBuilder("/usr/bin/openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
                "-days", String.valueOf(days), "-subj", "/CN=" + cn, "-addext", "subjectAltName=" + san,
                "-keyout", dir.resolve(name + ".key").toString(), "-out", dir.resolve(name + ".crt").toString())
                .redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        if (p.waitFor() != 0) throw new IllegalStateException("openssl failed for " + name);
    }

    static String read(Path p) throws Exception { return Files.readString(p, StandardCharsets.UTF_8); }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("site-cert");
        try {
            System.out.println("== 1. The certificate fits the site ==");
            openssl(base, "a", "a.example.org", "DNS:a.example.org,DNS:www.a.example.org", 30);
            openssl(base, "other", "a.example.org", "DNS:a.example.org", 30);
            openssl(base, "wild", "*.example.org", "DNS:*.example.org", 30);
            String crt = read(base.resolve("a.crt")), key = read(base.resolve("a.key")), otherKey = read(base.resolve("other.key"));
            Instant now = Instant.now();
            check("its name and an alias it covers, its own key, self-signed: fits", SiteCertificateCheck.problems("a.example.org", "www.a.example.org", crt, key, "", now) == null);
            String p = SiteCertificateCheck.problems("b.example.org", "", crt, key, "", now);
            check("another site's name: refused, said in a site's words (" + p + ")", p != null && p.contains("b.example.org") && !p.contains("panel"));
            p = SiteCertificateCheck.problems("a.example.org", "shop.example.org", crt, key, "", now);
            check("an alias it does not cover: refused, named (" + p + ")", p != null && p.contains("shop.example.org"));
            check("another key: refused", SiteCertificateCheck.problems("a.example.org", "", crt, otherKey, "", now) != null);
            check("expired (seen 60 days from now): refused", SiteCertificateCheck.problems("a.example.org", "", crt, key, "", now.plus(Duration.ofDays(60))) != null);
            check("a wildcard for a subdomain and its alias: fits", SiteCertificateCheck.problems("shop.example.org", "blog.example.org",
                    read(base.resolve("wild.crt")), read(base.resolve("wild.key")), "", now) == null);
            check("a chain that is no certificate: refused", SiteCertificateCheck.problems("a.example.org", "", crt, key, "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----", now) != null);

        } finally {
            try (Stream<Path> s = Files.walk(base)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }

        System.out.println("\n== 4. In the sources (run from the project's folder) ==");
        String src = "src/main/java/org/daemoxcp/web/";
        String create = read(Path.of(src + "system/SiteMaking.java")), update = read(Path.of(src + "system/SiteUpdate.java"));
        String start = read(Path.of(src + "RootPartStart.java")), delete = read(Path.of(src + "system/SiteOps.java"));
        check("the making checks the certificate before writing anything, and undoes itself when the script fails",
                create.indexOf("String certProblems = SiteCertificateCheck.problems(safeDomain") > 0
                        && create.indexOf("String certProblems = SiteCertificateCheck.problems(safeDomain") < create.indexOf("Files.createDirectories(Paths.get(basePath")
                        && create.contains("if (certProblems != null) {")
                        && create.contains("String undone = undoCreation(safeDomain, Paths.get(basePath, safeDomain), folderThere);"));
        String install = read(Path.of(src + "system/SiteCertificateInstall.java"));
        check("the change checks the certificate first, and puts everything back when nginx refuses it",
                update.contains("String certProblems = SiteCertificateCheck.problems(domain") && update.contains("if (certProblems != null) {")
                        && update.indexOf("if (certProblems != null) {") < update.indexOf("SiteCertificateInstall.install(")
                        && install.contains("snapshot(certificateFiles(domain))") && install.contains("String back = putBack(")
                        && install.indexOf("snapshot(certificateFiles(domain))") < install.indexOf("String notDone = write("));
        check("every start moves the copies of before and writes the logs' rotation; a site made or deleted writes it again",
                start.contains("VhostHistory.ensureAtBoot(") && start.contains("SiteLogs.ensureQuietly();") && create.contains("SiteLogs.ensureQuietly();")
                        && delete.contains("SiteLogs.ensureQuietly();"));
        check("  at the start after the sites got their own users (on a server moving from FreeBSD Web Panel the first start"
                + " wrote it for no site, the second for all of them)",
                start.indexOf("SiteLogs.ensureQuietly();") > start.indexOf("SiteUser.ensureAtBoot();") && start.indexOf("SiteUser.ensureAtBoot();") > 0
                        && start.indexOf("SiteLogs.ensureQuietly();") == start.lastIndexOf("SiteLogs.ensureQuietly();"));
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
