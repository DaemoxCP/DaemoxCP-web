package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * The boundary between a PHP jail and the host (SITE-JAIL-BOUNDARY.md), stage 2: the jail sees only what the site's PHP
 * needs. Security review of 01/12/2026, F13, F16, F20, F21, F31, F46, F55, F64.
 *
 * <ol>
 *   <li>SafeTree.guard: links, FIFOs and sockets removed where only root writes (the site's folder, by its folders'
 *       names; its logs/ but the two log links; its ssl/), files and folders left, nothing followed (F16, F46, F68).</li>
 *   <li>SafeTree.link: the two log links made, a file of before kept aside, a wrong link or a FIFO replaced.</li>
 *   <li>PhpJails.mountPoint by descriptors: every folder on the way pinned (sunlnk) and checked once pinned; a link
 *       refused and not pinned; something mounted on the way refused; the mount point already mounted with this very
 *       folder left as it is, the host's folder never flagged (F13, F31, F64).</li>
 *   <li>With -De2e.vm=yes, in PHP's real jail: its root can neither rename, remove, unflag nor replace a pinned folder;
 *       a setuid program in a folder mounted without nosuid gives root inside the jail, mounted as the panel mounts it
 *       (nosuid) it does not; newsyslog run as a site's user rotates its own logs, and a link planted there reaches
 *       nothing of root's.</li>
 *   <li>In the sources: the file manager's user decided by the account alone (F20, F21, F55), the three mounts nosuid,
 *       root's newsyslog without the sites' own logs, the start's move, the jails without allow.chflags.</li>
 * </ol>
 * Run as root on the VM; created by Pietro Giuseppe D'Amico.
 */
