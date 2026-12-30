package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;
import org.daemoxcp.web.util.SmallFiles;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * The boundary between a PHP jail and the host (SITE-JAIL-BOUNDARY.md), stage 1: identity, provenance, limits. Security
 * review of 01/12/2026, F8, F25, F34, F61, F62, F68, F69 (F8 and F34 also in SiteCronTest and JailCronTest).
 *
 * <ol>
 *   <li>A person of the server for crontab(1) (CronAllow.person): never a site's account, even with a real shell, nor the
 *       panel's users; a site's account is found by its home, not by the full name it may change (F61).</li>
 *   <li>Whose crontab may give a job to a site's (SiteCron.rootOrPerson): root's and the people's, read from passwd (F8).</li>
 *   <li>Crontabs read with a ceiling, the sites' list read once per page (F69).</li>
 *   <li>Certificates: never a link, never a FIFO, never more than 1 MB (SmallFiles, F68), and the readers use it.</li>
 *   <li>The jails' datasets without setuid (F62): with -De2e.vm=yes, on the VM, a setuid copy of id left in a jail's
 *       /tmp gives root to nobody from the host's path before, not after; PHP-FPM still starts in the jail.</li>
 * </ol>
 * Run as root on the VM; created by Pietro Giuseppe D'Amico.
 */
