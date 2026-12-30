package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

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
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Root's ways out that the 28/11/2026 review found, and that were shown true on the VM (group B):
 *
 *  1. RunAs: a command as another user gets chroot with a fixed environment (rtld reads LD_PRELOAD while chroot is
 *     still root), -G with only its group, the command's own variables after the drop;
 *  2. SafeTree: an owner or a mode given to a folder another user writes, never through a link, never to a file with
 *     another name (a hard link of root's file: "Fix permissions" gave it to the site's user), never by full path
 *     (01/12/2026: a folder swapped for a link in between; the race itself: SafeTreeRaceTest);
 *  3. SitePages: a new site's pages created only where nothing has the name (a link the site's user left in errors/
 *     made root create a file of its choice);
 *  4. HardLinks: security.bsd.hardlink_check_uid=1, now and in sysctl.conf;
 *  5. KafkaLogsCron: the installer's nightly root line moved to kafka;
 *  6. in the sources: no recursive chown or chmod over a folder another user writes, the php command never as root,
 *     Kafka's logs and data handled as kafka.
 *
 * Parts 1-3 run commands for real as root on FreeBSD (on the VM); elsewhere they say SKIPPED. From the project's folder,
 * or a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.RootEscapesTest
 */
public class RootEscapesTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final boolean ROOT = "root".equals(System.getProperty("user.name"));
    static final boolean FREEBSD = System.getProperty("os.name", "").toLowerCase().contains("freebsd");
    static final Path SRC = Path.of("src/main/java/org/daemoxcp/web");

    static boolean refused(Runnable r) {
        try { r.run(); return false; } catch (IllegalArgumentException e) { return true; }
    }

    static String describe(Path p) throws IOException {
        PosixFileAttributes a = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }

    static String read(Path p) throws IOException { return Files.readString(p, StandardCharsets.UTF_8); }

    public static void main(String[] args) throws Exception {
        runAs();
        safeTree();
        sitePages();
        hardLinks();
        kafkaLogsCron();
        sources();
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    // ===================== 1 =====================

    static void runAs() {
        System.out.println("== 1. RunAs ==");
        check("chroot -u -g -G <only its group> /", RunAs.argv("nobody", "nobody", List.of("/usr/bin/id"))
                .equals(List.of("/usr/sbin/chroot", "-u", "nobody", "-g", "nobody", "-G", "nobody", "/", "/usr/bin/id")));
        check("chroot's environment: PATH and LANG, nothing else", RunAs.environment().keySet().equals(java.util.Set.of("PATH", "LANG")));
        check("names that are not users or groups: refused", refused(() -> RunAs.prefix("-x", "nobody", "nobody"))
                && refused(() -> RunAs.prefix("nobody", "a b", "nobody")) && refused(() -> RunAs.prefix("nobody", "nobody", "1,-2")));
        Map<String, String> env = new TreeMap<>(Map.of("PATH", "/bin", "LD_PRELOAD", "/x.so"));
        check("the command's variables after env -i, sorted, after the drop", RunAs.afterDrop("/tmp", env, List.of("/bin/sh", "-c", "true"))
                .equals(List.of("/usr/bin/env", "-i", "-C", "/tmp", "LD_PRELOAD=/x.so", "PATH=/bin", "/bin/sh", "-c", "true")));
        check("a variable's name env(1) would read otherwise, or a program it would read as a variable or an option: refused",
                refused(() -> RunAs.afterDrop(null, Map.of("-i", "x"), List.of("/bin/sh")))
                        && refused(() -> RunAs.afterDrop(null, Map.of("A=B", "x"), List.of("/bin/sh")))
                        && refused(() -> RunAs.afterDrop(null, Map.of(), List.of("A=b", "-c", "x")))
                        && refused(() -> RunAs.afterDrop(null, Map.of(), List.of("-x"))));
        if (!(ROOT && FREEBSD)) { System.out.println("  SKIPPED the real runs (root on FreeBSD only)"); return; }
        Shell.Result id = RunAs.run(Duration.ofSeconds(20), "nobody", "nobody", "/usr/bin/id");
        check("as root: id says nobody, and only its group (no wheel, no operator): " + id.outputTrim(),
                id.success() && id.outputTrim().equals("uid=65534(nobody) gid=65534(nobody) groups=65534(nobody)"));
        Shell.Result e = RunAs.run(Duration.ofSeconds(20), "nobody", "nobody", "/usr/bin/env");
        check("the command sees only the fixed environment: " + e.outputTrim().replace("\n", " | "),
                e.success() && java.util.Set.of(e.outputTrim().split("\n")).equals(java.util.Set.of("LANG=C.UTF-8", "PATH=" + RunAs.PATH)));
        Shell.Result in = RunAs.runIn(Duration.ofSeconds(20), "nobody", "nobody", "/tmp", Map.of("A", "1", "PATH", "/bin:/usr/bin"),
                "/usr/bin/env");
        check("runIn: only the variables given, after the drop (no LANG of chroot's), in the folder: " + in.outputTrim().replace("\n", " | "),
                in.success() && java.util.Set.of(in.outputTrim().split("\n")).equals(java.util.Set.of("A=1", "PATH=/bin:/usr/bin")));
        Shell.Result pwd = RunAs.runIn(Duration.ofSeconds(20), "nobody", "nobody", "/tmp", Map.of("PATH", "/bin"), "/bin/pwd");
        check("  ... and the folder entered as the user: " + pwd.outputTrim(), pwd.success() && pwd.outputTrim().equals("/tmp"));
    }

    // ===================== 2 =====================

    static void safeTree() throws Exception {
        System.out.println("\n== 2. SafeTree ==");
        Path t = Path.of("/home/site/public_html");
        check("an owner or a mode that is not one: refused", refused(() -> SafeTree.tree(t, "a b", null)) && refused(() -> SafeTree.tree(t, "-R", null))
                && refused(() -> SafeTree.tree(t, null, "777; rm")) && refused(() -> SafeTree.tree(t, null, "-R"))
                && refused(() -> SafeTree.tree(Path.of("/home"), List.of("site", ".."), "root", null))
                && refused(() -> SafeTree.tree(Path.of("/home"), List.of("site/public_html"), "root", null)));
        check("modes as chmod gives them: u+rwX,g+rX,g-w,o-rwx on a file 0666 -> 0640, on a folder 0777 -> 0750",
                SafeTree.Mode.of("u+rwX,g+rX,g-w,o-rwx").apply(0666, false) == 0640 && SafeTree.Mode.of("u+rwX,g+rX,g-w,o-rwx").apply(0777, true) == 0750);
        check("  u=rwX,go=rX: a file 0600 -> 0644, a file someone runs 0700 -> 0755, a folder 0700 -> 0755, setuid cleared",
                SafeTree.Mode.of("u=rwX,go=rX").apply(0600, false) == 0644 && SafeTree.Mode.of("u=rwX,go=rX").apply(0700, false) == 0755
                        && SafeTree.Mode.of("u=rwX,go=rX").apply(0700, true) == 0755 && SafeTree.Mode.of("u=rwX,go=rX").apply(04755, false) == 0755);
        check("  go-rwx 0755 -> 0700; octal 640 as it is", SafeTree.Mode.of("go-rwx").apply(0755, true) == 0700 && SafeTree.Mode.of("640").apply(0777, false) == 0640);
        if (!(ROOT && FREEBSD)) { System.out.println("  SKIPPED the real runs (root on FreeBSD only)"); return; }
        Path base = Files.createTempDirectory("safe-tree");
        try {
            Path decoy = Files.writeString(base.resolve("roots-file"), "root's");
            Files.setPosixFilePermissions(decoy, PosixFilePermissions.fromString("rw-------"));
            Path tree = Files.createDirectories(base.resolve("site/public_html/sub"));
            Path html = tree.getParent();
            Files.writeString(html.resolve("index.php"), "<?php");
            Files.writeString(tree.resolve("a.txt"), "a");
            Files.createLink(html.resolve("hard.txt"), decoy);
            Files.createSymbolicLink(html.resolve("soft.txt"), decoy);
            Shell.run(Duration.ofSeconds(10), "/usr/bin/mkfifo", html.resolve("pipe").toString());
            long start = System.nanoTime();
            SafeTree.Result own = SafeTree.tree(base, List.of("site", "public_html"), "nobody:nobody", null);
            SafeTree.Result mode = SafeTree.tree(base, List.of("site", "public_html"), null, "u+rwX,g+rX,g-w,o-rwx");
            check("both went through (" + own.errors() + ", " + mode.errors() + "), a FIFO did not stop them ("
                    + (System.nanoTime() - start) / 1_000_000 + " ms)", own.ok() && mode.ok());
            check("the site's files and folders: nobody's, nothing for others: " + describe(html.resolve("index.php")) + ", " + describe(tree),
                    describe(html.resolve("index.php")).equals("nobody:nobody rw-r-----") && describe(tree).equals("nobody:nobody rwxr-x---")
                            && describe(tree.resolve("a.txt")).equals("nobody:nobody rw-r-----") && describe(html).equals("nobody:nobody rwxr-x---"));
            check("the file of root's behind the hard link: untouched (" + describe(decoy) + ")", describe(decoy).equals("root:wheel rw-------"));
            check("the symbolic link: itself nobody's, its target untouched", describe(html.resolve("soft.txt")).startsWith("nobody:nobody")
                    && describe(decoy).equals("root:wheel rw-------"));
            check("the FIFO: left as it is (" + describe(html.resolve("pipe")) + ")", describe(html.resolve("pipe")).startsWith("root:"));
            check("the file with another name is listed: " + own.otherNames(), own.otherNames().equals(List.of(base + "/site/public_html/hard.txt")));
            check("counted: " + own.folders() + " folders, " + own.files() + " files", own.folders() == 2 && own.files() == 3);
            // Another filesystem mounted inside the tree (find -x): not walked.
            Path mounted = Files.createDirectory(html.resolve("mounted"));
            Shell.Result mount = Shell.run(Duration.ofSeconds(10), "/sbin/mount", "-t", "tmpfs", "tmpfs", mounted.toString());
            try {
                Files.writeString(mounted.resolve("inside.txt"), "another filesystem");
                SafeTree.Result across = SafeTree.tree(base, List.of("site", "public_html"), "nobody:nobody", null);
                check("a filesystem mounted inside: not entered, said (" + across.errors() + ")", mount.success()
                        && describe(mounted.resolve("inside.txt")).startsWith("root:") && across.errors().stream().anyMatch(e -> e.contains("another filesystem")));
            } finally {
                Shell.run(Duration.ofSeconds(10), "/sbin/umount", mounted.toString());
                Files.deleteIfExists(mounted);
            }
            // Deeper than SafeTree.MAX_DEPTH: left as it is and said, never a stack or descriptors run out.
            Path deep = html;
            for (int i = 0; i < SafeTree.MAX_DEPTH + 5; i++) deep = deep.resolve("d");
            Files.createDirectories(deep);
            Files.writeString(deep.resolve("bottom.txt"), "deep");
            SafeTree.Result tooDeep = SafeTree.tree(base, List.of("site", "public_html"), "nobody:nobody", null);
            check("more than " + SafeTree.MAX_DEPTH + " folders deep: the bottom left as it is, said (" + tooDeep.errors().size() + " error)",
                    describe(deep.resolve("bottom.txt")).startsWith("root:") && tooDeep.errors().stream().anyMatch(e -> e.contains("folders deep")));
            Shell.run(Duration.ofSeconds(30), "/bin/rm", "-rf", html.resolve("d").toString());
            Files.move(html, html.resolveSibling("public_html.real"));
            Files.createSymbolicLink(html, base);
            SafeTree.Result viaLink = SafeTree.tree(base, List.of("site", "public_html"), "nobody:nobody", "777");
            check("public_html made a link to another folder: refused, nothing changed (" + viaLink.errors() + ")",
                    !viaLink.ok() && viaLink.changed() == 0 && describe(decoy).equals("root:wheel rw-------")
                            && describe(base).startsWith("root:"));
            Files.delete(html);
            Files.createSymbolicLink(base.resolve("site-link"), base.resolve("site"));
            SafeTree.Result viaLink2 = SafeTree.tree(base, List.of("site-link", "public_html.real"), "root:wheel", null);
            // Refused when it is read, saying what it is: not only because opening it as a folder fails one step later.
            check("a link on the way below the anchor: refused as a link (" + viaLink2.errors() + ")", !viaLink2.ok() && viaLink2.changed() == 0
                    && viaLink2.errors().stream().anyMatch(e -> e.contains("site-link") && e.contains("not a folder (a link)")));
            Path open = Files.createDirectories(base.resolve("open/inside"));
            Files.setPosixFilePermissions(open.getParent(), PosixFilePermissions.fromString("rwxrwxrwx"));
            SafeTree.Result wide = SafeTree.tree(open.getParent(), List.of("inside"), "nobody", null);
            check("an anchor others may write in: refused (" + wide.errors() + ")", !wide.ok() && wide.changed() == 0);
            // What chown -R did until 28/11/2026, on the same tree: the file of root's became nobody's.
            Shell.run(Duration.ofSeconds(30), "/usr/sbin/chown", "-R", "nobody:nobody", html.resolveSibling("public_html.real").toString());
            check("  (chown -R on the same folder gives the file of root's to nobody: " + describe(decoy) + ")",
                    describe(decoy).startsWith("nobody:nobody"));
        } finally {
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
    }

    /** The pages of before, made the ones of now as the site's user and nothing else. */
    static void renewedPages(Path site) throws Exception {
        java.util.Map<String, String> real = SitePages.before;
        try {
            java.util.Map<String, String> old = new java.util.HashMap<>();
            for (String p : SitePages.ERRORS) old.put(p, sha("old " + p));
            old.put("index.html", sha("<i></strong> {{domain}}</section>"));
            SitePages.before = old;
            Path errors = Files.createDirectories(site.resolve("errors")), html = Files.createDirectories(site.resolve("public_html"));
            Path secret = site.resolveSibling("a-file-of-root");
            Files.writeString(secret, "old 403.html");
            Files.writeString(errors.resolve("404.html"), "old 404.html");
            Files.setPosixFilePermissions(errors.resolve("404.html"), java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"));
            Files.writeString(errors.resolve("50x.html"), "old 50x.html, with a word of theirs");
            Files.createSymbolicLink(errors.resolve("403.html"), secret);
            Files.writeString(html.resolve("index.html"), "<i></strong> before.example.net</section>");
            boolean root = "root".equals(System.getProperty("user.name"));
            // The folders of a user who is not root, as a site's are; the site's own folder stays root's.
            for (Path p : List.of(errors, html, errors.resolve("404.html"), errors.resolve("50x.html"), html.resolve("index.html")))
                if (root) Files.setAttribute(p, "unix:uid", 65534, LinkOption.NOFOLLOW_LINKS);
            if (!root) { System.out.println("  (not root: the pages of before not tried)"); return; }
            // chroot and the user must get to the test's folder.
            for (Path p : List.of(site.getParent(), site)) Files.setPosixFilePermissions(p, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            int n = SitePages.renew(site, "before.example.net");
            check("the pages of before: made the ones of now (" + n + "), with the site's name", n == 2 && read(errors.resolve("404.html")).equals(SitePages.text("404.html"))
                    && read(html.resolve("index.html")).contains("<h1>before.example.net</h1>"));
            check("  still the user's, with the same permissions", Files.getAttribute(errors.resolve("404.html"), "unix:uid").equals(65534)
                    && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(errors.resolve("404.html"))).equals("rw-r-----"));
            check("  one the site changed: left as it is", read(errors.resolve("50x.html")).equals("old 50x.html, with a word of theirs"));
            check("  a link: not followed", Files.isSymbolicLink(errors.resolve("403.html")) && Files.readString(secret).equals("old 403.html"));
            check("  nothing left beside them; again, nothing to do", Files.list(errors).count() == 3 && SitePages.renew(site, "before.example.net") == 0);
        } finally {
            SitePages.before = real;
        }
    }

    static String sha(String text) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    // ===================== 3 =====================

    static void sitePages() throws Exception {
        System.out.println("\n== 3. SitePages ==");
        Path base = Files.createTempDirectory("site-pages");
        try {
            Path site = base.resolve("shop.example.net");
            Path errors = Files.createDirectories(site.resolve("errors"));
            Path html = Files.createDirectories(site.resolve("public_html"));
            Path target = base.resolve("made-by-root");
            Files.createSymbolicLink(errors.resolve("404.html"), target);
            Files.writeString(errors.resolve("50x.html"), "the site's own page");
            List<String> problems = SitePages.writeMissing(site, "shop.example.net");
            check("no problem: " + problems, problems.isEmpty());
            check("the link the site's user left: not followed, nothing made where it points, the link itself kept",
                    !Files.exists(target, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(errors.resolve("404.html")));
            check("the site's own 50x page: left as it is", read(errors.resolve("50x.html")).equals("the site's own page"));
            check("the missing pages: written, the script's texts byte for byte", read(errors.resolve("401.html")).equals(SitePages.text("401.html"))
                    && read(errors.resolve("403.html")).startsWith("<!DOCTYPE html") && Files.isRegularFile(errors.resolve("410.html"), LinkOption.NOFOLLOW_LINKS));
            check("the sample page in an empty public_html, with the site's name",
                    read(html.resolve("index.html")).contains("<h1>shop.example.net</h1>") && !read(html.resolve("index.html")).contains("{{"));
            Files.writeString(html.resolve("index.html"), "mine");
            Files.writeString(html.resolve("other.php"), "x");
            SitePages.writeMissing(site, "shop.example.net");
            check("a public_html with something in it: the sample page never written over", read(html.resolve("index.html")).equals("mine"));
            Path gone = Files.createDirectories(base.resolve("old.example.net/public_html"));
            Files.createSymbolicLink(gone.resolve("x"), target);
            SitePages.writeMissing(base.resolve("old.example.net"), "old.example.net");
            check("a public_html holding only a link is not empty: nothing written", !Files.exists(gone.resolve("index.html"), LinkOption.NOFOLLOW_LINKS));
            check("every page of nginx's configuration has its text in the jar",
                    SitePages.ERRORS.stream().allMatch(p -> SitePages.text(p) != null) && SitePages.text("index.html") != null);
            renewedPages(base.resolve("before.example.net"));
        } finally {
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
    }

    // ===================== 4 =====================

    static void hardLinks() throws Exception {
        System.out.println("\n== 4. HardLinks ==");
        String vm = "security.bsd.see_other_uids=0\nkern.randompid=1\n";
        check("a file without it: the mark and the line at the end", List.of("security.bsd.see_other_uids=0",
                "kern.randompid=1", HardLinks.MARK, "security.bsd.hardlink_check_uid=1").equals(HardLinks.withSetting(vm)));
        check("a line that says 0, with spaces: somebody's, nothing written", HardLinks.withSetting("a=1\n security.bsd.hardlink_check_uid = 0\nb=2\n") == null);
        check("already 1: nothing to write", HardLinks.withSetting("security.bsd.hardlink_check_uid=1\n") == null
                && HardLinks.withSetting("security.bsd.hardlink_check_uid = 1\n") == null);
        check("a comment that names it is not a setting", List.of("#security.bsd.hardlink_check_uid=0", HardLinks.MARK,
                "security.bsd.hardlink_check_uid=1").equals(HardLinks.withSetting("#security.bsd.hardlink_check_uid=0\n")));
        check("the gid check is not set (a site's files are its own with group www)", !String.valueOf(HardLinks.withSetting("")).contains("gid"));
        check("an empty file: only the mark and the line", List.of(HardLinks.MARK, "security.bsd.hardlink_check_uid=1").equals(HardLinks.withSetting("")));

        Path base = Files.createTempDirectory("hard-links");
        Path savedConf = HardLinks.sysctlConf;
        var savedRead = HardLinks.read;
        var savedWrite = HardLinks.write;
        try {
            String[] value = {"0"};
            List<String> written = new ArrayList<>();
            HardLinks.read = n -> value[0];
            HardLinks.write = a -> { written.add(a); value[0] = "1"; return true; };
            HardLinks.sysctlConf = Files.writeString(base.resolve("sysctl.conf"), vm);
            List<String> done = HardLinks.apply();
            check("0 now: set to 1, and the file written: " + done, written.equals(List.of("security.bsd.hardlink_check_uid=1"))
                    && read(HardLinks.sysctlConf).endsWith(HardLinks.MARK + "\nsecurity.bsd.hardlink_check_uid=1\n") && done.size() == 2);
            check("the file's own lines kept", read(HardLinks.sysctlConf).startsWith(vm));
            check("the second start: nothing to do", HardLinks.apply().isEmpty() && written.size() == 1);
            Files.delete(HardLinks.sysctlConf);
            Path other = Files.writeString(base.resolve("other"), "x\n");
            Files.createSymbolicLink(HardLinks.sysctlConf, other);
            HardLinks.apply();
            check("a link of root's in place of sysctl.conf (one's own configuration kept elsewhere): it stays, and the file it leads to has the line",
                    Files.isSymbolicLink(HardLinks.sysctlConf) && read(other).startsWith("x\n") && read(other).contains("\nsecurity.bsd.hardlink_check_uid=1\n"));
            Files.writeString(other, "x\n");
            Files.setPosixFilePermissions(base, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
            try { HardLinks.apply(); } catch (Exception refused) { System.out.println("  (" + refused.getMessage() + ")"); }
            check("  one in a folder others write in: not written through", read(other).equals("x\n"));
        } finally {
            HardLinks.sysctlConf = savedConf;
            HardLinks.read = savedRead;
            HardLinks.write = savedWrite;
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
    }

    // ===================== 5 =====================

    static void kafkaLogsCron() throws Exception {
        System.out.println("\n== 5. KafkaLogsCron ==");
        String old = "# Written by DaemoxCP Web: Kafka's rolled log files older than 14 days are removed.\nSHELL=/bin/sh\nPATH=/bin:/usr/bin\n"
                + "15 4 * * * root find /var/log/kafka -type f -name '*.log.*' -mtime +14 -delete\n";
        List<String> moved = KafkaLogsCron.moved(old);
        check("the installer's root line: its user is kafka now, the rest the same",
                moved != null && moved.get(3).equals("15 4 * * * kafka find /var/log/kafka -type f -name '*.log.*' -mtime +14 -delete")
                        && moved.subList(0, 3).equals(List.of(old.split("\n")).subList(0, 3)));
        check("already kafka's, or another root line: left", KafkaLogsCron.moved(old.replace(" root ", " kafka ")) == null
                && KafkaLogsCron.moved("15 4 * * * root rm -rf /tmp/x\n") == null);
        String script = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
        check("the installer writes it as kafka", script.contains("15 4 * * * kafka find ${KAFKA_LOG} -type f -name '*.log.*' -mtime +14 -delete")
                && !script.contains("* root find"));
        Path base = Files.createTempDirectory("kafka-logs-cron");
        Path saved = KafkaLogsCron.file;
        try {
            KafkaLogsCron.file = Files.writeString(base.resolve("kafka-logs"), old);
            check("the file moved, the second start finds nothing", KafkaLogsCron.apply() && !KafkaLogsCron.apply()
                    && read(KafkaLogsCron.file).equals(old.replace(" root ", " kafka ")));
            check("  its mode 0644, as cron wants: " + describe(KafkaLogsCron.file), describe(KafkaLogsCron.file).endsWith("rw-r--r--"));
            KafkaLogsCron.file = base.resolve("missing");
            check("no file (Kafka not installed): nothing", !KafkaLogsCron.apply());
        } finally {
            KafkaLogsCron.file = saved;
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
    }

    // ===================== 6 =====================

    static void sources() throws IOException {
        System.out.println("\n== 6. In the sources ==");
        // A recursive chown or chmod by root over a folder another user writes acts on every hard link there.
        Pattern recursive = Pattern.compile("chown -R|chmod -R|\"chown\",\\s*\"-R\"|\"/usr/sbin/chown\",\\s*\"-R\"|\"/bin/chmod\",\\s*\"-R\"|\"chmod\",\\s*\"-R\"");
        List<String> found = new ArrayList<>();
        try (Stream<Path> s = Files.walk(SRC)) {
            for (Path f : s.filter(p -> p.toString().endsWith(".java")).toList()) {
                String[] lines = read(f).split("\n");
                for (int i = 0; i < lines.length; i++) {
                    String l = lines[i].strip();
                    if (l.startsWith("//") || l.startsWith("*") || l.startsWith("/*") || l.startsWith("#") || l.startsWith("\"#")) continue;
                    // Debezium's plugin folder taken by root: root's files, nobody else writes there.
                    if (l.contains("\"${DEBEZIUM_DIR}\"")) continue;
                    // The copy that takes a link's place, in a folder only root enters: LinkTargetTest looks at what is in it.
                    if (l.equals("chown -RP root \"$linked.unlinked/copy\"")) continue;
                    if (recursive.matcher(l).find()) found.add(SRC.relativize(f) + ":" + (i + 1) + " " + l);
                }
            }
        }
        check("no chown -R or chmod -R left (SafeTree instead): " + found, found.isEmpty());
        List<String> php = new ArrayList<>();
        try (Stream<Path> s = Files.walk(SRC.resolve("handlers/php"))) {
            for (Path f : s.filter(p -> p.toString().endsWith(".java") && !p.endsWith("PhpCli.java")).toList()) {
                String t = read(f);
                Matcher m = Pattern.compile("ProcessBuilder\\(\\s*\"php\"|\"php -|\"/usr/local/bin/php\"").matcher(t);
                if (m.find()) php.add(f.getFileName().toString());
            }
        }
        // FreeBSD's ps takes one column per -o: "-o a=,b=" makes ",b=" the first column's header, and nothing else is
        // printed (measured twice: 31/10 in DaemoxCP Mail, 01/12/2026 in PhpTarget, where the jails showed no process).
        List<String> psColumns = new ArrayList<>();
        Pattern oneO = Pattern.compile("\"-o\", \"[a-z%]+=,|-o [a-z%]+=,|-[a-z]*o [a-z%]+=,");
        try (Stream<Path> s = Files.walk(SRC)) {
            for (Path f : s.filter(p -> p.toString().endsWith(".java")).toList()) {
                String[] lines = read(f).split("\n");
                for (int i = 0; i < lines.length; i++) {
                    String l = lines[i].strip();
                    if (l.startsWith("//") || l.startsWith("*") || l.startsWith("/*")) continue;
                    if (oneO.matcher(l).find()) psColumns.add(SRC.relativize(f) + ":" + (i + 1));
                }
            }
        }
        check("ps with one -o per column everywhere: " + psColumns, psColumns.isEmpty());
        // Since PHP-JAILS.md stage 4 PhpCli asks PhpTarget.php: the server's nobody through RunAs, a jail's through jexec -U.
        String target = read(SRC.resolve("system/PhpTarget.java"));
        check("the php command only through PhpCli, as nobody: " + php, php.isEmpty()
                && read(SRC.resolve("handlers/php/PhpCli.java")).contains("return t.php(timeout, args);")
                && target.contains("RunAs.run(t, \"nobody\", \"nobody\", cmd)") && target.contains("JAIL_NOBODY = List.of(\"-U\", \"nobody\")"));
        // "Run now" in CronRuns since CLASS-SPLIT.md stage 4f, the system as the page sees it (os) still CronManagement's.
        String cron = read(SRC.resolve("system/CronRuns.java"));
        check("cron's run now: chroot gets RunAs.environment(), the crontab's variables go after the drop",
                cron.contains("proc = CronManagement.os.start(p.argv(), RunAs.environment(), Path.of(\"/\"));") && cron.contains("RunAs.afterDrop(folder.toString(), env,"));
        String kafka = read(SRC.resolve("handlers/kafka/KafkaServices.java"));
        check("Kafka's logs emptied as kafka", kafka.contains("RunAs.run(java.time.Duration.ofSeconds(60), \"kafka\", \"kafka\",")
                && !kafka.contains("/var/log/kafka-connect.log /var/log/kafka/*.log"));
        String full = read(SRC.resolve("handlers/kafka/KafkaFullCleanup.java")) + read(SRC.resolve("handlers/kafka/KafkaRemoval.java"));
        check("the full reset's wipe and format as kafka, no rm -rf of the data as root",
                !full.contains("rm -rf /var/db/kafka") && full.contains("format = org.daemoxcp.web.system.KafkaStorage::wipeAndFormat;")
                && full.contains("clusterId = format.call();") && !full.contains("kafka-storage.sh format") && !full.contains("\"sh\", \"-c\""));
        // MySQL's TLS actions in the classes of their parts since CLASS-SPLIT.md stage 4e: every part read.
        // Each writer by its own count (until 19/12/2026 a total of 8, with the import's and Let's Encrypt's writers, gone
        // with MySQL's other certificates: MYSQL-ACCOUNT-CERTS.md 3.3b): the set's, before and after. A client certificate
        // is made by MysqlAccountCert.outside (19/12/2026, 3.7), which secures the folder before it writes in OpenSSL's
        // folder, and nothing of it is written in clients/ any more (the rights' button went with the panel's own, 3.5).
        String tls = "";
        boolean each = read(SRC.resolve("system/MysqlAccountCert.java")).replaceFirst("(?s).*public static synchronized Outside outside\\(", "")
                .replaceFirst("(?s)MysqlCrl\\.prepare\\(\\);.*", "").contains("MysqlSslDir.secureQuietly()");
        for (Object[] part : new Object[][]{{"MysqlTlsActions", 1}, {"MysqlTlsServerCert", 2}, {"MysqlTlsClientCert", 0}, {"MysqlTlsDiagnostics", 0}}) {
            String text = read(SRC.resolve("handlers/mysql/" + part[0] + ".java"));
            each &= text.split("MysqlSslDir.secureQuietly\\(\\)", -1).length - 1 >= (Integer) part[1];
            tls += text;
        }
        check("MySQL's TLS actions keep the folder root's before they write", each && !tls.contains("\"chown\",\"-R\""));
        check("the slow log read as mysql with -G (RunAs)", read(SRC.resolve("handlers/mysql/MysqlConfigApi.java"))
                .contains("RunAs.run(java.time.Duration.ofSeconds(30), \"mysql\", \"mysql\", command)"));
        // Since VHOST-OVERHAUL.md stage 2 there is no creation script at all: the file is drawn in Java (SiteConfig).
        check("no shell script makes a site any more (SiteConfig draws its file)", !read(SRC.resolve("system/SiteMaking.java")).contains("create_virtualhost.sh")
                && !Files.exists(SRC.resolve("scripts/Nginx_VhostScript.java")));
        check("the site's creation writes its pages with SitePages", read(SRC.resolve("system/SiteMaking.java")).contains("SitePages.writeMissing("));
        check("the boot steps: HardLinks before the owners are given, KafkaLogsCron", read(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"))
                .contains("org.daemoxcp.web.system.HardLinks.ensureAtBoot();") && read(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"))
                .contains("org.daemoxcp.web.system.KafkaLogsCron.ensureAtBoot();"));
    }
}
