package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * A site's files touched by the site's user, never through a link (SiteFiles, SiteFilesWorker; 26/11/2026). On the VM,
 * as root, in temporary folders: no real site is touched.
 *
 * <ol>
 *   <li>The path: no "..", no empty name; a new name without a slash.</li>
 *   <li>The operations, in this process, with links planted everywhere: a link is shown, never crossed, never opened;
 *       deleting a folder deletes the links in it and not their targets (the defect of build 243); saving makes a copy
 *       outside public_html, never through a link.</li>
 *   <li>Who runs: the site's user when it has its pool, root otherwise; the command line drops every group of
 *       root's.</li>
 *   <li>The real thing, through chroot, as the user nobody: the files it makes are its own, 0640; a target it owns
 *       survives the delete of a folder with a link to it; what is not its own is refused.</li>
 *   <li>The site backup: the site's user archives its folders, root only ssl/, a link to / is stored as a link.</li>
 *   <li>The folders of the sites' copies: 0700 and 0600 of root, links not followed, files of others left, the second
 *       start changes nothing.</li>
 *   <li>In the sources: the file manager and the backups no longer act as root, the dumps are born 0600, the start
 *       makes the folders private.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && mkdir $D/database && ln -s $PWD/src $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteFilesTest)
 */
public class SiteFilesTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Path write(Path p, String text) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        return p;
    }

    static String mode(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    static String code(SiteFilesWorker.Refused r) { return r.code; }

    /** The refusal code of an operation, or "ok". */
    interface Op { JSONObject run() throws Exception; }

    static String outcome(Op op) {
        try {
            JSONObject r = op.run();
            return r.optBoolean("success") ? "ok" : r.optString("code");
        } catch (SiteFilesWorker.Refused r) {
            return r.code;
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        }
    }

    static boolean isRoot() {
        return "root".equals(System.getProperty("user.name"));
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The path ==");
        check("a/./b is a then b, a leading slash ignored", SiteFilesWorker.components("/a/./b//").equals(List.of("a", "b")));
        check("  .. refused", "outside".equals(outcome(() -> { SiteFilesWorker.components("a/../../etc"); return null; })));
        check("  a NUL refused", "outside".equals(outcome(() -> { SiteFilesWorker.components("a\0b"); return null; })));
        check("a new name: no slash, not . or .., not empty", SiteFilesWorker.safeName("x/y") == null && SiteFilesWorker.safeName("..") == null
                && SiteFilesWorker.safeName("  ") == null && "index.php".equals(SiteFilesWorker.safeName(" index.php ")));

        Path base = Files.createTempDirectory("site-files");
        // The sites the panel serves, as the tests know them (VirtualHost.exists): only a site is worked on.
        Path savedVhosts = VirtualHost.vhosts;
        VirtualHost.vhosts = Files.createDirectories(base.resolve("vhosts"));
        for (String site : List.of("e2e.example.net", "shop.example.net", "blog.example.net"))
            Files.writeString(VirtualHost.vhosts.resolve(site + ".conf"), "server {\n    server_name " + site + ";\n}\n");
        try {
            operations(base.resolve("ops"));
            whoRuns(base.resolve("who"));
            if (isRoot()) {
                realUser(base.resolve("real"));
                backup(base.resolve("zip"));
                privateFolders(base.resolve("private"));
            } else {
                System.out.println("\n== 4-6 need root and FreeBSD (the VM): SKIPPED ==");
            }
        } finally {
            VirtualHost.vhosts = savedVhosts;
            try (var w = Files.walk(base)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }
        sources();

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void run(String... cmd) {
        try { new ProcessBuilder(cmd).redirectErrorStream(true).start().waitFor(); } catch (Exception ignored) { }
    }

    // ===================== 2 =====================

    static void operations(Path root) throws Exception {
        System.out.println("\n== 2. The operations, with links planted ==");
        Path jail = root.resolve("site/public_html");
        Path victim = root.resolve("victim");
        write(victim.resolve("keep.txt"), "victim");
        write(victim.resolve("sub/keep2.txt"), "victim too");
        write(jail.resolve("index.php"), "<?php echo 1;");
        write(jail.resolve("dirA/a.txt"), "a");
        Files.createSymbolicLink(jail.resolve("dirA/link"), victim);
        Files.createSymbolicLink(jail.resolve("linkdir"), victim);
        Files.createSymbolicLink(jail.resolve("linkfile"), victim.resolve("keep.txt"));
        Path copies = Files.createDirectory(root.resolve("site/filemanager_backups"));
        jail = jail.toRealPath();
        Path j = jail;

        JSONObject list = SiteFilesWorker.list(j, "");
        JSONArray e = list.getJSONArray("entries");
        List<String> order = new ArrayList<>();
        JSONObject linkdir = null;
        for (int i = 0; i < e.length(); i++) {
            order.add(e.getJSONObject(i).getString("name"));
            if (e.getJSONObject(i).getString("name").equals("linkdir")) linkdir = e.getJSONObject(i);
        }
        check("list: folders first, then by name (" + order + ")", order.equals(List.of("dirA", "index.php", "linkdir", "linkfile")));
        check("  a link to a folder is shown as a link, not as a folder", linkdir != null && linkdir.getBoolean("link") && !linkdir.getBoolean("dir"));
        check("list through a link: refused", "link".equals(outcome(() -> SiteFilesWorker.list(j, "linkdir"))));
        check("read a link: refused", "link".equals(outcome(() -> SiteFilesWorker.read(j, "linkfile"))));
        check("  read through a link: refused", "link".equals(outcome(() -> SiteFilesWorker.read(j, "linkdir/keep.txt"))));
        check("read a file", "<?php echo 1;".equals(SiteFilesWorker.read(j, "index.php").getString("content")));

        check("save over a link: refused", "link".equals(outcome(() -> SiteFilesWorker.save(j, "linkfile", "x".getBytes(), true, null))));
        check("  the link's target untouched", Files.readString(victim.resolve("keep.txt")).equals("victim"));
        check("save through a link: refused", "link".equals(outcome(() -> SiteFilesWorker.save(j, "linkdir/new.txt", "x".getBytes(), true, null))));
        check("  nothing written where the link points", !Files.exists(victim.resolve("new.txt")));

        JSONObject saved = SiteFilesWorker.save(j, "index.php", "<?php echo 2;".getBytes(), true, copies);
        check("save: the new text", Files.readString(jail.resolve("index.php")).equals("<?php echo 2;"));
        check("  the copy of the previous version, outside public_html (" + saved.optString("copy") + ")",
                saved.has("copy") && Files.readString(Path.of(saved.getString("copy"))).equals("<?php echo 1;")
                        && Path.of(saved.getString("copy")).getParent().equals(copies));
        Path copiesLink = root.resolve("site/copies-link");
        Files.createSymbolicLink(copiesLink, victim);
        JSONObject noCopy = SiteFilesWorker.save(j, "index.php", "<?php echo 3;".getBytes(), true, copiesLink);
        check("a copies folder that is a link: no copy, said, nothing in the link's target, the file saved",
                noCopy.optBoolean("copyFailed") && !noCopy.has("copy") && listNames(victim).equals(List.of("keep.txt", "sub"))
                        && Files.readString(jail.resolve("index.php")).equals("<?php echo 3;"));

        check("a new file of an isolated site: 0640", "ok".equals(outcome(() -> SiteFilesWorker.create(j, "", "new.php", false, true)))
                && mode(jail.resolve("new.php")).equals("rw-r-----"));
        check("  a new folder: 0750", "ok".equals(outcome(() -> SiteFilesWorker.create(j, "", "newdir", true, true)))
                && mode(jail.resolve("newdir")).equals("rwxr-x---"));
        check("  of a site without its user: 0644 and 0755", "ok".equals(outcome(() -> SiteFilesWorker.create(j, "", "open.php", false, false)))
                && "ok".equals(outcome(() -> SiteFilesWorker.create(j, "", "opendir", true, false)))
                && mode(jail.resolve("open.php")).equals("rw-r--r--") && mode(jail.resolve("opendir")).equals("rwxr-xr-x"));
        check("  saving a new file with save: private too", "ok".equals(outcome(() -> SiteFilesWorker.save(j, "s.php", "x".getBytes(), true, copies)))
                && mode(jail.resolve("s.php")).equals("rw-r-----"));
        check("create: already there", "exists".equals(outcome(() -> SiteFilesWorker.create(j, "", "index.php", false, true))));
        check("  a link with that name: already there, not followed", "exists".equals(outcome(() -> SiteFilesWorker.create(j, "", "linkfile", false, true))));
        check("  in a file: not a folder", "notFolder".equals(outcome(() -> SiteFilesWorker.create(j, "index.php", "x", false, true))));
        check("  in a link to a folder: refused", "link".equals(outcome(() -> SiteFilesWorker.create(j, "linkdir", "x", true, true)))
                && !Files.exists(victim.resolve("x")));
        check("  a bad name", "badName".equals(outcome(() -> SiteFilesWorker.create(j, "", "../x", false, true))));

        check("rename a link: the link moves, as a link", "ok".equals(outcome(() -> SiteFilesWorker.rename(j, "linkfile", "renamedlink")))
                && Files.isSymbolicLink(jail.resolve("renamedlink")) && Files.readString(victim.resolve("keep.txt")).equals("victim"));
        check("  onto a name that exists: refused", "nameTaken".equals(outcome(() -> SiteFilesWorker.rename(j, "new.php", "index.php"))));

        check("delete a folder with a link to a folder in it", "ok".equals(outcome(() -> SiteFilesWorker.delete(j, "dirA"))));
        check("  the folder gone", !Files.exists(jail.resolve("dirA"), LinkOption.NOFOLLOW_LINKS));
        check("  the link's target and everything in it still there (build 243 emptied it)",
                Files.readString(victim.resolve("keep.txt")).equals("victim") && Files.readString(victim.resolve("sub/keep2.txt")).equals("victim too"));
        check("delete a link to a folder: only the link", "ok".equals(outcome(() -> SiteFilesWorker.delete(j, "linkdir")))
                && !Files.exists(jail.resolve("linkdir"), LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(victim.resolve("sub")));
        check("delete public_html itself: refused", "isRoot".equals(outcome(() -> SiteFilesWorker.delete(j, ""))));
        check("delete what is not there", "noItem".equals(outcome(() -> SiteFilesWorker.delete(j, "nothing"))));

        write(jail.resolve("big.txt"), "x".repeat((int) SiteFilesWorker.MAX_READ + 1));
        check("read more than 2 MB: too big", "tooBig".equals(outcome(() -> SiteFilesWorker.read(j, "big.txt"))));
        Files.write(jail.resolve("bin.dat"), new byte[]{1, 0, 2});
        check("read a binary file: refused", "binary".equals(outcome(() -> SiteFilesWorker.read(j, "bin.dat"))));

        Path jailLink = root.resolve("site/jail-link");
        Files.createSymbolicLink(jailLink, jail);
        check("a public_html that is a link: no site", "site".equals(outcome(() -> SiteFilesWorker.list(jailLink, ""))));

        JSONObject viaArgs = SiteFilesWorker.run(new String[]{"save", jail.toString(), "args.txt", "", "private", copies.toString()},
                new ByteArrayInputStream("from stdin".getBytes(StandardCharsets.UTF_8)));
        check("the command line: save reads the text from standard input", viaArgs.optBoolean("success")
                && Files.readString(jail.resolve("args.txt")).equals("from stdin"));
        check("  an unknown operation: refused", "usage".equals(SiteFilesWorker.run(new String[]{"chmod", jail.toString(), ""}, InputStreamEmpty()).optString("code")));
        check("  a relative public_html: refused", "site".equals(SiteFilesWorker.run(new String[]{"list", "home/x", ""}, InputStreamEmpty()).optString("code")));
    }

    static java.io.InputStream InputStreamEmpty() { return new ByteArrayInputStream(new byte[0]); }

    static List<String> listNames(Path p) throws Exception {
        try (var s = Files.list(p)) { return s.map(x -> x.getFileName().toString()).sorted().toList(); }
    }

    // ===================== 3 =====================

    static void whoRuns(Path root) throws Exception {
        System.out.println("\n== 3. Who runs ==");
        Path savedSites = SiteUser.sites, savedPool = SiteUser.pool, savedPasswd = SiteUser.passwd;
        try {
            SiteUser.sites = Files.createDirectories(root.resolve("sites"));
            SiteUser.pool = Files.createDirectories(root.resolve("pool"));
            SiteUser.passwd = write(root.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n"
                    + "shop_example_net:*:1002:1002:Panel site shop.example.net:" + SiteUser.sites.resolve("shop.example.net") + ":/usr/sbin/nologin\n"
                    + "blog_example_net:*:1003:1003:Panel site blog.example.net:" + SiteUser.sites.resolve("blog.example.net") + ":/usr/sbin/nologin\n");
            write(SiteUser.pool.resolve("shop_example_net.conf"), "[shop_example_net]\n");
            SiteFiles.Runner shop = SiteFiles.runnerFor("shop.example.net");
            check("a site with its user and its pool: its user", "shop_example_net".equals(shop.user()) && shop.uid() == 1002 && shop.gid() == 1002);
            // Whenever the site has its user, wherever its PHP runs and whatever is in its jail (security review of
            // 01/12/2026, F20, F21, F55: the jail's root removed its pool, or put a link there, and it ran as root).
            check("  a user without a pool on the server: its user", "blog_example_net".equals(SiteFiles.runnerFor("blog.example.net").user()));
            check("  no user of its own: root", SiteFiles.runnerFor("old.example.net").root());
            String keepJails = PhpJails.jailsRoot;
            try {
                PhpJails.jailsRoot = Files.createDirectories(root.resolve("jails")).toString();
                Path jailPools = Files.createDirectories(root.resolve("jails/php85/usr/local/etc/php-fpm.d"));
                SiteFiles.Runner blog = SiteFiles.runnerFor("blog.example.net");
                check("  its PHP in a jail with no pool there: its user", "blog_example_net".equals(blog.user()) && blog.uid() == 1003 && blog.gid() == 1003);
                Files.createSymbolicLink(jailPools.resolve("blog_example_net.conf"), SiteUser.pool.resolve("shop_example_net.conf"));
                check("  a link where its jail's pool is: still its user", "blog_example_net".equals(SiteFiles.runnerFor("blog.example.net").user()));
            } finally {
                PhpJails.jailsRoot = keepJails;
            }
            List<String> argv = SiteFiles.workerArgv(shop, List.of("list", "/home/panel/shop.example.net/public_html", ""));
            check("the command line: chroot as its uid, its group, and its group only (" + argv.subList(0, 8) + ")",
                    argv.subList(0, 8).equals(List.of("/usr/sbin/chroot", "-u", "1002", "-g", "1002", "-G", "1002", "/")));
            check("  then the worker, with no shell", argv.contains(SiteFilesWorker.class.getName()) && !argv.contains("sh") && !argv.contains("-c"));
            check("  as root: no chroot", !SiteFiles.workerArgv(new SiteFiles.Runner(null, 0, 0), List.of("list")).contains("/usr/sbin/chroot"));
            check("the environment: none of root's, file names in UTF-8", SiteFiles.environment().keySet().equals(java.util.Set.of("PATH", "LANG", "LC_ALL"))
                    && "C.UTF-8".equals(SiteFiles.environment().get("LC_ALL")));
            check("a site name that is not one: refused before anything runs", "site".equals(SiteFiles.call("../etc", "list", "", "", null).optString("code"))
                    && "site".equals(SiteFiles.zip("a/b", root.resolve("x.zip")).optString("code")));
            // A folder of /home/panel with a name of a site's shape that is not a site: "config" gave the secrets file
            // to whoever could make a backup (28/11/2026, measured on the VM).
            Files.createDirectories(SiteUser.sites.resolve("config/public_html"));
            Files.writeString(SiteUser.sites.resolve("config/panel-secrets.properties"), "mysql_root_password=secret\n");
            check("a folder of the panel that is not a site (config): the backup and the file manager refuse it",
                    "site".equals(SiteFiles.zip("config", root.resolve("config.zip")).optString("code")) && !Files.exists(root.resolve("config.zip"))
                    && "site".equals(SiteFiles.call("config", "list", "", "", null).optString("code")));

            List<List<String>> p = SiteFiles.zipPasses(List.of("errors", "logs", "public_html", "ssl", "tmp"), true);
            check("the backup: the site's user everything but ssl, root only ssl", p.get(0).equals(List.of("errors", "logs", "public_html", "tmp"))
                    && p.get(1).equals(List.of("ssl")));
            check("  a site without its user: root everything", SiteFiles.zipPasses(List.of("public_html", "ssl"), false).get(0).isEmpty()
                    && SiteFiles.zipPasses(List.of("public_html", "ssl"), false).get(1).equals(List.of("public_html", "ssl")));
            List<String> z = SiteFiles.zipArgv(shop, Path.of("/home/panel/shop.example.net"), "-", List.of("public_html"));
            check("  zip in the site's folder (env -C, chroot moves to /), links as links, names after --",
                    z.containsAll(List.of("/usr/bin/env", "-C", "/home/panel/shop.example.net", SiteFiles.ZIP, "-y", "-r"))
                            && z.indexOf("--") < z.indexOf("public_html") && z.get(0).equals("/usr/sbin/chroot"));
        } finally {
            SiteUser.sites = savedSites;
            SiteUser.pool = savedPool;
            SiteUser.passwd = savedPasswd;
        }
    }

    // ===================== 4 =====================

    /** A world-readable copy of the jar this test runs with, for the worker started as nobody. */
    static String readableClassPath(Path dir) throws Exception {
        String jar = null;
        for (String entry : System.getProperty("java.class.path").split(":"))
            if (entry.endsWith(".jar")) jar = entry;
        if (jar == null) throw new IllegalStateException("no jar in the class path");
        Path copy = dir.resolve("daemoxcp-web.jar");
        Files.copy(Path.of(jar), copy);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString("rw-r--r--"));
        return copy.toString();
    }

    static void asNobody(Path root) throws Exception {
        SiteUser.sites = root.resolve("sites");
        SiteUser.pool = Files.createDirectories(root.resolve("pool"));
        SiteUser.passwd = write(root.resolve("passwd"), "nobody:*:65534:65534:Panel site e2e.example.net:" + SiteUser.sites.resolve("e2e.example.net") + ":/usr/sbin/nologin\n");
        write(SiteUser.pool.resolve("nobody.conf"), "[nobody]\n");
        SiteFiles.classPath = readableClassPath(Files.createDirectories(root.resolve("jar")));
        // The way to the site's folder must be crossable by nobody: the test's own temporary folders are 0700
        // (only these two: /tmp above them is left as it is).
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx--x--x"));
        Files.setPosixFilePermissions(root.getParent(), PosixFilePermissions.fromString("rwx--x--x"));
    }

    static void realUser(Path root) throws Exception {
        System.out.println("\n== 4. Through chroot, as nobody ==");
        Path savedSites = SiteUser.sites, savedPool = SiteUser.pool, savedPasswd = SiteUser.passwd;
        try {
            Files.createDirectories(root);
            Path site = Files.createDirectories(root.resolve("sites/e2e.example.net"));
            Path jail = Files.createDirectories(site.resolve("public_html"));
            Path mine = write(root.resolve("nobodys/keep.txt"), "nobody's own file");
            write(jail.resolve("rootfile.txt"), "root's");
            asNobody(root);
            Files.setPosixFilePermissions(site, PosixFilePermissions.fromString("rwxr-x--x"));
            run("chown", "-R", "nobody:nobody", jail.toString(), root.resolve("nobodys").toString());
            run("chown", "root:wheel", jail.resolve("rootfile.txt").toString());
            Files.setPosixFilePermissions(root.resolve("nobodys"), PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.createDirectories(jail.resolve("dirB"));
            Files.createSymbolicLink(jail.resolve("dirB/link"), mine.getParent());
            run("chown", "-R", "-h", "nobody:nobody", jail.resolve("dirB").toString());

            JSONObject made = SiteFiles.call("e2e.example.net", "newfile", "", "made.php", null);
            Path madePath = jail.resolve("made.php");
            check("a new file through the real worker (" + made + ")", made.optBoolean("success") && Files.exists(madePath));
            check("  it belongs to the site's user, 0640", Files.getOwner(madePath).getName().equals("nobody") && mode(madePath).equals("rw-r-----"));
            JSONObject saved = SiteFiles.call("e2e.example.net", "save", "made.php", "", "<?php echo 'é';".getBytes(StandardCharsets.UTF_8));
            check("save: the text, as UTF-8, and the copies folder made by root and given to the user",
                    saved.optBoolean("success") && Files.readString(madePath).equals("<?php echo 'é';")
                            && Files.isDirectory(site.resolve(SiteFiles.FILE_COPIES)) && mode(site.resolve(SiteFiles.FILE_COPIES)).equals("rwxr-x---"));
            JSONObject again = SiteFiles.call("e2e.example.net", "save", "made.php", "", "<?php echo 2;".getBytes());
            check("  a second save leaves a copy of the first, the site user's", again.has("copy")
                    && Files.getOwner(Path.of(again.getString("copy"))).getName().equals("nobody"));
            Path copies = site.resolve(SiteFiles.FILE_COPIES);
            run("chown", "root:wheel", copies.toString());
            JSONObject third = SiteFiles.call("e2e.example.net", "save", "made.php", "", "<?php echo 3;".getBytes());
            check("  a copies folder root made before the site was isolated: given to the site's user, and the copy made",
                    third.has("copy") && Files.getOwner(copies).getName().equals("nobody"));
            JSONObject list = SiteFiles.call("e2e.example.net", "list", "", "", null);
            check("list through the real worker", list.optBoolean("success") && list.getJSONArray("entries").length() == 3);
            JSONObject denied = SiteFiles.call("e2e.example.net", "save", "rootfile.txt", "", "changed".getBytes());
            check("a file of root's: the site's user may not change it (" + denied.optString("code") + ")",
                    "denied".equals(denied.optString("code")) && Files.readString(jail.resolve("rootfile.txt")).equals("root's"));
            JSONObject del = SiteFiles.call("e2e.example.net", "delete", "dirB", "", null);
            check("delete a folder with a link to a folder the site's user owns: done", del.optBoolean("success") && !Files.exists(jail.resolve("dirB")));
            check("  the target, which nobody could delete, is still there: not even the site's user follows a link",
                    Files.readString(mine).equals("nobody's own file"));
            check("  outside public_html: refused", "outside".equals(SiteFiles.call("e2e.example.net", "read", "../passwd", "", null).optString("code")));
            JSONObject read = SiteFiles.call("e2e.example.net", "read", "made.php", "", null);
            check("read through the real worker", read.optBoolean("success") && read.getString("content").equals("<?php echo 3;"));
        } finally {
            SiteUser.sites = savedSites;
            SiteUser.pool = savedPool;
            SiteUser.passwd = savedPasswd;
            SiteFiles.classPath = null;
        }
    }

    // ===================== 5 =====================

    static void backup(Path root) throws Exception {
        System.out.println("\n== 5. The site backup ==");
        Path savedSites = SiteUser.sites, savedPool = SiteUser.pool, savedPasswd = SiteUser.passwd;
        try {
            Files.createDirectories(root);
            Path site = Files.createDirectories(root.resolve("sites/e2e.example.net"));
            write(site.resolve("public_html/index.php"), "<?php echo 1;");
            // A link out of the site, to a folder with a secret (not to /: a zip that followed it would archive the
            // whole disk while the test is falsified).
            write(root.resolve("outside/secret.txt"), "not the site's");
            Files.createSymbolicLink(site.resolve("public_html/everything"), root.resolve("outside"));
            write(site.resolve("ssl/e2e.example.net.key"), "-----BEGIN PRIVATE KEY-----");
            write(site.resolve("logs/php_errors.log"), "log");
            asNobody(root);
            Files.setPosixFilePermissions(site, PosixFilePermissions.fromString("rwxr-x--x"));
            run("chown", "-R", "-h", "nobody:nobody", site.resolve("public_html").toString());
            Files.setPosixFilePermissions(site.resolve("ssl"), PosixFilePermissions.fromString("rwxr-x---"));
            Files.setPosixFilePermissions(site.resolve("ssl/e2e.example.net.key"), PosixFilePermissions.fromString("rw-r-----"));
            run("chown", "-R", "root:nobody", site.resolve("logs").toString());
            Files.setPosixFilePermissions(site.resolve("logs"), PosixFilePermissions.fromString("rwxr-x---"));
            Files.setPosixFilePermissions(site.resolve("logs/php_errors.log"), PosixFilePermissions.fromString("rw-r-----"));

            Path folder = SiteFiles.privateFolder(root.resolve("websites_backups"));
            check("the backups' folder: 0700", mode(folder).equals("rwx------"));
            Path archive = folder.resolve("e2e_example_net.zip");
            JSONObject r = SiteFiles.zip("e2e.example.net", archive);
            check("the backup made, as the site's user (" + r + ")", r.optBoolean("success") && "nobody".equals(r.optString("asUser")));
            check("  the archive: root's, 0600", Files.getOwner(archive).getName().equals("root") && mode(archive).equals("rw-------"));
            List<String> names = new ArrayList<>();
            try (ZipFile zf = new ZipFile(archive.toFile())) {
                for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) names.add(en.nextElement().getName());
            }
            check("  the site's files in it, with the same names as before (" + names.size() + " entries)",
                    names.contains("public_html/index.php") && names.contains("logs/php_errors.log"));
            check("  ssl/ in it, which root added", names.contains("ssl/e2e.example.net.key"));
            check("  the link out of the site stored as a link: nothing of what it points to in the archive",
                    names.contains("public_html/everything") && names.stream().noneMatch(n -> n.startsWith("public_html/everything/")));
            check("  nothing new in the site's folder", listNames(site).equals(List.of("logs", "public_html", "ssl")));
        } finally {
            SiteUser.sites = savedSites;
            SiteUser.pool = savedPool;
            SiteUser.passwd = savedPasswd;
            SiteFiles.classPath = null;
        }
    }

    // ===================== 6 =====================

    static void privateFolders(Path root) throws Exception {
        System.out.println("\n== 6. The folders of the sites' copies ==");
        Path backups = Files.createDirectories(root.resolve("websites_backups"));
        Path exports = Files.createDirectories(root.resolve("sql_exports"));
        Path absent = root.resolve("sql_imports");
        Files.setPosixFilePermissions(backups, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(exports, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path zip = write(backups.resolve("site_20261126.zip"), "zip");
        Path dump = write(exports.resolve("shop-26-11-2026.sql"), "dump");
        Files.setPosixFilePermissions(zip, PosixFilePermissions.fromString("rw-r--r--"));
        Files.setPosixFilePermissions(dump, PosixFilePermissions.fromString("rw-r--r--"));
        Path target = write(root.resolve("elsewhere/target.txt"), "x");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r--r--"));
        Files.createSymbolicLink(exports.resolve("link.sql"), target);
        Path others = write(exports.resolve("nobodys.sql"), "x");
        Files.setPosixFilePermissions(others, PosixFilePermissions.fromString("rw-r--r--"));
        run("chown", "nobody", others.toString());

        List<String> changed = SiteFiles.privateFoldersAtBoot(List.of(backups, exports, absent));
        check("the folders 0700, the files 0600 (" + changed.size() + " changes)", mode(backups).equals("rwx------") && mode(exports).equals("rwx------")
                && mode(zip).equals("rw-------") && mode(dump).equals("rw-------"));
        check("  a link's target untouched", mode(target).equals("rw-r--r--"));
        check("  a file of another user's left as it is", mode(others).equals("rw-r--r--"));
        check("  a folder that is not there: not made", !Files.exists(absent));
        check("the second start changes nothing", SiteFiles.privateFoldersAtBoot(List.of(backups, exports, absent)).isEmpty());
        Path linked = root.resolve("linked-folder");
        Path real = Files.createDirectories(root.resolve("real-folder"));
        Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.createSymbolicLink(linked, real);
        SiteFiles.privateFoldersAtBoot(List.of(linked));
        check("a folder that is a link: not followed", mode(real).equals("rwxr-xr-x"));
        // Since ROOT-REDUCTION.md stage 5 the dumps and the files to import are the work part's (WorkPart.prepareFiles).
        check("the folders it looks after: the site backups, where they have always been; the SQL folders no more",
                SiteFiles.privateFolders().equals(List.of(Path.of("/home/panel/websites_backups"))));
    }

    // ===================== 7 =====================

    static void sources() throws Exception {
        System.out.println("\n== 7. In the sources ==");
        Path web = Path.of("src/main/java/org/daemoxcp/web/webserver/SSLWebServer.java");
        if (!Files.isRegularFile(web)) {
            check("the sources are here (run from the folder with src/)", false);
            return;
        }
        // The handlers have a file each since CLASS-SPLIT.md stage 1: a file that is not there stops the test, and the
        // checks for what must be gone read the whole web server, its handlers included.
        String filesApi = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/files/FilesApi.java"));
        // Since SITES-OUT-OF-ROOT.md stage 6d the page runs in the work part and asks root (SiteOps), which runs SiteFiles.
        String siteOps = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/SiteOps.java"));
        check("the file manager writes, moves, deletes nothing itself: its page asks root, and root's every action goes to SiteFiles",
                filesApi.contains("public class FilesApi implements HttpHandler")
                        && filesApi.contains("WorkOps.call(\"site_files_read\"") && filesApi.contains("WorkOps.call(\"site_files_change\"")
                        && !filesApi.contains("SiteFiles.") && !filesApi.contains("Files.writeString") && !filesApi.contains("Files.move")
                        && !filesApi.contains("Files.createDirectory") && !filesApi.contains("deleteRecursive")
                        && siteOps.split("SiteFiles\\.call\\(", -1).length - 1 == 2);
        StringBuilder all = new StringBuilder();
        for (String dir : List.of("src/main/java/org/daemoxcp/web/webserver", "src/main/java/org/daemoxcp/web/handlers"))
            try (var s = Files.walk(Path.of(dir))) {
                for (Path p : s.filter(p -> p.toString().endsWith(".java")).toList()) all.append(Files.readString(p));
            }
        String code = all.toString();
        check("  the old helpers that followed links are gone", code.contains("class SSLWebServer") && code.contains("class FilesApi")
                && !code.contains("static void deleteRecursive(") && !code.contains("static Path resolveInside("));
        String backupsFile = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/files/WebsiteBackupsApi.java"));
        String backups = backupsFile.substring(backupsFile.indexOf("public class WebsiteBackupsApi"), backupsFile.indexOf("private void handleDelete("));
        check("the site backup: SiteFiles.zip, outside the handlers' lock, no zip of root's", backups.contains("outsideTheLock(() -> org.daemoxcp.web.system.SiteFiles.zip(")
                && !backups.contains("new ProcessBuilder(\"zip\""));
        String dump = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/MysqlBackup.java"));
        check("a dump is born 0600, before mysqldump writes in it", dump.indexOf("SiteFiles.FILE_0600") > 0
                && dump.indexOf("SiteFiles.FILE_0600") < dump.indexOf("Files.newBufferedWriter(file"));
        String main = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        check("every start makes the folders of the sites' copies private", main.contains("SiteFiles.privateFoldersAtBoot();"));
    }
}