public class SiteJailMountsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Shell.Result sh(Duration t, String... cmd) {
        return Shell.run(t, cmd);
    }

    static String flags(Path p) {
        // FreeBSD's ls -ldo: the flags column ("-" when none), the entry itself.
        return sh(Duration.ofSeconds(10), "/bin/ls", "-ldo", p.toString()).outputTrim();
    }

    static boolean pinned(Path p) {
        return flags(p).contains("sunlnk");
    }

    static void unpin(Path p) {
        if (p != null && Files.exists(p, LinkOption.NOFOLLOW_LINKS)) sh(Duration.ofSeconds(60), "/bin/chflags", "-R", "nosunlnk", p.toString());
    }

    static void remove(Path p) throws IOException {
        if (p == null || !Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        unpin(p);
        sh(Duration.ofSeconds(60), "/bin/rm", "-rf", p.toString());
    }

    static String sha(Path f) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f)));
    }

    static String perms(Path p) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        if (!"root".equals(System.getProperty("user.name"))) {
            System.out.println("needs root (on the VM): FIFOs, owners, chflags, nullfs");
            System.exit(1);
        }
        // Under /var/tmp, on the system's ZFS (sunlnk needs a file system that keeps it), root's alone above it.
        Path base = Path.of(sh(Duration.ofSeconds(10), "/usr/bin/mktemp", "-d", "/var/tmp/sjm.XXXXXX").outputTrim());
        try {
            guard(base);
            link(base);
            mountPoint(base);
            if ("yes".equals(System.getProperty("e2e.vm"))) {
                inTheJail();
                newsyslogAsTheSite(base);
            } else {
                System.out.println("\n(-De2e.vm=yes runs the parts in PHP's real jail, on the VM only)");
            }
            sources();
        } finally {
            remove(base);
        }
        System.out.println("\n" + (failed == 0 ? "ALL OK" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    // ===================== 1 =====================

    static void guard(Path base) throws Exception {
        System.out.println("== 1. What a jail's root could leave where only root writes: the guard ==");
        Path vault = Files.createDirectory(base.resolve("vault"));
        Path secret = Files.writeString(vault.resolve("secret"), "root's\n");
        String secretSha = sha(secret);
        Path sites = Files.createDirectory(base.resolve("sites"));
        Path site = Files.createDirectory(sites.resolve("shop.example.net"));
        Files.createDirectory(site.resolve("public_html"));
        Files.createSymbolicLink(site.resolve("errors"), vault);            // a folder's name: the jail's
        Files.createSymbolicLink(site.resolve("backups"), vault);           // another name: the administrator's
        sh(Duration.ofSeconds(10), "/usr/bin/mkfifo", site.resolve("tmp").toString());
        Path logs = Files.createDirectory(site.resolve("logs"));
        Files.createSymbolicLink(logs.resolve("shop.example.net.access.log"), secret);
        sh(Duration.ofSeconds(10), "/usr/bin/mkfifo", logs.resolve("shop.example.net.error.log").toString());
        Files.createSymbolicLink(logs.resolve("php_errors.log"), Path.of("../site_logs/php_errors.log"));
        Files.createSymbolicLink(logs.resolve("cron.log"), secret);
        Files.writeString(logs.resolve("shop.example.net.access.log.0"), "yesterday\n");
        Path ssl = Files.createDirectory(site.resolve("ssl"));
        Files.writeString(ssl.resolve("shop.example.net.key"), "key\n");
        Files.createSymbolicLink(ssl.resolve("shop.example.net.crt"), secret);
        sh(Duration.ofSeconds(10), "/usr/bin/mkfifo", ssl.resolve("chain.pem").toString());

        SafeTree.Result top = SafeTree.guard(sites, List.of("shop.example.net"), SiteUser.SITE_FOLDERS, Map.of());
        check("the site's folder: the link named errors and the FIFO named tmp removed (" + top.changes() + ")", top.ok()
                && !Files.exists(site.resolve("errors"), LinkOption.NOFOLLOW_LINKS) && !Files.exists(site.resolve("tmp"), LinkOption.NOFOLLOW_LINKS)
                && top.changed() == 2);
        check("  a link of another name (the administrator's) and public_html left", Files.isSymbolicLink(site.resolve("backups"))
                && Files.isDirectory(site.resolve("public_html"), LinkOption.NOFOLLOW_LINKS));
        SafeTree.Result l = SafeTree.guard(sites, List.of("shop.example.net", "logs"), null, SiteUser.LOG_LINKS);
        check("logs/: nginx's log as a link and as a FIFO removed, cron.log pointing elsewhere removed (" + l.changes() + ")", l.ok()
                && !Files.exists(logs.resolve("shop.example.net.access.log"), LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(logs.resolve("shop.example.net.error.log"), LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(logs.resolve("cron.log"), LinkOption.NOFOLLOW_LINKS));
        check("  php_errors.log, the panel's own link, kept; an archive (a file) kept",
                Files.readSymbolicLink(logs.resolve("php_errors.log")).toString().equals("../site_logs/php_errors.log")
                        && Files.readString(logs.resolve("shop.example.net.access.log.0")).equals("yesterday\n"));
        SafeTree.Result s = SafeTree.guard(sites, List.of("shop.example.net", "ssl"), null, Map.of());
        check("ssl/: the link and the FIFO removed, the key kept (" + s.changes() + ")", s.ok()
                && !Files.exists(ssl.resolve("shop.example.net.crt"), LinkOption.NOFOLLOW_LINKS) && !Files.exists(ssl.resolve("chain.pem"), LinkOption.NOFOLLOW_LINKS)
                && Files.readString(ssl.resolve("shop.example.net.key")).equals("key\n"));
        check("  nothing followed: root's file the same", sha(secret).equals(secretSha) && Files.isRegularFile(secret, LinkOption.NOFOLLOW_LINKS));
        check("  the second time: nothing", SafeTree.guard(sites, List.of("shop.example.net", "logs"), null, SiteUser.LOG_LINKS).changed() == 0
                && SafeTree.guard(sites, List.of("shop.example.net"), SiteUser.SITE_FOLDERS, Map.of()).changed() == 0);
        Files.delete(site.resolve("backups"));
        Path swapped = sites.resolve("swapped.example.net");
        Files.createSymbolicLink(swapped, vault);
        SafeTree.Result through = SafeTree.guard(sites, List.of("swapped.example.net", "logs"), null, Map.of());
        check("a site's folder that is a link: nothing done through it (" + through.errorText() + ")", !through.ok() && sha(secret).equals(secretSha)
                && Files.exists(secret));
        Files.delete(swapped);
    }

    // ===================== 2 =====================

    static void link(Path base) throws Exception {
        System.out.println("\n== 2. The two log links ==");
        Path sites = base.resolve("sites");
        Path logs = sites.resolve("shop.example.net/logs");
        Path secret = base.resolve("vault/secret");
        String secretSha = sha(secret);
        Files.deleteIfExists(logs.resolve("php_errors.log"));
        Files.writeString(logs.resolve("php_errors.log"), "errors of before\n");
        SafeTree.Result r = SafeTree.link(sites, List.of("shop.example.net", "logs", "php_errors.log"), "../site_logs/php_errors.log", ".before-site-logs");
        check("a file of before where the link goes: kept aside, the link made (" + r.changes() + ")", r.ok()
                && Files.readSymbolicLink(logs.resolve("php_errors.log")).toString().equals("../site_logs/php_errors.log")
                && Files.readString(logs.resolve("php_errors.log.before-site-logs")).equals("errors of before\n"));
        check("  the same again: nothing", SafeTree.link(sites, List.of("shop.example.net", "logs", "php_errors.log"), "../site_logs/php_errors.log", ".before-site-logs").changed() == 0);
        r = SafeTree.link(sites, List.of("shop.example.net", "logs", "cron.log"), "../site_logs/cron.log", ".before-site-logs");
        check("nothing there: the link made", r.ok() && Files.readSymbolicLink(logs.resolve("cron.log")).toString().equals("../site_logs/cron.log"));
        Files.delete(logs.resolve("cron.log"));
        Files.createSymbolicLink(logs.resolve("cron.log"), secret);
        r = SafeTree.link(sites, List.of("shop.example.net", "logs", "cron.log"), "../site_logs/cron.log", ".before-site-logs");
        check("a link pointing elsewhere: replaced, what it pointed to untouched", r.ok()
                && Files.readSymbolicLink(logs.resolve("cron.log")).toString().equals("../site_logs/cron.log") && sha(secret).equals(secretSha));
        Files.delete(logs.resolve("cron.log"));
        sh(Duration.ofSeconds(10), "/usr/bin/mkfifo", logs.resolve("cron.log").toString());
        r = SafeTree.link(sites, List.of("shop.example.net", "logs", "cron.log"), "../site_logs/cron.log", ".before-site-logs");
        check("a FIFO: removed, the link made", r.ok() && Files.isSymbolicLink(logs.resolve("cron.log")));
        Files.delete(logs.resolve("cron.log"));
        Files.createDirectory(logs.resolve("cron.log"));
        r = SafeTree.link(sites, List.of("shop.example.net", "logs", "cron.log"), "../site_logs/cron.log", ".before-site-logs");
        check("a folder: refused, left as it is (" + r.errorText() + ")", !r.ok() && Files.isDirectory(logs.resolve("cron.log"), LinkOption.NOFOLLOW_LINKS));
        Files.delete(logs.resolve("cron.log"));
        Files.writeString(logs.resolve("cron.log"), "a\n");
        Files.writeString(logs.resolve("cron.log.before-site-logs"), "taken\n");
        r = SafeTree.link(sites, List.of("shop.example.net", "logs", "cron.log"), "../site_logs/cron.log", ".before-site-logs");
        check("a file whose aside name is taken: refused, both kept (" + r.errorText() + ")", !r.ok()
                && Files.readString(logs.resolve("cron.log")).equals("a\n") && Files.readString(logs.resolve("cron.log.before-site-logs")).equals("taken\n"));
    }

    // ===================== 3 =====================

    static void mountPoint(Path base) throws Exception {
        System.out.println("\n== 3. Mount points by descriptors, pinned ==");
        Path jail = Files.createDirectories(base.resolve("jail"));
        Path host = Files.createDirectories(base.resolve("host/home/panel/a.example.net/public_html"));
        Files.setPosixFilePermissions(base.resolve("host"), PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(base.resolve("host/home"), PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(base.resolve("host/home/panel"), PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(base.resolve("host/home/panel/a.example.net"), PosixFilePermissions.fromString("rwxr-x--x"));
        List<String> made = PhpJails.mountPoint(jail, host);
        Path at = jail.resolve(host.toString().substring(1));
        boolean allPinned = true;
        String notPinned = "";
        for (Path d = at; !d.equals(jail); d = d.getParent()) if (!pinned(d)) { allPinned = false; notPinned += " " + d; }
        check("every folder on the way made and pinned (" + made.size() + " made)" + notPinned, Files.isDirectory(at) && allPinned);
        check("  the folders on the way as the host's (" + perms(at.getParent()) + "), the mount point its own (" + perms(at) + ")",
                perms(at.getParent()).equals("rwxr-x--x") && perms(at.getParent().getParent()).equals("rwxr-xr-x") && perms(at).equals("rwx------"));
        check("  the host's folders never flagged", !pinned(host) && !pinned(host.getParent()));
        check("  the second time: nothing changed", PhpJails.mountPoint(jail, host).isEmpty());

        // A link where a folder of the way goes: refused, and not pinned (it is the jail's root's, which may remove it).
        Path otherHost = Files.createDirectories(base.resolve("host/var/run/mysql"));
        Path outside = Files.createDirectories(base.resolve("outside"));
        Files.createDirectories(jail.resolve(base.toString().substring(1)).resolve("host/var"));
        Path linkAt = jail.resolve(base.toString().substring(1)).resolve("host/var/run");
        Files.createSymbolicLink(linkAt, outside);
        String why;
        try {
            PhpJails.mountPoint(jail, otherHost);
            why = null;
        } catch (IOException e) {
            why = e.getMessage();
        }
        check("a link on the way: refused (" + why + "), nothing made where it points, the link not pinned", why != null && why.contains("link")
                && names(outside).isEmpty() && !pinned(linkAt));
        Files.delete(linkAt);

        // Something mounted on the way (a nullfs mount, as a host's root could have left): refused, never flagged.
        Path busy = Files.createDirectories(base.resolve("busy"));
        Path viaMount = jail.resolve(base.toString().substring(1)).resolve("host/var");
        Shell.Result m = sh(Duration.ofSeconds(30), "/sbin/mount", "-t", "nullfs", busy.toString(), viaMount.toString());
        try {
            try {
                PhpJails.mountPoint(jail, otherHost);
                why = null;
            } catch (IOException e) {
                why = e.getMessage();
            }
            check("something else mounted on the way: refused (" + why + "), the mounted folder not flagged", m.success() && why != null
                    && why.contains("mounted") && !pinned(busy) && names(busy).isEmpty());
        } finally {
            sh(Duration.ofSeconds(30), "/sbin/umount", viaMount.toString());
        }

        // The mount point mounted already with this very folder (the start, every time): left as it is.
        Shell.Result mm = sh(Duration.ofSeconds(30), "/sbin/mount", "-t", "nullfs", "-o", "nosuid", host.toString(), at.toString());
        try {
            List<String> again;
            try {
                again = PhpJails.mountPoint(jail, host);
            } catch (IOException e) {
                again = List.of("refused: " + e.getMessage());
            }
            check("its mount point already mounted with this folder: fine, nothing changed (" + again + ")", mm.success() && again.isEmpty());
            check("  the host's folder, seen through the mount, never flagged", !pinned(host) && !pinned(at));
            check("  mountedAt sees it, and not another folder there", PhpJails.mountedAt(host.toString(), at.toString())
                    && !PhpJails.mountedAt(base.resolve("busy").toString(), at.toString()));
        } finally {
            sh(Duration.ofSeconds(30), "/sbin/umount", at.toString());
        }
        Path other = Files.createDirectories(base.resolve("other"));
        sh(Duration.ofSeconds(30), "/sbin/mount", "-t", "nullfs", other.toString(), at.toString());
        try {
            try {
                PhpJails.mountPoint(jail, host);
                why = null;
            } catch (IOException e) {
                why = e.getMessage();
            }
            check("another folder mounted at its mount point: refused (" + why + ")", why != null && why.contains("mounted"));
        } finally {
            sh(Duration.ofSeconds(30), "/sbin/umount", at.toString());
        }
        // The same folder mounted there by another file system: unionfs shows it in mount -p as nullfs does.
        Shell.Result um = sh(Duration.ofSeconds(30), "/sbin/mount", "-t", "unionfs", host.toString(), at.toString());
        try {
            try {
                PhpJails.mountPoint(jail, host);
                why = null;
            } catch (IOException e) {
                why = e.getMessage();
            }
            check("the same folder mounted there by unionfs: not the panel's mount, refused (" + why + ")", um.success()
                    && !PhpJails.mountedAt(host.toString(), at.toString()) && why != null && why.contains("mounted"));
        } finally {
            sh(Duration.ofSeconds(30), "/sbin/umount", at.toString());
        }
    }

    static List<String> names(Path d) throws IOException {
        try (var s = Files.list(d)) { return s.map(p -> p.getFileName().toString()).sorted().toList(); }
    }

    // ===================== 4 =====================

    static void inTheJail() throws Exception {
        System.out.println("\n== 4. In PHP's real jail, on the VM ==");
        List<String> versions = PhpJails.present();
        String v = versions.stream().filter(PhpJails::running).findFirst().orElse(null);
        check("a running jail of the panel's (" + versions + ")", v != null);
        if (v == null) return;
        Path jail = PhpJails.path(v);
        String name = PhpJails.jailName(v);
        // Under /home, as the sites' folders are: a file system with setuid on (FreeBSD's /var/tmp has it off).
        Path hostDir = Path.of(sh(Duration.ofSeconds(10), "/usr/bin/mktemp", "-d", "/home/sjm-host.XXXXXX").outputTrim());
        // Crossed by the jail's users, as a site's folder is (root:www 751): mktemp leaves it 0700, and the jail's copy is the same.
        Files.setPosixFilePermissions(hostDir, PosixFilePermissions.fromString("rwx--x--x"));
        Path pub = Files.createDirectory(hostDir.resolve("public_html"));
        Path inJail = jail.resolve(pub.toString().substring(1));
        String jailTop = hostDir.toString();
        try {
            PhpJails.mountPoint(jail, pub);
            check("the mount point made in the jail, pinned: " + flags(inJail), pinned(inJail) && pinned(inJail.getParent()));
            String inside = hostDir + "/public_html";
            Shell.Result mv = sh(Duration.ofSeconds(10), "/usr/sbin/jexec", name, "/bin/mv", inside, hostDir + "/moved");
            Shell.Result mvUp = sh(Duration.ofSeconds(10), "/usr/sbin/jexec", name, "/bin/mv", jailTop, jailTop + ".moved");
            Shell.Result rm = sh(Duration.ofSeconds(10), "/usr/sbin/jexec", name, "/bin/rmdir", inside);
            Shell.Result unflag = sh(Duration.ofSeconds(10), "/usr/sbin/jexec", name, "/bin/chflags", "nosunlnk", inside);
            check("the jail's root cannot rename it (" + mv.outputTrim() + "), nor a folder above it (" + mvUp.outputTrim() + ")", !mv.success() && !mvUp.success());
            // A link in its place needs the folder gone first: rename(2) never puts anything else over a folder.
            check("  nor remove it, to put a link in its place (" + rm.outputTrim() + "), nor clear the flag (" + unflag.outputTrim() + ")",
                    !rm.success() && !unflag.success());
            check("  still the folder, pinned, after all of it", Files.isDirectory(inJail, LinkOption.NOFOLLOW_LINKS) && pinned(inJail));

            // A setuid program in the site's folder: with nosuid (as the panel mounts it), no root for its PHP.
            Path id = pub.resolve("id");
            Files.write(id, Files.readAllBytes(Path.of("/usr/bin/id")));
            sh(Duration.ofSeconds(10), "/usr/sbin/chown", "root:wheel", id.toString());
            sh(Duration.ofSeconds(10), "/bin/chmod", "4755", id.toString());
            Shell.Result plain = sh(Duration.ofSeconds(30), "/sbin/mount", "-t", "nullfs", pub.toString(), inJail.toString());
            Shell.Result before = sh(Duration.ofSeconds(10), "/usr/sbin/jexec", "-U", "nobody", name, inside + "/id");
            sh(Duration.ofSeconds(30), "/sbin/umount", inJail.toString());
            check("mounted without nosuid (the panel before stage 2): a setuid id in the site's folder gives root in the jail: " + before.outputTrim(),
                    plain.success() && before.outputTrim().contains("euid=0(root)"));
            Shell.Result safe = sh(Duration.ofSeconds(30), "/sbin/mount", "-t", "nullfs", "-o", "nosuid", pub.toString(), inJail.toString());
            Shell.Result after = sh(Duration.ofSeconds(10), "/usr/sbin/jexec", "-U", "nobody", name, inside + "/id");
            check("mounted nosuid, as the panel mounts it: nobody stays nobody: " + after.outputTrim(), safe.success()
                    && after.outputTrim().startsWith("uid=65534(nobody)") && !after.outputTrim().contains("euid=0"));
            check("  mountedAt: there, as asked", PhpJails.mountedAt(pub.toString(), inJail.toString()));
            sh(Duration.ofSeconds(30), "/sbin/umount", inJail.toString());
        } finally {
            if (PhpJails.mountedAt(pub.toString(), inJail.toString())) sh(Duration.ofSeconds(30), "/sbin/umount", "-f", inJail.toString());
            remove(jail.resolve(hostDir.toString().substring(1)));
            remove(hostDir);
        }
        check("  the jail's test folder gone", !Files.exists(jail.resolve(hostDir.toString().substring(1)), LinkOption.NOFOLLOW_LINKS));
    }

    // ===================== 5 =====================

    static void newsyslogAsTheSite(Path base) throws Exception {
        System.out.println("\n== 5. The site's own logs rotated as its user ==");
        // A site user of the VM's (the rehearsal sites'), or nobody.
        SiteUser.User u = SiteUser.allUsers().stream().filter(x -> x.comment().startsWith(SiteUser.COMMENT)).findFirst().orElse(null);
        String user = u == null ? "nobody" : u.name();
        int uid = u == null ? 65534 : u.uid(), gid = u == null ? 65534 : u.gid();
        // The site's user reaches its folder, as under /home/panel.
        Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwx--x--x"));
        Path root = Files.createDirectories(base.resolve("rot"));
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path own = Files.createDirectories(root.resolve("r.example.net").resolve(SiteUser.SITE_LOGS));
        Files.setPosixFilePermissions(root.resolve("r.example.net"), PosixFilePermissions.fromString("rwxr-x--x"));
        Files.writeString(own.resolve("php_errors.log"), "PHP Warning: one\n");
        sh(Duration.ofSeconds(10), "/usr/sbin/chown", "-R", "-h", uid + ":" + gid, own.toString());
        Path conf = Files.writeString(base.resolve("r.conf"), SiteLogs.siteText(root, new SiteLogs.Site("r.example.net", user)));
        Files.setPosixFilePermissions(conf, PosixFilePermissions.fromString("rw-r--r--"));
        String[] run = {"/usr/sbin/chroot", "-u", String.valueOf(uid), "-g", String.valueOf(gid), "-G", String.valueOf(gid), "/",
                "/usr/sbin/newsyslog", "-r", "-F", "-f", conf.toString()};
        Shell.Result r = sh(Duration.ofSeconds(60), run);
        Path archive = own.resolve("php_errors.log.0.bz2");
        check("newsyslog as " + user + " (-r -F, its own file): php_errors.log rotated and compressed, the archive its own (" + r.outputTrim() + ")",
                r.success() && Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS) && ((Integer) Files.getAttribute(archive, "unix:uid")) == uid
                        && Files.isRegularFile(own.resolve("php_errors.log"), LinkOption.NOFOLLOW_LINKS));
        // cron.log a link to a file of root's, as the jail's root could plant it in the site's own folder.
        Path rootsFile = Files.writeString(base.resolve("roots-file"), "root's alone\n");
        Files.setPosixFilePermissions(rootsFile, PosixFilePermissions.fromString("rw-------"));
        String rootsSha = sha(rootsFile);
        Files.createSymbolicLink(own.resolve("cron.log"), rootsFile);
        sh(Duration.ofSeconds(10), "/usr/sbin/chown", "-h", uid + ":" + gid, own.resolve("cron.log").toString());
        r = sh(Duration.ofSeconds(60), run);
        // Measured on the VM: newsyslog cannot open root's file and stops before compressing; the site's own log is rotated all the same.
        check("  a link to root's file planted as cron.log: refused, as the site's user cannot read it (" + r.outputTrim() + ")",
                !r.success() && r.output().contains("Permission denied"));
        check("  the link it found there: nothing of root's read nor changed (root's file the same, still root's 0600)",
                sha(rootsFile).equals(rootsSha) && perms(rootsFile).equals("rw-------") && ((Integer) Files.getAttribute(rootsFile, "unix:uid")) == 0);
        Path rotated = own.resolve("php_errors.log.0");
        check("  the site's php_errors.log still rotated, its own", Files.isRegularFile(rotated, LinkOption.NOFOLLOW_LINKS)
                && ((Integer) Files.getAttribute(rotated, "unix:uid")) == uid);
        boolean leaked = false;
        try (var s = Files.list(own)) {
            for (Path p : s.toList()) if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                Shell.Result cat = sh(Duration.ofSeconds(10), "/usr/bin/bzcat", "-f", p.toString());
                if (cat.output().contains("root's alone")) leaked = true;
            }
        }
        check("  and no copy of it among the site's files", !leaked);
    }

    // ===================== 6 =====================

    static void sources() throws IOException {
        System.out.println("\n== 6. In the sources ==");
        String files = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteFiles.java"));
        String runner = files.substring(files.indexOf("public static Runner runnerFor("), files.indexOf("static List<String> as(Runner r)"));
        check("the file manager and the backups: the site's user whenever it has one, nothing of its jail asked (F20, F21, F55)",
                runner.contains("if (u.isPresent()) return new Runner(") && !runner.contains("hasPool") && !runner.contains("JailFiles")
                        && !runner.contains("placement"));
        String php = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SitePhp.java"));
        check("the four mounts nosuid, mysql_tls read-only too (MYSQL-ACCOUNT-CERTS.md stage 3), in the fstab and in mount(8)",
                php.contains("return SiteUser.IN_JAIL_READ_ONLY.contains(sub) ? \"ro,nosuid\" : \"rw,nosuid\";")
                && php.contains("return SiteUser.IN_JAIL_READ_ONLY.contains(sub) ? \"ro,nosuid\" : \"nosuid\";")
                && php.contains("\" nullfs \" + mountOptions(sub) + \" 0 0\"")
                && php.contains("\"/sbin/mount\", \"-t\", \"nullfs\", \"-o\", mountFlags(sub), from.toString(), at")
                && php.contains("\"/sbin/mount\", \"-t\", \"nullfs\", \"-o\", mountFlags(SiteUser.MYSQL_TLS), from.toString(), at")
                && SiteUser.IN_JAIL_ALL.equals(List.of("public_html", "tmp", "site_logs", "mysql_tls")) && SiteUser.IN_JAIL_READ_ONLY.equals(List.of("mysql_tls")));
        check("  each checked with mount -p after it", php.split("PhpJails\\.mounted\\.test\\(from\\.toString\\(\\), at\\)", -1).length == 3);
        check("  the guard and the site's own logs before the mounts", php.indexOf("SiteUser.guard(domain)") < php.indexOf("PhpJails.mountPoint(jail, folder.resolve(sub))")
                && php.indexOf("SiteUser.siteLogs(u.name(), folder)") < php.indexOf("PhpJails.mountPoint(jail, folder.resolve(sub))"));
        check("  the whole folder out first", php.indexOf("legacyOut(version, folder, log, held);") > 0
                && php.indexOf("legacyOut(version, folder, log, held);") < php.indexOf("PhpJails.mountPoint(jail, folder.resolve(sub))"));
        check("  the jail's PHP-FPM held from before it to after the three mounts, so that no request finds the site's files missing",
                php.indexOf("try (Held held = legacyThere(version, folder) ? new Held(jailName, log).hold() : Held.none()) {") > 0
                        && php.indexOf("try (Held held = legacyThere") < php.indexOf("legacyOut(version, folder, log, held);")
                        && php.indexOf("jailLogLinks(version, folder, u.gid(), log);") > php.lastIndexOf("\"/sbin/mount\", \"-t\", \"nullfs\", \"-o\", \"nosuid\", from.toString(), at"));
        int heldFrom = php.indexOf("try (Held held = legacyThere"), heldTo = php.indexOf("if (notMounted != null) return undoJail(");
        check("  nothing undone while it is held: undoing comes after the hold's block", heldFrom > 0 && heldTo > heldFrom
                && !php.substring(heldFrom, heldTo).contains("undoJail(") && !php.substring(heldFrom, heldTo).contains("return "));
        String jails = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/PhpJails.java"));
        check("the start moves the sites mounted whole, once the jails run", jails.indexOf("startStopped();\n") < jails.indexOf("SitePhp.threeMountsAtBoot();"));
        check("the jails never allowed to change file flags", !PhpJails.jailConf("8.5").contains("allow.chflags") && !jails.contains("allow.chflags ="));
        check("mountPoint flags before it checks, and checks again", jails.contains("folder.flags(b, st.flags() | NativeFiles.SF_NOUNLINK)")
                && jails.contains("if (!st.pinned()) throw new IOException(at + \": the flag sunlnk did not stay on\")"));
        String logs = SiteLogs.text(Path.of("/home/panel"), List.of(new SiteLogs.Site("x.example.net", "x_example_net")));
        check("root's newsyslog: nginx's logs only", !logs.contains("php_errors") && !logs.contains("cron.log") && logs.contains("x.example.net.access.log"));
        check("the site's own: run as its user, never root", SiteLogs.cronText(List.of(new SiteLogs.Site("x.example.net", "x_example_net")))
                .contains("\tx_example_net\t/usr/sbin/newsyslog -r -f "));
        String user = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteUser.java"));
        check("every start: the guard and the site's own logs for every isolated site, before the pools", user.indexOf("            siteLogsAll();\n") > 0
                && user.indexOf("            siteLogsAll();\n") < user.indexOf("            upgradePools();\n"));
    }
}
