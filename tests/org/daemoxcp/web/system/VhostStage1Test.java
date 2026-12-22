package org.daemoxcp.web.system;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * VHOST-OVERHAUL.md stage 1, the parts in the system package: the copies of a site's nginx file out of nginx's folder,
 * the last three (VhostHistory), and the copies of before moved at the start; a deleted site's history archived with it;
 * a creation that failed undone (SiteMaking.undoCreation: its nginx file archived, the folder it made removed, never
 * through a link, a folder of before kept); the sites' logs rotated by newsyslog (SiteLogs). Everything in a folder of
 * its own: nginx is a fake, newsyslog's file is the test's. Run as root on the VM (owners and rights).
 */
public class VhostStage1Test {

    /** The logs newsyslog -n would trim: "will trim at" a later time today, or "time is up" now (within @T00's hour). */
    static int trimmed(String out) {
        return out.split("will trim at", -1).length - 1 + out.split("--> time is up", -1).length - 1;
    }

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Path write(Path p, String text) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
        return p;
    }

    static List<String> names(Path dir) throws Exception {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) { return s.map(x -> x.getFileName().toString()).sorted().toList(); }
    }

    static final class FakeNginx implements VirtualHost.Nginx {
        boolean ok = true;
        int probes = 0;
        @Override public VirtualHost.Outcome probe() { probes++; return new VirtualHost.Outcome(ok, ok ? "" : "nginx: [emerg] broken"); }
        @Override public VirtualHost.Outcome reload() { return new VirtualHost.Outcome(true, ""); }
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("vhost-stage1");
        Path keepV = VirtualHost.vhosts, keepA = VirtualHost.archive, keepS = VirtualHost.sites, keepLogs = SiteLogs.conf,
                keepSiteConfs = SiteLogs.siteConfs, keepCron = SiteLogs.cronFile;
        Path keepPasswd = SiteUser.passwd, keepSites = SiteUser.sites;
        VirtualHost.Nginx keepN = VirtualHost.nginx;
        try {
            Path vhosts = Files.createDirectories(base.resolve("configurations_files/vhosts"));
            VirtualHost.vhosts = vhosts;
            VirtualHost.archive = base.resolve("configurations_files/vhosts_deleted");
            VirtualHost.sites = base;
            SiteUser.sites = base;
            FakeNginx nginx = new FakeNginx();
            VirtualHost.nginx = nginx;
            CloudflareDns.localAddresses = java.util.Set::of;

            System.out.println("== 1. The copies before a change ==");
            Path conf = write(vhosts.resolve("a.example.org.conf"), "server { server_name a.example.org; }\n");
            Path first = VhostHistory.keep("a.example.org", conf);
            check("a copy, next to nginx's folder and not in it: " + first, first != null && first.startsWith(base.resolve("configurations_files/vhost-history/a.example.org"))
                    && Files.readString(first).equals("server { server_name a.example.org; }\n") && names(vhosts).equals(List.of("a.example.org.conf")));
            for (int i = 0; i < 5; i++) {
                Files.writeString(conf, "server { server_name a.example.org; } # " + i + "\n");
                VhostHistory.keep("a.example.org", conf);
            }
            Path hist = base.resolve("configurations_files/vhost-history/a.example.org");
            List<String> kept = names(hist);
            check("the last three kept, the newest last: " + kept, kept.size() == 3 && Files.readString(hist.resolve(kept.get(2))).endsWith("# 4\n"));
            check("  the history root's alone (rwx------)", PosixFilePermissions.toString(Files.getPosixFilePermissions(hist)).equals("rwx------")
                    && PosixFilePermissions.toString(Files.getPosixFilePermissions(hist.getParent())).equals("rwx------"));
            check("  no file, no copy", VhostHistory.keep("a.example.org", vhosts.resolve("none.example.org.conf")) == null);
            Path outside = Files.createDirectories(base.resolve("outside"));
            Files.createSymbolicLink(base.resolve("configurations_files/vhost-history/b.example.org"), outside);
            Path b = write(vhosts.resolve("b.example.org.conf"), "server {}\n");
            boolean refused;
            try { VhostHistory.keep("b.example.org", b); refused = false; } catch (java.io.IOException e) { refused = true; }
            check("a link where a site's history is: refused, nothing written through it", refused && names(outside).isEmpty());
            Files.delete(base.resolve("configurations_files/vhost-history/b.example.org"));

            System.out.println("\n== 2. The copies of before, at the start ==");
            for (long ms : new long[]{1796000000001L, 1796000000002L, 1796000000003L, 1796000000004L, 1796000000005L})
                write(vhosts.resolve("c.example.org.conf.backup." + ms), "copy " + ms + "\n");
            write(vhosts.resolve("d.example.org.conf.backup.1796000000009"), "d\n");
            write(vhosts.resolve("notes.txt"), "the owner's\n");
            List<String> moved = VhostHistory.ensureAtBoot(vhosts);
            check("moved out of nginx's folder, by site: " + moved, moved.equals(List.of("c.example.org: 5", "d.example.org: 1"))
                    && names(vhosts).equals(List.of("a.example.org.conf", "b.example.org.conf", "notes.txt")));
            List<String> c = names(base.resolve("configurations_files/vhost-history/c.example.org"));
            check("  the last three of c kept: " + c, c.equals(List.of("c.example.org.conf.1796000000003", "c.example.org.conf.1796000000004", "c.example.org.conf.1796000000005")));
            check("the second start: nothing", VhostHistory.ensureAtBoot(vhosts).isEmpty());

            System.out.println("\n== 3. A deleted site's history goes with it ==");
            VirtualHost.Reply r = VirtualHost.delete("a.example.org", false);
            Path arch;
            try (Stream<Path> s = Files.list(VirtualHost.archive)) { arch = s.filter(x -> x.getFileName().toString().startsWith("a.example.org")).findFirst().orElse(null); }
            check("deleted (" + r.status() + "): its file and its history in the archive, none left beside nginx's folder", r.body().optBoolean("success")
                    && arch != null && Files.isRegularFile(arch.resolve("a.example.org.conf")) && names(arch.resolve("history")).size() == 3
                    && !Files.exists(hist, LinkOption.NOFOLLOW_LINKS));

            System.out.println("\n== 4. A creation that failed, undone ==");
            Path site = base.resolve("new.example.org");
            write(site.resolve("ssl/new.example.org.key"), "KEY\n");
            write(site.resolve("public_html/index.html"), "x\n");
            Files.writeString(base.resolve("outside/secret"), "root's\n");
            Files.createSymbolicLink(site.resolve("public_html/link"), base.resolve("outside/secret"));
            write(vhosts.resolve("new.example.org.conf"), "server { broken }\n");
            String undone = org.daemoxcp.web.system.SiteMaking.undoCreation("new.example.org", site, false);
            check("a folder this creation made: its nginx file archived, the folder removed (" + undone + ")", !Files.exists(vhosts.resolve("new.example.org.conf"))
                    && !Files.exists(site, LinkOption.NOFOLLOW_LINKS) && undone.contains("archived") && undone.contains("removed"));
            check("  a link inside removed, never what it points to", Files.readString(base.resolve("outside/secret")).equals("root's\n"));
            // nginx's test refusing the deletion (the review of 05/12/2026): until then the folder went all the same, with the
            // certificate and key the file still in nginx's folder names, and nginx would not start any more.
            Path stuck = base.resolve("stuck.example.org");
            write(stuck.resolve("ssl/stuck.example.org.key"), "KEY\n");
            write(vhosts.resolve("stuck.example.org.conf"), "server { }\n");
            nginx.ok = false;
            String stuckUndone = org.daemoxcp.web.system.SiteMaking.undoCreation("stuck.example.org", stuck, false);
            nginx.ok = true;
            check("nginx's test not letting its file go: the file stays, and the folder with the key it names (" + stuckUndone + ")",
                    Files.isRegularFile(vhosts.resolve("stuck.example.org.conf")) && Files.isRegularFile(stuck.resolve("ssl/stuck.example.org.key"))
                            && stuckUndone.contains("NOT archived") && stuckUndone.contains("folder kept"));
            Path old = base.resolve("old.example.org");
            write(old.resolve("public_html/index.php"), "the files of a site deleted before\n");
            write(vhosts.resolve("old.example.org.conf"), "server { broken }\n");
            undone = org.daemoxcp.web.system.SiteMaking.undoCreation("old.example.org", old, true);
            check("a folder of before (a site deleted, its files kept): its nginx file archived, the folder kept (" + undone + ")",
                    !Files.exists(vhosts.resolve("old.example.org.conf")) && Files.isRegularFile(old.resolve("public_html/index.php")));
            check("  the script stopped before its file: nothing to archive, the folder made removed",
                    org.daemoxcp.web.system.SiteMaking.undoCreation("none.example.org", base.resolve("none.example.org"), false).contains("removed")
                            || !Files.exists(base.resolve("none.example.org")));

            System.out.println("\n== 5. The sites' logs rotated ==");
            String t = SiteLogs.text(base, List.of(new SiteLogs.Site("e.example.org", "e_example_org")));
            check("nginx's logs www:<site's user> 640 (as nginx leaves them when it reopens them), fourteen, every night, bzip2, USR1 to nginx's master",
                    t.contains(base.resolve("e.example.org/logs/e.example.org.access.log") + "\twww:e_example_org\t640\t14\t*\t@T00\tJ\t/var/run/nginx.pid\t30\n")
                            && t.contains(base.resolve("e.example.org/logs/e.example.org.error.log") + "\twww:e_example_org\t640\t14\t*\t@T00\tJ\t/var/run/nginx.pid\t30\n"));
            // SITE-JAIL-BOUNDARY.md stage 2 (F16, F46): root's newsyslog keeps only nginx's, in logs/ that no jail sees.
            check("  root's file: nothing of the site's own logs, nothing in site_logs/", !t.contains("php_errors.log") && !t.contains("cron.log")
                    && !t.contains(SiteUser.SITE_LOGS));
            String own = SiteLogs.siteText(base, new SiteLogs.Site("e.example.org", "e_example_org"));
            check("the site's own file: PHP's and cron's in site_logs/, no owner (newsyslog runs as the site's user), 640, fourteen, bzip2, no signal",
                    own.contains(base.resolve("e.example.org/site_logs/php_errors.log") + "\t\t640\t14\t*\t@T00\tJN\n")
                            && own.contains(base.resolve("e.example.org/site_logs/cron.log") + "\t\t640\t14\t*\t@T00\tJN\n")
                            && own.lines().filter(l -> !l.startsWith("#")).count() == 2);
            SiteLogs.siteConfs = base.resolve("daemoxcp-site-logs");
            SiteLogs.cronFile = base.resolve("cron.d/daemoxcp-site-logs");
            String cron = SiteLogs.cronText(List.of(new SiteLogs.Site("e.example.org", "e_example_org")));
            check("cron's file: every hour, as the site's user, newsyslog -r on its own file",
                    cron.contains("0\t*\t*\t*\t*\te_example_org\t/usr/sbin/newsyslog -r -f " + SiteLogs.siteConfs.resolve("e.example.org.conf") + "\n")
                            && cron.contains("SHELL=/bin/sh\n") && !cron.contains("\troot\t"));
            SiteLogs.conf = base.resolve("newsyslog.conf.d/daemoxcp-sites.conf");
            SiteUser.passwd = write(base.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n"
                    + "b_example_org:*:1002:1002:" + SiteUser.COMMENT + "b.example.org:" + base.resolve("b.example.org") + ":/usr/sbin/nologin\n");
            write(SiteLogs.siteConfs.resolve("gone.example.org.conf"), "a site deleted\n");
            // As the panel's umask (077) would make it: the sites' users must still read it.
            Files.setPosixFilePermissions(SiteLogs.siteConfs, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            write(SiteLogs.siteConfs.resolve("README"), "not the panel's\n");
            check("written for the sites with their own user (b), not the one without (" + names(vhosts) + ")", SiteLogs.ensure()
                    && Files.readString(SiteLogs.conf).contains("/b.example.org/logs/") && !Files.readString(SiteLogs.conf).contains("/old.example.org/")
                    && Files.readString(SiteLogs.siteConfs.resolve("b.example.org.conf")).contains("/b.example.org/site_logs/php_errors.log")
                    && Files.readString(SiteLogs.cronFile).contains("\tb_example_org\t/usr/sbin/newsyslog -r -f " + SiteLogs.siteConfs.resolve("b.example.org.conf")));
            check("  a site's file read by its user: the folder rwxr-xr-x, the files rw-r--r--",
                    java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(SiteLogs.siteConfs)).equals("rwxr-xr-x")
                            && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(SiteLogs.siteConfs.resolve("b.example.org.conf"))).equals("rw-r--r--")
                            && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(SiteLogs.cronFile)).equals("rw-r--r--"));
            check("  a deleted site's file removed, a file that is not the panel's left alone",
                    !Files.exists(SiteLogs.siteConfs.resolve("gone.example.org.conf")) && Files.exists(SiteLogs.siteConfs.resolve("README")));
            check("  the second time: nothing", !SiteLogs.ensure());
            Files.delete(SiteLogs.conf);
            Files.writeString(base.resolve("outside/newsyslog"), "someone's\n");
            Files.createSymbolicLink(SiteLogs.conf, base.resolve("outside/newsyslog"));
            check("  a link in its place: replaced by the panel's file, what it pointed to untouched", SiteLogs.ensure() && !Files.isSymbolicLink(SiteLogs.conf)
                    && Files.readString(base.resolve("outside/newsyslog")).equals("someone's\n"));
            Files.delete(SiteLogs.cronFile);
            Files.createSymbolicLink(SiteLogs.cronFile, base.resolve("outside/newsyslog"));
            check("  a link in cron's file's place: replaced, what it pointed to untouched", SiteLogs.ensure() && !Files.isSymbolicLink(SiteLogs.cronFile)
                    && Files.readString(base.resolve("outside/newsyslog")).equals("someone's\n"));
            if ("root".equals(System.getProperty("user.name"))) {
                // With a user this machine has (www): an unknown one makes newsyslog say "error in config file" and skip
                // that line (measured: the others are still rotated). The panel's users come from /etc/passwd.
                Path real = write(base.resolve("newsyslog.conf.d/real.conf"), SiteLogs.text(base, List.of(new SiteLogs.Site("f.example.org", "www"))));
                for (String f : List.of("f.example.org.access.log", "f.example.org.error.log")) write(base.resolve("f.example.org/logs/" + f), "");
                Process p = new ProcessBuilder("/usr/sbin/newsyslog", "-v", "-n", "-f", real.toString()).redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes());
                int rc = p.waitFor();
                // Each log either "will trim at" (later today) or "time is up" (between midnight and one, @T00's hour): until
                // 06/12/2026 only the first was counted, and the check failed every night in that hour.
                check("  FreeBSD's newsyslog reads root's file, nginx's two logs to be trimmed tonight: " + out.trim().replace('\n', '|'),
                        rc == 0 && !out.contains("error in config") && trimmed(out) == 2);
                Path mine = write(base.resolve("site-real.conf"), SiteLogs.siteText(base, new SiteLogs.Site("f.example.org", "www")));
                for (String f : SiteUser.SITE_LOG_NAMES) write(base.resolve("f.example.org/site_logs/" + f), "");
                p = new ProcessBuilder("/usr/sbin/newsyslog", "-r", "-v", "-n", "-f", mine.toString()).redirectErrorStream(true).start();
                out = new String(p.getInputStream().readAllBytes());
                rc = p.waitFor();
                check("  and the site's own, its two logs: " + out.trim().replace('\n', '|'),
                        rc == 0 && !out.contains("error in config") && trimmed(out) == 2);
            }

            System.out.println("\n== 6. The order keys no site needs, removed at start (SiteAcme.cleanStale) ==");
            Path keepKeys = SiteAcme.keys, keepRequests = SiteAcme.requests;
            try {
                SiteAcme.keys = Files.createDirectories(base.resolve("acme-keys"));
                SiteAcme.requests = Files.createDirectories(base.resolve("acme-requests"));
                write(vhosts.resolve("kept.example.org.conf"), "server { server_name kept.example.org; }\n");
                Path keptKey = write(SiteAcme.keys.resolve("kept.example.org.key"), "KEY"), keptCsr = write(SiteAcme.requests.resolve("kept.example.org.csr"), "CSR");
                Path goneKey = write(SiteAcme.keys.resolve("gone.example.org.key"), "KEY"), goneCsr = write(SiteAcme.requests.resolve("gone.example.org.csr"), "CSR");
                Path otherName = write(SiteAcme.keys.resolve("kept.example.org.pem"), "x"), dotted = write(SiteAcme.keys.resolve(".key"), "x");
                Path target = write(base.resolve("outside/acme-target"), "someone's");
                Path link = Files.createSymbolicLink(SiteAcme.keys.resolve("kept2.example.org.key"), target);
                write(vhosts.resolve("kept2.example.org.conf"), "server { server_name kept2.example.org; }\n");
                Path folder = Files.createDirectories(SiteAcme.requests.resolve("kept.example.org.csr.d"));
                write(folder.resolve("inside"), "x");
                List<String> removed = SiteAcme.cleanStale();
                check("a site's key and request kept; of a name that is no site, of another name, a link (its target untouched), a folder: removed ("
                                + removed + ")", Files.exists(keptKey) && Files.exists(keptCsr) && !Files.exists(goneKey) && !Files.exists(goneCsr)
                                && !Files.exists(otherName) && !Files.exists(dotted) && !Files.exists(link, LinkOption.NOFOLLOW_LINKS)
                                && Files.readString(target).equals("someone's") && !Files.exists(folder) && removed.size() == 6);
                check("  the second time: nothing", SiteAcme.cleanStale().isEmpty() && Files.exists(keptKey) && Files.exists(keptCsr));
                Files.delete(vhosts.resolve("kept.example.org.conf"));
                Files.delete(vhosts.resolve("kept2.example.org.conf"));
                // The keys' folder gone, whatever a fault left in it (a fault that keeps a file must fail the check above, not
                // stop the test here); a link in it removed, never followed.
                Files.deleteIfExists(keptKey);
                try (Stream<Path> s = Files.walk(SiteAcme.keys)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
                check("  no keys' folder: nothing done, the requests of no site still removed", SiteAcme.cleanStale().equals(List.of("acme-requests/kept.example.org.csr"))
                        && !Files.exists(keptCsr));
                String boot = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteAcme.java"));
                int at = boot.indexOf("public static synchronized void ensureAtBoot() {");
                check("  done at every start, before the renewals are scheduled", at > 0 && boot.indexOf("cleanStale();", at) > at
                        && boot.indexOf("cleanStale();", at) < boot.indexOf("renewals = Executors.newSingleThreadScheduledExecutor(", at));
            } finally {
                SiteAcme.keys = keepKeys;
                SiteAcme.requests = keepRequests;
            }
        } finally {
            VirtualHost.vhosts = keepV; VirtualHost.archive = keepA; VirtualHost.sites = keepS; VirtualHost.nginx = keepN; SiteLogs.conf = keepLogs;
            SiteLogs.siteConfs = keepSiteConfs; SiteLogs.cronFile = keepCron;
            SiteUser.passwd = keepPasswd; SiteUser.sites = keepSites;
            try (Stream<Path> s = Files.walk(base)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
        }
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