public class SiteJailBoundaryTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        Path t = Files.createTempDirectory("sitejail.");
        try {
            people();
            trustedSources(t);
            ceilings(t);
            certificates(t);
            sources();
            if ("yes".equals(System.getProperty("e2e.vm"))) noSetuid();
            else System.out.println("\n(-De2e.vm=yes runs the jails' setuid part, on the VM only)");
        } finally {
            try (Stream<Path> s = Files.walk(t)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(q); }
        }
        System.out.println("\n" + (failed == 0 ? "ALL OK" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    static final String SITES = "/home/panel";

    static void people() {
        System.out.println("== 1. A person of the server, for crontab(1) (F61) ==");
        Path keep = SiteUser.sites;
        SiteUser.sites = Path.of(SITES);
        try {
            check("mario: uid 1001, /bin/sh, his home: a person", CronAllow.person("mario", 1001, "/home/mario", "/bin/sh"));
            check("a site's account that changed its shell to a real one: not a person (its home is a site's)",
                    !CronAllow.person("blog_it", 1004, SITES + "/blog.it", "/bin/sh"));
            check("the panel's own users, whatever their shell and home: not people",
                    !CronAllow.person(PanelSeparation.USER, 1002, "/var/db/daemoxcp", "/bin/sh")
                            && !CronAllow.person(WorkPart.USER, 1003, "/var/db/daemoxcp_work", "/bin/sh"));
            check("nologin, a service's uid, nobody: not people", !CronAllow.person("x", 1001, "/home/x", "/usr/sbin/nologin")
                    && !CronAllow.person("x", 999, "/home/x", "/bin/sh") && !CronAllow.person("nobody", 65534, "/nonexistent", "/bin/sh")
                    && !CronAllow.person("x", 1001, "/home/x", null));
            List<String> lines = List.of("root:*:0:0:Charlie &:/root:/bin/sh",
                    "blog_it:*:1004:1004:Panel site blog.it:" + SITES + "/blog.it:/usr/sbin/nologin",
                    "shop_it:*:1005:1005:Panel site blog.it:" + SITES + "/shop.it:/usr/sbin/nologin",
                    "mario:*:1001:1001:Panel site blog.it:/home/mario:/bin/sh");
            List<String> allowed = CronAllow.allowed(lines, u -> false);
            check("the allow file: root, the site's account, mario (a person, his full name does not matter): " + allowed,
                    allowed.contains("root") && allowed.contains("blog_it") && allowed.contains("mario"));
            check("  an account that took another site's full name (shop_it as blog.it): not a site's, not a person: left out",
                    !allowed.contains("shop_it"));
            check("  a site's account whose site runs in a jail: left out of the server's",
                    !CronAllow.allowed(lines, u -> u.equals("blog_it")).contains("blog_it"));
        } finally {
            SiteUser.sites = keep;
        }
    }

    static void trustedSources(Path t) throws IOException {
        System.out.println("\n== 2. Whose crontab may give a job to a site's (F8) ==");
        Path keepPasswd = SiteUser.passwd, keepSites = SiteUser.sites;
        SiteUser.sites = Path.of(SITES);
        SiteUser.passwd = Files.writeString(t.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n"
                + "toor:*:0:0:Bourne-again Superuser:/root:/bin/sh\n"
                + "www:*:80:80:World Wide Web Owner:/nonexistent:/usr/sbin/nologin\n"
                + "mario:*:1001:1001:Mario:/home/mario:/bin/sh\n"
                + PanelSeparation.USER + ":*:1002:1002:DaemoxCP web:/var/db/daemoxcp:/bin/sh\n"
                + "shop_it:*:1003:1003:Panel site blog.it:" + SITES + "/shop.it:/usr/sbin/nologin\n"
                + "blog_it:*:1004:1004:Panel site blog.it:" + SITES + "/blog.it:/usr/sbin/nologin\n"
                + "fake_it:*:1006:1006:Mario:" + SITES + "/fake.it:/bin/sh\n");
        try {
            check("blog.it's account: blog_it, not shop_it that took its full name and comes first in passwd (F25)",
                    SiteUser.siteUserOf("blog.it").map(SiteUser.User::name).orElse("").equals("blog_it"));
            check("  shop.it has no account of its own (shop_it's comment is not its): none",
                    SiteUser.siteUserOf("shop.it").isEmpty());
            check("  the users of the sites: blog_it only: " + SiteUser.sitesByUser(),
                    SiteUser.sitesByUser().equals(Map.of("blog_it", "blog.it")));
            check("root and toor (uid 0), mario (a person): trusted", SiteCron.rootOrPerson("root") && SiteCron.rootOrPerson("toor")
                    && SiteCron.rootOrPerson("mario"));
            check("a site's account, www, the panel's user, an account under the sites with a shell, one not in passwd: not",
                    !SiteCron.rootOrPerson("blog_it") && !SiteCron.rootOrPerson("www") && !SiteCron.rootOrPerson(PanelSeparation.USER)
                            && !SiteCron.rootOrPerson("fake_it") && !SiteCron.rootOrPerson("nobody_here"));
        } finally {
            SiteUser.passwd = keepPasswd;
            SiteUser.sites = keepSites;
        }
    }

    /** A Cron page's system: crontabs in a map, a TooLarge for the one named. */
    static final class Os implements CronManagement.OsAccess {
        final Map<String, String> crontab = new TreeMap<>();
        String tooLarge;
        @Override public String read(String u) throws IOException {
            if (u.equals(tooLarge)) throw new JailFiles.TooLarge(Path.of("/var/cron/tabs").resolve(u), CronManagement.READ_CEILING);
            return crontab.get(u);
        }
        @Override public void install(String u, String text) { crontab.put(u, text); }
        @Override public void remove(String u) { crontab.remove(u); }
        @Override public List<String> usersWithCrontab() {
            List<String> l = new ArrayList<>(crontab.keySet());
            if (tooLarge != null) l.add(tooLarge);
            return l;
        }
        @Override public List<CronManagement.User> users() {
            return List.of(new CronManagement.User("root", 0, 0, "/root"), new CronManagement.User("mario", 1001, 1001, "/home/mario"),
                    new CronManagement.User("big", 1007, 1007, "/home/big"), new CronManagement.User("blog_it", 1004, 1004, SITES + "/blog.it"),
                    new CronManagement.User("shop_it", 1005, 1005, SITES + "/shop.it"));
        }
        @Override public List<String> groups(String u) { return List.of("0"); }
        @Override public String log() { return ""; }
        @Override public Map<String, String> isSystem() { return Map.of(); }
        @Override public Process start(List<String> c, Map<String, String> e, Path d) { throw new UnsupportedOperationException(); }
    }

    static void ceilings(Path t) throws Exception {
        System.out.println("\n== 3. Crontabs read with a ceiling, the sites read once per page (F69) ==");
        Path root = Files.createDirectories(t.resolve("jail"));
        Path tabs = Files.createDirectories(root.resolve("var/cron/tabs"));
        Files.write(tabs.resolve("big"), new byte[CronManagement.READ_CEILING + 1]);
        Files.writeString(tabs.resolve("small"), "0 3 * * * true\n");
        boolean refused = false;
        try {
            JailFiles.readBytes(root, tabs.resolve("big"), CronManagement.READ_CEILING);
        } catch (JailFiles.TooLarge e) {
            refused = e.limit == CronManagement.READ_CEILING;
        }
        check("a file one byte past the ceiling: TooLarge, not read", refused);
        check("  one under it: read", new String(JailFiles.readBytes(root, tabs.resolve("small"), CronManagement.READ_CEILING)).equals("0 3 * * * true\n"));
        check("the ceiling: what the panel writes at most and crontab's header", CronManagement.READ_CEILING == CronManagement.MAX_TEXT + 1024);

        String keepRoot = PhpJails.jailsRoot;
        PhpJails.jailsRoot = t.toString();
        Path j = Files.createDirectories(t.resolve(PhpJails.path("8.4").getFileName()).resolve("var/cron/tabs"));
        Files.write(j.resolve("big"), new byte[CronManagement.READ_CEILING + 1]);
        boolean jailRefused = false;
        try {
            JailCron.read("8.4", "big");
        } catch (JailFiles.TooLarge e) {
            jailRefused = true;
        } finally {
            PhpJails.jailsRoot = keepRoot;
        }
        check("a crontab in a jail larger than that: TooLarge (the jail's root writes it)", jailRefused);

        CronManagement.OsAccess keepOs = CronManagement.os;
        Path keepVersions = CronManagement.versionsFolder;
        var keepList = SiteCron.list;
        var keepUserOf = SiteCron.userOf;
        var keepTrusted = SiteCron.trustedSource;
        var keepJailOf = JailCron.jailOf;
        AtomicInteger listed = new AtomicInteger(), trustAsked = new AtomicInteger();
        Os os = new Os();
        try {
            CronManagement.os = os;
            CronManagement.versionsFolder = Files.createDirectories(t.resolve("versions"));
            SiteCron.list = () -> { listed.incrementAndGet(); return List.of("blog.it", "shop.it"); };
            SiteCron.userOf = d -> Optional.of(d.replace('.', '_'));
            SiteCron.trustedSource = o -> { trustAsked.incrementAndGet(); return o.equals("root"); };
            JailCron.jailOf = u -> null;
            StringBuilder many = new StringBuilder();
            for (int i = 0; i < 40; i++) many.append(i % 60).append(" 3 * * * php /home/panel/blog.it/public_html/j").append(i).append(".php\n");
            os.crontab.put("root", many.toString());
            os.crontab.put("mario", many.toString());
            os.tooLarge = "big";
            JSONObject body = CronManagement.listOf().body();
            JSONArray c = body.getJSONArray("crontab");
            JSONObject big = null;
            for (int i = 0; i < c.length(); i++) if (c.getJSONObject(i).optString("user").equals("big")) big = c.getJSONObject(i);
            check("the page with 80 jobs that name a site: the sites' list read once (" + listed.get() + "), whose crontab asked once per owner ("
                    + trustAsked.get() + ")", listed.get() == 1 && trustAsked.get() <= 2);
            check("a crontab past the ceiling: listed as too large, with no lines and the reason: "
                    + (big == null ? "none" : big.optString("warning")), big != null && big.optBoolean("tooLarge")
                    && big.getJSONArray("lines").isEmpty() && big.optString("warning").contains("big"));
            check("  the others listed as before (" + c.length() + ")", c.length() == 3 && body.optInt("toMove") == 40);
            listed.set(0);
            trustAsked.set(0);
            JSONObject moved = CronMoves.moveAll("pietro").body();
            check("Move all: root's 40 moved, mario's not (not trusted here), the too-large one skipped: " + moved.optInt("done"),
                    moved.optInt("done") == 40 && os.crontab.get("mario").equals(many.toString())
                            && os.crontab.get("blog_it").split("\n").length == 40);
            check("  the sites' list read once per round, not once per job (" + listed.get() + " for 41 rounds of 80 jobs)",
                    listed.get() <= 2 * 41);
        } finally {
            CronManagement.os = keepOs;
            CronManagement.versionsFolder = keepVersions;
            SiteCron.list = keepList;
            SiteCron.userOf = keepUserOf;
            SiteCron.trustedSource = keepTrusted;
            JailCron.jailOf = keepJailOf;
        }
    }

    static void certificates(Path t) throws Exception {
        System.out.println("\n== 4. Certificates: never a link, never a FIFO, never more than 1 MB (F68) ==");
        Path secret = t.resolve("root-only");
        Files.writeString(secret, "SECRET-F68\n");
        Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("rw-------"));
        Path crt = Files.writeString(t.resolve("site.crt"), "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n");
        Path link = Files.createSymbolicLink(t.resolve("link.crt"), secret);
        Path fifo = t.resolve("fifo.crt");
        Shell.Result mk = Shell.run(Duration.ofSeconds(10), "/usr/bin/mkfifo", fifo.toString());
        Path big = Files.write(t.resolve("big.crt"), new byte[SmallFiles.CERTIFICATE + 1]);
        check("a certificate: read", SmallFiles.certificate(crt).startsWith("-----BEGIN CERTIFICATE-----"));
        check("a link to a file of root's: present, not regular, not read",
                SmallFiles.present(link) && !SmallFiles.regular(link) && SmallFiles.certificate(link).isEmpty()
                        && SmallFiles.read(link, 1024) == null);
        long start = System.nanoTime();
        String[] fromFifo = new String[1];
        Thread reader = new Thread(() -> fromFifo[0] = SmallFiles.certificate(fifo));
        reader.setDaemon(true);
        reader.start();
        reader.join(5000);
        check("a FIFO (" + (mk.success() ? "made" : "NOT made: " + mk.outputTrim()) + "): not opened, the read ends at once ("
                + (System.nanoTime() - start) / 1_000_000 + " ms)", mk.success() && !reader.isAlive() && "".equals(fromFifo[0]));
        check("one byte past 1 MB: not read", SmallFiles.read(big, SmallFiles.CERTIFICATE) == null && SmallFiles.size(big) == SmallFiles.CERTIFICATE + 1);
        check("nothing there: not present, size -1, \"\"", !SmallFiles.present(t.resolve("none")) && SmallFiles.size(t.resolve("none")) == -1
                && SmallFiles.certificate(t.resolve("none")).isEmpty());
    }

    static String source(String path) throws IOException {
        return Files.readString(Path.of("src/main/java/org/daemoxcp/web/" + path));
    }

    static void sources() throws IOException {
        System.out.println("\n== 4b. The readers of the sites' certificates use it ==");
        String diag = source("system/SslDiagnostics.java"), checker = source("system/SiteChecker.java"),
                edit = source("handlers/vhost/EditVhostPage.java"), parent = source("system/SiteOps.java"),
                parentPage = source("handlers/vhost/VhostParentCertificates.java"),
                create = source("system/SiteMaking.java");
        check("the SSL diagnostics: no Files.readString, Files.exists or Files.size on the certificate, the key or the CA",
                !diag.matches("(?s).*(?<![A-Za-z])Files\\.(readString|exists|size)\\((certPath|keyPath|caPath|Paths\\.get\\(caPath\\))[,)].*")
                        && diag.contains("SmallFiles.certificate(certPath)") && diag.contains("SmallFiles.certificate(keyPath)")
                        && diag.contains("SmallFiles.certificate(caPath)"));
        check("  openssl only on what is a regular file there", diag.contains("if (org.daemoxcp.web.util.SmallFiles.regular(certPath) && org.daemoxcp.web.util.SmallFiles.regular(keyPath)) {")
                && diag.contains("if (!org.daemoxcp.web.util.SmallFiles.regular(Paths.get(caPath)) || !org.daemoxcp.web.util.SmallFiles.regular(Paths.get(certPath))) {"));
        check("the vhost checker, the edit page, the parent's certificates: the same",
                !checker.replace("named.panels() ? org.daemoxcp.web.util.SmallFiles.present(certPath) : Files.exists(certPath)", "")   // one named by hand in the site's file: only whether it is there
                        .replace("named.panels() ? org.daemoxcp.web.util.SmallFiles.present(keyPath) : Files.exists(keyPath)", "").matches("(?s).*(?<![A-Za-z])Files\\.(readString|exists)\\((certPath|keyPath|caPath)[,)].*") && checker.contains("SmallFiles.certificate(caPath)")
                        && !edit.contains("Files.readAllBytes(certFile") && !edit.contains("Files.readAllBytes(keyFile") && !edit.contains("Files.readAllBytes(caFile")
                        && !parent.contains("Files.readString(crt") && !parent.contains("Files.readString(ca") && parent.contains("SmallFiles.read(crt, ")
                        && parent.contains("SmallFiles.certificate(ca)") && parent.contains("SmallFiles.regular(key)"));
        check("  the parent's certificates read by root, the page (in the work part) reads no file (SITES-OUT-OF-ROOT.md stage 6c)",
                !parentPage.contains("Files.") && !parentPage.contains("sslFolder") && parentPage.contains("WorkOps.call(\"site_parent\""));
        check("a new subdomain's key, copied from its parent's: SmallFiles.read, not Files.readString",
                create.contains("org.daemoxcp.web.util.SmallFiles.read(parentKey, org.daemoxcp.web.util.SmallFiles.CERTIFICATE)")
                        && !create.contains("Files.readString(parentKey"));
        String cm = source("system/CronManagement.java");
        int r = cm.indexOf("private static final Path TABS");
        check("the server's crontabs: not through a link, with the ceiling",
                r > 0 && cm.indexOf("Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)", r) > r
                        && cm.indexOf("JailFiles.readBytes(TABS, f, READ_CEILING)", r) > r);
        String pj = source("system/PhpJails.java");
        check("the jails made without setuid: the parent and each version's dataset",
                pj.contains("\"/sbin/zfs\", \"create\", \"-o\", \"mountpoint=\" + jailsRoot, \"-o\", \"setuid=off\",")
                        && pj.contains("\"/sbin/zfs\", \"create\", \"-o\", \"setuid=off\", ds)") && !pj.contains("\"/sbin/zfs\", \"create\", ds)"));
        int boot = pj.indexOf("public static void ensureAtBoot()");
        check("  and the ones made before, at every start", boot > 0 && pj.indexOf("noSetuid();", boot) > boot
                && pj.indexOf("noSetuid();", boot) < pj.indexOf("}", pj.indexOf("noSetuid();", boot)) + 400);
    }

    static Shell.Result sh(Duration d, String... cmd) {
        return Shell.run(d, cmd);
    }

    static void noSetuid() throws Exception {
        System.out.println("\n== 5. The jails' datasets without setuid, on the VM (F62) ==");
        String pool = PhpJails.pool();
        List<String> versions = PhpJails.present();
        check("a pool (" + pool + ") and jails (" + versions + ")", pool != null && !versions.isEmpty());
        if (pool == null || versions.isEmpty()) return;
        String v = versions.get(0);
        List<String> sets = new ArrayList<>(List.of(pool + "/" + PhpJails.PARENT));
        for (String x : versions) sets.add(PhpJails.dataset(pool, x));
        // As the panel made them until now.
        for (String ds : sets) sh(Duration.ofSeconds(30), "/sbin/zfs", "set", "setuid=on", ds);
        Path tmp = PhpJails.path(v).resolve("tmp");
        Path bin = Files.createTempFile(tmp, "f62.", "");
        try {
            Files.write(bin, Files.readAllBytes(Path.of("/usr/bin/id")));
            sh(Duration.ofSeconds(10), "/usr/sbin/chown", "root:wheel", bin.toString());
            sh(Duration.ofSeconds(10), "/bin/chmod", "4755", bin.toString());
            Shell.Result before = sh(Duration.ofSeconds(10), "/usr/sbin/chroot", "-u", "nobody", "-g", "nobody", "-G", "nobody", "/", bin.toString());
            check("before (setuid on): a setuid copy of id in PHP " + v + "'s /tmp, run by nobody from the host's path: " + before.outputTrim(),
                    before.outputTrim().contains("euid=0(root)"));
            List<String> changed = PhpJails.noSetuid();
            check("noSetuid: the parent and every version's dataset turned off: " + changed, changed.containsAll(sets) && changed.size() == sets.size());
            boolean allOff = true;
            for (String ds : sets) allOff &= sh(Duration.ofSeconds(15), "/sbin/zfs", "get", "-H", "-o", "value", "setuid", ds).outputTrim().equals("off");
            check("  zfs says off for each", allOff);
            String mounted = sh(Duration.ofSeconds(15), "/sbin/mount", "-p").output();
            check("  mounted nosuid now, without a remount by hand", mounted.lines().anyMatch(l -> l.startsWith(PhpJails.dataset(pool, v) + " ")
                    && l.contains("nosuid")));
            Shell.Result after = sh(Duration.ofSeconds(10), "/usr/sbin/chroot", "-u", "nobody", "-g", "nobody", "-G", "nobody", "/", bin.toString());
            check("after: the same file run by nobody stays nobody: " + after.outputTrim(),
                    after.outputTrim().startsWith("uid=65534(nobody)") && !after.outputTrim().contains("euid=0"));
            check("the next start: nothing to change", PhpJails.noSetuid().isEmpty());
        } finally {
            Files.deleteIfExists(bin);
        }
        String jail = "daemoxcp_php" + v.replace(".", "");
        if (PhpJails.running(v)) {
            Shell.Result restart = sh(Duration.ofMinutes(2), "/usr/sbin/jexec", jail, "/usr/sbin/service", "php_fpm", "restart");
            Shell.Result status = sh(Duration.ofSeconds(30), "/usr/sbin/jexec", jail, "/usr/sbin/service", "php_fpm", "status");
            check("PHP-FPM in PHP " + v + "'s jail restarts and runs with setuid off: " + status.outputTrim(), restart.success() && status.success());
        }
    }
}
