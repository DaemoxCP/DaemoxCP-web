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
 *   <li>The permissions: which ones may be given, to one entry and to everything in a folder, links and other users'
 *       files left as they are; moving and copying; an archive opened, or refused before anything is written; a file
 *       brought in and taken away a piece at a time; the previous versions (the file manager of 23/12/2026).</li>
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
        FilesBeingMade.folder = base.resolve("files-being-made");
        for (String site : List.of("e2e.example.net", "shop.example.net", "blog.example.net"))
            Files.writeString(VirtualHost.vhosts.resolve(site + ".conf"), "server {\n    server_name " + site + ";\n}\n");
        try {
            operations(base.resolve("ops"));
            permissions(base.resolve("modes"));
            movedAndCopied(base.resolve("moved"));
            archives(base.resolve("archives"));
            interrupted(base.resolve("interrupted"));
            if (System.getProperty("os.name").equals("FreeBSD")) oldNames(base.resolve("names"));
            else System.out.println("\n== 2g needs a file system that takes any name (the VM): SKIPPED ==");
            inPieces(base.resolve("pieces"));
            wholeOrNot(base.resolve("whole"));
            whoRuns(base.resolve("who"));
            if (isRoot()) {
                realUser(base.resolve("real"));
                diskFull(base.resolve("full"));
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

        JSONObject list = SiteFilesWorker.list(j, "", true);
        JSONArray e = list.getJSONArray("entries");
        List<String> order = new ArrayList<>();
        JSONObject linkdir = null;
        for (int i = 0; i < e.length(); i++) {
            order.add(e.getJSONObject(i).getString("name"));
            if (e.getJSONObject(i).getString("name").equals("linkdir")) linkdir = e.getJSONObject(i);
        }
        check("list: folders first, then by name (" + order + ")", order.equals(List.of("dirA", "index.php", "linkdir", "linkfile")));
        check("  a link to a folder is shown as a link, not as a folder", linkdir != null && linkdir.getBoolean("link") && !linkdir.getBoolean("dir"));
        check("list through a link: refused", "link".equals(outcome(() -> SiteFilesWorker.list(j, "linkdir", true))));
        check("read a link: refused", "link".equals(outcome(() -> SiteFilesWorker.read(j, "linkfile"))));
        check("  read through a link: refused", "link".equals(outcome(() -> SiteFilesWorker.read(j, "linkdir/keep.txt"))));
        check("read a file", "<?php echo 1;".equals(SiteFilesWorker.read(j, "index.php").getString("content")));

        check("save over a link: refused", "link".equals(outcome(() -> SiteFilesWorker.save(j, "linkfile", "x".getBytes(), true, null, ""))));
        check("  the link's target untouched", Files.readString(victim.resolve("keep.txt")).equals("victim"));
        check("save through a link: refused", "link".equals(outcome(() -> SiteFilesWorker.save(j, "linkdir/new.txt", "x".getBytes(), true, null, ""))));
        check("  nothing written where the link points", !Files.exists(victim.resolve("new.txt")));

        JSONObject saved = SiteFilesWorker.save(j, "index.php", "<?php echo 2;".getBytes(), true, copies, "");
        check("save: the new text", Files.readString(jail.resolve("index.php")).equals("<?php echo 2;"));
        check("  the copy of the previous version, outside public_html (" + saved.optString("copy") + ")",
                saved.has("copy") && Files.readString(Path.of(saved.getString("copy"))).equals("<?php echo 1;")
                        && Path.of(saved.getString("copy")).getParent().equals(copies));
        Path copiesLink = root.resolve("site/copies-link");
        Files.createSymbolicLink(copiesLink, victim);
        JSONObject noCopy = SiteFilesWorker.save(j, "index.php", "<?php echo 3;".getBytes(), true, copiesLink, "");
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
        check("  saving a new file with save: private too", "ok".equals(outcome(() -> SiteFilesWorker.save(j, "s.php", "x".getBytes(), true, copies, "")))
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
        check("a public_html that is a link: no site", "site".equals(outcome(() -> SiteFilesWorker.list(jailLink, "", true))));

        JSONObject viaArgs = SiteFilesWorker.run(new String[]{"save", jail.toString(), "args.txt", "", "private", copies.toString()},
                new ByteArrayInputStream("from stdin".getBytes(StandardCharsets.UTF_8)));
        check("the command line: save reads the text from standard input", viaArgs.optBoolean("success")
                && Files.readString(jail.resolve("args.txt")).equals("from stdin"));
        check("  an unknown operation: refused", "usage".equals(SiteFilesWorker.run(new String[]{"chown", jail.toString(), ""}, InputStreamEmpty()).optString("code")));
        check("  a relative public_html: refused", "site".equals(SiteFilesWorker.run(new String[]{"list", "home/x", ""}, InputStreamEmpty()).optString("code")));
    }

    // ===================== 2, the file manager of 23/12/2026 =====================

    static void chmod(Path p, String mode) throws Exception {
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode));
    }

    static boolean may(String mode, boolean folder, boolean own) {
        return SiteFilesWorker.allowedMode(mode, folder, own) != null;
    }

    static void permissions(Path root) throws Exception {
        System.out.println("\n== 2a. The permissions ==");
        check("a file of a site with its own user: the site always reads, the web server reads or nothing, the others nothing",
                may("640", false, true) && may("600", false, true) && may("440", false, true) && may("400", false, true) && may("750", false, true)
                        && !may("240", false, true) && !may("660", false, true) && !may("644", false, true) && !may("641", false, true) && !may("777", false, true));
        check("  a folder: the site always goes in, whoever lists it goes in too", may("750", true, true) && may("700", true, true) && may("550", true, true)
                && !may("640", true, true) && !may("740", true, true) && !may("710", true, true) && !may("755", true, true) && !may("770", true, true));
        check("  a site read by its PHP as \"others\": they may read, never write", may("644", false, false) && may("755", true, false)
                && !may("646", false, false) && !may("777", true, false) && !may("664", false, false));
        check("  what is not three octal digits: refused (setuid, sticky, words)", !may("4755", false, false) && !may("1777", true, false) && !may("", false, true)
                && !may("64", false, true) && !may("698", false, true) && !may("u+w", false, true) && SiteFilesWorker.allowedMode(null, false, true) == null);

        Path jail = Files.createDirectories(root.resolve("site/public_html"));
        Path target = write(root.resolve("target.txt"), "outside");
        chmod(target, "rw-r--r--");
        write(jail.resolve("a.php"), "a");
        write(jail.resolve("dir/one.php"), "1");
        write(jail.resolve("dir/deep/two.php"), "2");
        Files.createSymbolicLink(jail.resolve("dir/link.txt"), target);
        Files.createSymbolicLink(jail.resolve("dir/up"), root);
        chmod(jail.resolve("dir"), "rwxrwxrwx");
        chmod(jail.resolve("dir/one.php"), "rw-rw-rw-");
        Path j = jail.toRealPath();
        String rootMode = mode(root);

        JSONObject open = SiteFilesWorker.stat(j, "dir", true).getJSONObject("entry");
        check("an entry too open is said, with its digits, its owner and whether it is the site's (" + open + ")",
                open.optBoolean("open") && open.getString("octal").equals("777") && open.getBoolean("mine") && !open.getString("owner").isEmpty());
        check("one file: its permissions, it alone", SiteFilesWorker.chmod(j, "a.php", "600", false, "", "", true).getInt("changed") == 1
                && mode(j.resolve("a.php")).equals("rw-------") && mode(j.resolve("dir")).equals("rwxrwxrwx"));
        check("  read-only: the page is told it cannot be saved, and saving is refused before a copy is made",
                "ok".equals(outcome(() -> SiteFilesWorker.chmod(j, "a.php", "400", false, "", "", true)))
                        && (isRoot() || !SiteFilesWorker.read(j, "a.php").getBoolean("writable"))
                        && (isRoot() || "readOnly".equals(outcome(() -> SiteFilesWorker.save(j, "a.php", "x".getBytes(), true, null, "")))));
        check("  not allowed: refused, nothing changed", "badMode".equals(outcome(() -> SiteFilesWorker.chmod(j, "a.php", "666", false, "", "", true)))
                && "badMode".equals(outcome(() -> SiteFilesWorker.chmod(j, "dir", "640", false, "", "", true))) && mode(j.resolve("a.php")).equals("r--------"));
        check("  a link, and through a link: refused, its target untouched", "link".equals(outcome(() -> SiteFilesWorker.chmod(j, "dir/link.txt", "600", false, "", "", true)))
                && "link".equals(outcome(() -> SiteFilesWorker.chmod(j, "dir/up/target.txt", "600", false, "", "", true))) && mode(target).equals("rw-r--r--"));
        JSONObject all = SiteFilesWorker.chmod(j, "dir", "750", true, "640", "750", true);
        check("a folder with everything in it: the files' and the folders' own, five entries less the two links (" + all + ")",
                all.getInt("changed") == 4 && all.getInt("left") == 0 && mode(j.resolve("dir")).equals("rwxr-x---") && mode(j.resolve("dir/deep")).equals("rwxr-x---")
                        && mode(j.resolve("dir/one.php")).equals("rw-r-----") && mode(j.resolve("dir/deep/two.php")).equals("rw-r-----"));
        check("  no link crossed: what they point to is as it was", mode(target).equals("rw-r--r--") && mode(root).equals(rootMode));
        check("  a wrong one for what is inside: refused before anything is changed", "badMode".equals(outcome(() -> SiteFilesWorker.chmod(j, "dir", "700", true, "666", "750", true)))
                && mode(j.resolve("dir")).equals("rwxr-x---"));
        chmod(j.resolve("dir/deep"), "---------");
        Path shut = write(j.resolve("shut.txt"), "shut");
        for (String none : List.of("---------", "-w-------", "--x------")) {
            chmod(shut, none);
            check("  a file nobody may read (" + none + "), not even its own user: opened again", "ok".equals(outcome(() -> SiteFilesWorker.chmod(j, "shut.txt", "640", false, "", "", true)))
                    && mode(shut).equals("rw-r-----"));
        }
        Files.delete(shut);
        check("  a folder closed to its own user is opened again, from the one above it", SiteFilesWorker.chmod(j, "dir", "750", true, "600", "700", true).getInt("changed") == 4
                && mode(j.resolve("dir/deep")).equals("rwx------") && mode(j.resolve("dir/deep/two.php")).equals("rw-------"));
        check("public_html itself: never alone; everything in it, it left as it is", "isRoot".equals(outcome(() -> SiteFilesWorker.chmod(j, "", "700", false, "", "", true)))
                && SiteFilesWorker.chmod(j, "", "", true, "640", "750", true).getInt("changed") == 5 && mode(j.resolve("a.php")).equals("rw-r-----"));
    }

    static void movedAndCopied(Path root) throws Exception {
        System.out.println("\n== 2b. Moving, copying, looking for a name ==");
        Path jail = Files.createDirectories(root.resolve("site/public_html"));
        Path outside = write(root.resolve("outside/secret.txt"), "secret").getParent();
        write(jail.resolve("index.php"), "index");
        write(jail.resolve("private.php"), "private");
        chmod(jail.resolve("private.php"), "rw-------");
        write(jail.resolve("open.php"), "open");
        chmod(jail.resolve("open.php"), "rw-rw-rw-");
        write(jail.resolve("a/b/c.txt"), "c");
        write(jail.resolve("a/INDEX-old.php"), "old");
        Files.createSymbolicLink(jail.resolve("a/out"), outside);
        Files.createSymbolicLink(jail.resolve("outlink"), outside);
        Files.createDirectory(jail.resolve("into"));
        Path j = jail.toRealPath();

        check("a file moved into a folder", "ok".equals(outcome(() -> SiteFilesWorker.move(j, "index.php", "into"))) && Files.readString(j.resolve("into/index.php")).equals("index")
                && !Files.exists(j.resolve("index.php")));
        check("  and back to public_html itself", "ok".equals(outcome(() -> SiteFilesWorker.move(j, "into/index.php", ""))) && Files.exists(j.resolve("index.php")));
        write(j.resolve("into/index.php"), "other");
        check("  onto a name that is there: refused, both as they were", "nameTaken".equals(outcome(() -> SiteFilesWorker.move(j, "index.php", "into")))
                && Files.readString(j.resolve("into/index.php")).equals("other") && Files.readString(j.resolve("index.php")).equals("index"));
        check("  through a link, or into what is not a folder: refused", "link".equals(outcome(() -> SiteFilesWorker.move(j, "index.php", "outlink")))
                && "notFolder".equals(outcome(() -> SiteFilesWorker.move(j, "index.php", "private.php"))) && "notFolder".equals(outcome(() -> SiteFilesWorker.move(j, "index.php", "nothing")))
                && "outside".equals(outcome(() -> SiteFilesWorker.move(j, "index.php", "../../outside"))) && listNames(outside).equals(List.of("secret.txt")));
        check("  a folder into itself, or into one inside it: refused", "inItself".equals(outcome(() -> SiteFilesWorker.move(j, "a", "a")))
                && "inItself".equals(outcome(() -> SiteFilesWorker.move(j, "a", "a/b"))) && "inItself".equals(outcome(() -> SiteFilesWorker.copy(j, "a", "a/b", "", true, ""))));
        check("  public_html itself: refused", "isRoot".equals(outcome(() -> SiteFilesWorker.move(j, "", "into"))) && "isRoot".equals(outcome(() -> SiteFilesWorker.copy(j, "", "into", "", true, ""))));
        check("  a link moved as a link", "ok".equals(outcome(() -> SiteFilesWorker.move(j, "outlink", "into"))) && Files.isSymbolicLink(j.resolve("into/outlink")));

        JSONObject copied = SiteFilesWorker.copy(j, "a", "into", "", true, "");
        check("a folder copied with what is in it, its link left out and counted (" + copied + ")", copied.getInt("links") == 1 && copied.getInt("copied") == 4
                && Files.readString(j.resolve("into/a/b/c.txt")).equals("c") && !Files.exists(j.resolve("into/a/out"), LinkOption.NOFOLLOW_LINKS)
                && Files.exists(j.resolve("a/b/c.txt")));
        check("  a private file's copy is private, a too open one's has the normal permissions", "ok".equals(outcome(() -> SiteFilesWorker.copy(j, "private.php", "", "private-copy.php", true, "")))
                && mode(j.resolve("private-copy.php")).equals("rw-------") && "ok".equals(outcome(() -> SiteFilesWorker.copy(j, "open.php", "", "open-copy.php", true, "")))
                && mode(j.resolve("open-copy.php")).equals("rw-r-----"));
        check("  a link, a name that is there, a bad name: refused", "link".equals(outcome(() -> SiteFilesWorker.copy(j, "a/out", "", "x", true, "")))
                && "nameTaken".equals(outcome(() -> SiteFilesWorker.copy(j, "index.php", "", "", true, ""))) && "badName".equals(outcome(() -> SiteFilesWorker.copy(j, "index.php", "", "a/b", true, ""))));

        JSONObject found = SiteFilesWorker.find(j, "", "index", true);
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < found.getJSONArray("entries").length(); i++) paths.add(found.getJSONArray("entries").getJSONObject(i).getString("path"));
        check("a name looked for, whatever its case, in every folder (" + paths + ")", paths.equals(List.of("index.php", "a/INDEX-old.php", "into/index.php", "into/a/INDEX-old.php")));
        check("  what a link points to is never looked into", SiteFilesWorker.find(j, "", "secret", true).getJSONArray("entries").isEmpty());
        check("  from a folder down; nothing to look for: refused", SiteFilesWorker.find(j, "a", "index", true).getJSONArray("entries").length() == 1
                && "badName".equals(outcome(() -> SiteFilesWorker.find(j, "", "  ", true))));
        Path many = Files.createDirectories(j.resolve("many"));
        for (int i = 0; i < SiteFilesWorker.MAX_FOUND + 5; i++) Files.createFile(many.resolve("m" + i + ".same"));
        JSONObject cut = SiteFilesWorker.find(j, "", ".same", true);
        check("  more than the page can show: the first ones, and it is said", cut.getJSONArray("entries").length() == SiteFilesWorker.MAX_FOUND && cut.getBoolean("more"));
    }

    interface Filled { void into(java.util.zip.ZipOutputStream z) throws Exception; }

    static void zipFile(Path p, java.nio.charset.Charset names, Filled f) throws Exception {
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(Files.newOutputStream(p), names)) { f.into(z); }
    }

    static void put(java.util.zip.ZipOutputStream z, String name, String text) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(text.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }

    static void archives(Path root) throws Exception {
        System.out.println("\n== 2c. An archive opened ==");
        Path jail = Files.createDirectories(root.resolve("site/public_html"));
        Path outside = Files.createDirectories(root.resolve("outside"));
        Path j = jail.toRealPath();
        zipFile(j.resolve("good.zip"), StandardCharsets.UTF_8, z -> {
            put(z, "theme/style.css", "body {}");
            z.putNextEntry(new ZipEntry("theme/empty/"));
            z.closeEntry();
            put(z, "theme/caff\u00e8/a.txt", "a");
            put(z, "readme.txt", "read me");
        });
        JSONObject r = SiteFilesWorker.extract(j, "good.zip", "", "new", true, "");
        check("into a new folder: its files, its folders (" + r + ")", r.getInt("files") == 3 && r.getInt("folders") == 3
                && Files.readString(j.resolve("new/theme/style.css")).equals("body {}") && Files.isDirectory(j.resolve("new/theme/empty"))
                && Files.readString(j.resolve("new/theme/caff\u00e8/a.txt")).equals("a"));
        check("  with the site's permissions, not the archive's", mode(j.resolve("new/theme")).equals("rwxr-x---") && mode(j.resolve("new/readme.txt")).equals("rw-r-----"));
        check("  a folder of that name already there: refused", "nameTaken".equals(outcome(() -> SiteFilesWorker.extract(j, "good.zip", "", "new", true, ""))));
        check("into the folder itself", "ok".equals(outcome(() -> SiteFilesWorker.extract(j, "good.zip", "", "", true, ""))) && Files.exists(j.resolve("readme.txt")));
        Files.delete(j.resolve("readme.txt"));
        Files.writeString(j.resolve("theme/style.css"), "mine");
        check("  something of it already there: refused, nothing written, what is there as it was", "zipTaken".equals(outcome(() -> SiteFilesWorker.extract(j, "good.zip", "", "", true, "")))
                && !Files.exists(j.resolve("readme.txt")) && Files.readString(j.resolve("theme/style.css")).equals("mine"));

        String[][] bad = { { "../evil.txt", "zipName" }, { "a/../../evil.txt", "zipName" }, { "/etc/evil.txt", "zipName" }, { "a\\..\\evil.txt", "zipName" },
                { "a//evil.txt", "zipName" }, { "a\u0001.txt", "zipName" }, { " evil.txt", "zipName" } };
        for (String[] b : bad) {
            zipFile(j.resolve("bad.zip"), StandardCharsets.UTF_8, z -> { put(z, "first.txt", "1"); put(z, b[0], "evil"); });
            String was = outcome(() -> SiteFilesWorker.extract(j, "bad.zip", "", "bad", true, ""));
            check("a name \"" + b[0].replace('\u0001', '?') + "\": refused (" + was + "), nothing written", b[1].equals(was) && !Files.exists(j.resolve("bad"), LinkOption.NOFOLLOW_LINKS)
                    && listNames(outside).isEmpty() && !Files.exists(root.resolve("evil.txt")) && !Files.exists(root.resolve("site/evil.txt")));
        }
        zipFile(j.resolve("bad.zip"), StandardCharsets.UTF_8, z -> { put(z, "x", "a file"); put(z, "x/y", "and a folder"); });
        check("a name that is a file and a folder: refused", "zipName".equals(outcome(() -> SiteFilesWorker.extract(j, "bad.zip", "", "bad", true, ""))) && !Files.exists(j.resolve("bad")));
        Files.createSymbolicLink(j.resolve("theme2"), outside);
        zipFile(j.resolve("through.zip"), StandardCharsets.UTF_8, z -> put(z, "theme2/in.txt", "in"));
        String through = outcome(() -> SiteFilesWorker.extract(j, "through.zip", "", "", true, ""));
        check("through a link that is there: refused (" + through + "), nothing where it points", !"ok".equals(through) && listNames(outside).isEmpty());
        check("into a link, from a link: refused", "link".equals(outcome(() -> SiteFilesWorker.extract(j, "good.zip", "theme2", "", true, ""))));
        Files.writeString(j.resolve("text.zip"), "not an archive");
        Files.write(j.resolve("half.zip"), java.util.Arrays.copyOf(Files.readAllBytes(j.resolve("good.zip")), 60));
        check("not an archive, half of one: refused", "notZip".equals(outcome(() -> SiteFilesWorker.extract(j, "text.zip", "", "t", true, "")))
                && "notZip".equals(outcome(() -> SiteFilesWorker.extract(j, "half.zip", "", "h", true, ""))) && !Files.exists(j.resolve("t")) && !Files.exists(j.resolve("h")));
        if (java.nio.charset.Charset.isSupported("IBM850")) {
            zipFile(j.resolve("windows.zip"), java.nio.charset.Charset.forName("IBM850"), z -> put(z, "citt\u00e0/perch\u00e9.txt", "w"));
            check("made by Windows, its accented letters in the old way: the names as they were", "ok".equals(outcome(() -> SiteFilesWorker.extract(j, "windows.zip", "", "win", true, "")))
                    && Files.readString(j.resolve("win/citt\u00e0/perch\u00e9.txt")).equals("w"));
        } else {
            System.out.println("  SKIPPED: this Java does not know IBM850");
        }
    }

    static void interrupted(Path root) throws Exception {
        System.out.println("\n== 2f. Copies and archives: whole, or not there ==");
        Path j = Files.createDirectories(root.resolve("site/public_html")).toRealPath();
        String making = ".partial-0123456789abcdef0123456789abcdef", old = ".partial-ffffffffffffffffffffffffffffffff";
        write(j.resolve("a/one.txt"), "1");
        write(j.resolve(making).resolve("half.txt"), "half");
        write(j.resolve(old).resolve("half.txt"), "half");
        Files.setLastModifiedTime(j.resolve(old), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 25L * 3600 * 1000));
        List<Object> seen = new ArrayList<>();
        SiteFilesWorker.list(j, "", true).getJSONArray("entries").forEach(e -> seen.add(((JSONObject) e).getString("name")));
        check("whatever has such a name is in the worker's list (" + seen + "): a site hides nothing by it", seen.containsAll(List.of(making, old, "a")));
        check("  and is found by it", SiteFilesWorker.find(j, "", "partial-0", true).getJSONArray("entries").length() == 1);
        for (int i = 0; i < SiteFilesWorker.MAX_FOUND + 5; i++) write(j.resolve(making).resolve("many" + i + ".php"), "x");
        write(j.resolve("a/zz.php"), "z");
        JSONObject found = SiteFilesWorker.run(new String[] { "find", j.toString(), "", ".php", "private", "", new JSONObject().put("without", new org.json.JSONArray().put(making)).toString() }, null);
        check("  a search while it is made does not go into it: what is really there is found", found.getJSONArray("entries").length() == 1 && !found.getBoolean("more")
                && found.getJSONArray("entries").getJSONObject(0).getString("path").equals("a/zz.php"));
        Files.delete(j.resolve("a/zz.php"));
        check("a copy: the one of yesterday removed, the one of now left", "ok".equals(outcome(() -> SiteFilesWorker.copy(j, "a", "", "b", true, "")))
                && Files.readString(j.resolve("b/one.txt")).equals("1") && !Files.exists(j.resolve(old)) && Files.exists(j.resolve(making).resolve("half.txt")));
        // A locked folder (550), copied as it is, in one that cannot be finished: removed all the same.
        write(j.resolve("locked/zz.txt"), "last");
        for (int i = 0; i < 12; i++) {
            write(j.resolve("locked/in" + i + "/deep.txt"), "deep");
            chmod(j.resolve("locked/in" + i), "r-xr-x---");
        }
        chmod(j.resolve("locked/zz.txt"), "---------");
        String stops = ".partial-" + "1".repeat(32);
        JSONObject refused = SiteFilesWorker.run(new String[] { "copy", j.toString(), "locked", "again", "private", "", new JSONObject().put("to", "").put("making", stops).toString() }, null);
        if (!"root".equals(System.getProperty("user.name"))) check("a copy that stops after a locked folder: nothing of it left (" + refused + ")", "denied".equals(refused.optString("code")) && !refused.has(SiteFilesWorker.LEFT_BEHIND)
                && !Files.exists(j.resolve(stops)) && !Files.exists(j.resolve("again")));
        Path twice = Files.createDirectories(j.resolve(stops).resolve("x/y"));
        write(twice.resolve("f.txt"), "f");
        chmod(twice, "r-x------");
        chmod(twice.getParent(), "---------");
        check("  folders closed one in the other: removed", SiteFilesWorker.dropMaking(j, "", stops).getBoolean("success") && !Files.exists(j.resolve(stops)));
        for (int i = 0; i < 12; i++) chmod(j.resolve("locked/in" + i), "rwx------");
        chmod(j.resolve("locked/zz.txt"), "rw-------");
        check("one file alone asked to be deleted, a folder there: refused, for a job to do it", "isDir".equals(outcome(() -> SiteFilesWorker.delete(j, "locked", true))) && Files.exists(j.resolve("locked/zz.txt"))
                && "ok".equals(outcome(() -> SiteFilesWorker.delete(j, "locked/zz.txt", true))) && !Files.exists(j.resolve("locked/zz.txt")));
        check("removed by its name, twice without harm", SiteFilesWorker.dropMaking(j, "", making).getBoolean("success") && !Files.exists(j.resolve(making))
                && SiteFilesWorker.dropMaking(j, "", making).getBoolean("success"));
        for (String bad : List.of("a", ".partial-", ".partial-0123", "../a", making + "x"))
            check("  \"" + bad + "\" is not one: refused", "usage".equals(outcome(() -> SiteFilesWorker.dropMaking(j, "", bad))) && Files.exists(j.resolve("a")));

        // Into a folder that is there: what comes out goes beside what is there, or nothing does.
        write(j.resolve("wp/themes/mine.css"), "mine");
        zipFile(j.resolve("add.zip"), StandardCharsets.UTF_8, z -> { put(z, "wp/themes/new.css", "new"); put(z, "wp/plugins/p.php", "p"); put(z, "root.txt", "r"); });
        check("into folders that are there: joined, what was in them as it was", "ok".equals(outcome(() -> SiteFilesWorker.extract(j, "add.zip", "", "", true, "")))
                && Files.readString(j.resolve("wp/themes/mine.css")).equals("mine") && Files.readString(j.resolve("wp/themes/new.css")).equals("new")
                && Files.readString(j.resolve("wp/plugins/p.php")).equals("p") && Files.readString(j.resolve("root.txt")).equals("r"));
        check("  nothing of the making left", listNames(j).stream().noneMatch(n -> n.startsWith(".partial-")));

        byte[] good = Files.readAllBytes(j.resolve("add.zip"));
        int second = find(good, new byte[] { 'P', 'K', 3, 4 }, 4);
        byte[] broken = good.clone();
        broken[second + 2] = 9;
        Files.write(j.resolve("broken.zip"), broken);
        check("damaged at its second file: refused, not opened as if it held one file", "notZip".equals(outcome(() -> SiteFilesWorker.extract(j, "broken.zip", "", "broken", true, "")))
                && !Files.exists(j.resolve("broken")));
        Files.write(j.resolve("cut.zip"), java.util.Arrays.copyOf(good, good.length - 10));
        check("  cut before its end: refused", "notZip".equals(outcome(() -> SiteFilesWorker.extract(j, "cut.zip", "", "cut", true, ""))));
        try (var z = new java.util.zip.ZipOutputStream(Files.newOutputStream(j.resolve("said.zip")))) {
            z.setComment("a comment with PK\u0005\u0006 in it");
            put(z, "a.txt", "a");
        }
        check("  one with a comment at its end: opened", "ok".equals(outcome(() -> SiteFilesWorker.extract(j, "said.zip", "", "said", true, ""))));
        try (var z = new java.util.zip.ZipOutputStream(Files.newOutputStream(j.resolve("many.zip")))) {
            for (int i = 0; i < 70000; i++) z.putNextEntry(new ZipEntry("d" + i + "/"));
        }
        try (var ch = Files.newByteChannel(j.resolve("many.zip"))) {
            long said = SiteFilesWorker.entriesSaid(ch);
            check("  more than 65535 entries: counted in the larger record (" + said + ")", said == 70000);
        }
    }

    static int find(byte[] in, byte[] what, int from) {
        for (int i = from; i <= in.length - what.length; i++)
            if (java.util.Arrays.equals(java.util.Arrays.copyOfRange(in, i, i + what.length), what)) return i;
        throw new IllegalStateException("not there");
    }

    /** The bytes of a path's last name, as the system has them. */
    static byte[] bytesOf(Path p) {
        String s = p.getFileName().toUri().getRawPath();
        s = s.substring(s.lastIndexOf('/') + 1);
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++)
            if (s.charAt(i) == '%') { b.write(Integer.parseInt(s.substring(i + 1, i + 3), 16)); i += 2; } else b.write(s.charAt(i));
        return b.toByteArray();
    }

    static void oldNames(Path root) throws Exception {
        System.out.println("\n== 2g. Names that are not UTF-8 ==");
        byte[] latin = "caff\u00e8.txt".getBytes(StandardCharsets.ISO_8859_1);
        String odd = SiteFilesWorker.named(latin);
        check("a name in Latin-1: its letters, and a character of its own for the byte that is not UTF-8", odd.equals("caff\uEFE8.txt") && SiteFilesWorker.odd(odd));
        check("  a name in UTF-8 as it is", SiteFilesWorker.named("caff\u00e8 \u6587 \uD83D\uDE00".getBytes(StandardCharsets.UTF_8)).equals("caff\u00e8 \u6587 \uD83D\uDE00"));
        check("  for people: the letters it had", SiteFilesWorker.readable(odd).equals("caff\u00e8.txt") && SiteFilesWorker.readable("a\uEF85b").equals("a_b"));
        java.util.Random random = new java.util.Random(23122026);
        boolean same = true;
        for (int i = 0; i < 3000 && same; i++) {
            byte[] b = new byte[1 + random.nextInt(40)];
            for (int k = 0; k < b.length; k++) do b[k] = (byte) (i % 3 == 0 ? random.nextInt(256) : 0x80 + random.nextInt(0x80)); while (b[k] == 0 || b[k] == '/');
            if (b[0] == '.') b[0] = 'x';
            same = java.util.Arrays.equals(bytesOf(SiteFilesWorker.pathOf(SiteFilesWorker.named(b))), b);
        }
        // A character of the range used for those bytes, written in UTF-8 itself: not taken for one of them.
        byte[] itself = "x\uEF85".getBytes(StandardCharsets.UTF_8);
        check("three thousand names of any bytes: each found again with the same bytes", same && java.util.Arrays.equals(bytesOf(SiteFilesWorker.pathOf(SiteFilesWorker.named(itself))), itself));

        Path j = Files.createDirectories(root.resolve("site/public_html")).toRealPath(), c = Files.createDirectories(root.resolve("site/copies")).toRealPath();
        Path dir = Files.createDirectories(j.resolve("old"));
        Files.writeString(dir.resolve(SiteFilesWorker.pathOf(odd)), "old text");
        check("the file is on the disk with that byte", bytesOf(Files.list(dir).findFirst().orElseThrow())[4] == (byte) 0xE8);
        JSONObject e = SiteFilesWorker.list(j, "old", true).getJSONArray("entries").getJSONObject(0);
        check("in the list, and said to be such a name (" + e.toString().replaceAll("[^\\x20-\\x7E]", "?") + ")", e.getString("name").equals(odd) && e.getBoolean("odd"));
        check("  read, saved with its copy, its permissions given, downloaded", SiteFilesWorker.read(j, "old/" + odd).getString("content").equals("old text")
                && SiteFilesWorker.save(j, "old/" + odd, "new text".getBytes(), true, c, "").has("copy") && listNames(c).get(0).startsWith("old_caff_.txt")
                && SiteFilesWorker.chmod(j, "old/" + odd, "600", false, "", "", true).getInt("changed") == 1
                && SiteFilesWorker.chunk(j, "old/" + odd, 0, "").getString("name").equals(odd));
        JSONObject all = SiteFilesWorker.copy(j, "old", "", "copy", true, "");
        check("its folder copied: with it, and the copy has the same bytes (" + all + ")", all.getInt("copied") == 2
                && java.util.Arrays.equals(bytesOf(Files.list(j.resolve("copy")).findFirst().orElseThrow()), latin));
        check("  its folder deleted: with it", "ok".equals(outcome(() -> SiteFilesWorker.delete(j, "copy"))) && !Files.exists(j.resolve("copy")));
        check("a new name is never such a one", "badName".equals(outcome(() -> SiteFilesWorker.rename(j, "old/" + odd, odd))) && SiteFilesWorker.safeName(odd) == null);
        check("  renamed to today's letters", "ok".equals(outcome(() -> SiteFilesWorker.rename(j, "old/" + odd, "caff\u00e8.txt"))) && Files.readString(dir.resolve("caff\u00e8.txt")).equals("new text"));

        // A backslash is a letter of a name on this system.
        Path back = Files.writeString(j.resolve("a\\b.txt"), "back");
        check("a name with a backslash: read, renamed", SiteFilesWorker.read(j, "a\\b.txt").getString("content").equals("back")
                && "ok".equals(outcome(() -> SiteFilesWorker.rename(j, "a\\b.txt", "ab.txt"))) && !Files.exists(back) && Files.exists(j.resolve("ab.txt")));
        check("  never a new name", SiteFilesWorker.safeName("a\\b") == null);
    }

    static JSONObject piece(Path j, Path copies, String name, String id, long offset, long total, boolean replace, byte[] data) throws Exception {
        return SiteFilesWorker.upload(j, "", name, id, offset, total, replace, data, true, copies);
    }

    static void inPieces(Path root) throws Exception {
        System.out.println("\n== 2d. A file in and out a piece at a time, the previous versions ==");
        Path jail = Files.createDirectories(root.resolve("site/public_html"));
        Path c = Files.createDirectories(root.resolve("site/filemanager_backups")).toRealPath(), j = jail.toRealPath();
        String id = "0123456789abcdef0123456789abcdef";
        byte[] first = new byte[SiteFilesWorker.MAX_CHUNK], second = "the end".getBytes();
        java.util.Arrays.fill(first, (byte) 7);
        long total = first.length + second.length;
        JSONObject one = piece(j, c, "video.bin", id, 0, total, false, first);
        check("the first piece: how far it is, and nothing in the site yet (" + one + ")", one.getLong("received") == first.length && !one.has("done")
                && listNames(j).isEmpty() && listNames(c).equals(List.of(".upload-" + id)) && mode(c.resolve(".upload-" + id)).equals("rw-r-----"));
        check("  a piece from another place, or the first one again: refused", "stale".equals(outcome(() -> piece(j, c, "video.bin", id, 5, total, false, second)))
                && "usage".equals(outcome(() -> piece(j, c, "video.bin", id, 0, total, false, first))));
        check("the last piece: the whole file in its place, 0640, nothing left behind", piece(j, c, "video.bin", id, first.length, total, false, second).getBoolean("done")
                && Files.size(j.resolve("video.bin")) == total && mode(j.resolve("video.bin")).equals("rw-r-----") && listNames(c).isEmpty());

        ByteArrayInputStream none = new ByteArrayInputStream(new byte[0]);
        JSONObject out = SiteFilesWorker.chunk(j, "video.bin", 0, "");
        JSONObject rest = SiteFilesWorker.chunk(j, "video.bin", first.length, out.getString("version"));
        check("taken away in the same pieces, the size said with the first", out.getLong("size") == total && java.util.Base64.getDecoder().decode(out.getString("data")).length == first.length
                && new String(java.util.Base64.getDecoder().decode(rest.getString("data"))).equals("the end"));
        Files.writeString(j.resolve("video.bin"), "changed");
        check("  changed between two pieces: refused, never half of one and half of the other", "stale".equals(outcome(() -> SiteFilesWorker.chunk(j, "video.bin", 3, out.getString("version")))));

        chmod(j.resolve("video.bin"), "rw-------");
        check("a name already there: refused unless it is to be replaced", "nameTaken".equals(outcome(() -> piece(j, c, "video.bin", id, 0, 3, false, "new".getBytes()))) && listNames(c).isEmpty());
        JSONObject replaced = piece(j, c, "video.bin", id, 0, 3, true, "new".getBytes());
        check("  replaced: the previous version kept, the permissions it had kept too (" + mode(j.resolve("video.bin")) + ")", replaced.has("copy")
                && Files.readString(Path.of(replaced.getString("copy"))).equals("changed") && Files.readString(j.resolve("video.bin")).equals("new") && mode(j.resolve("video.bin")).equals("rw-------"));
        if (!isRoot()) {
            chmod(j.resolve("video.bin"), "r--------");
            check("  a read-only one: refused", "readOnly".equals(outcome(() -> piece(j, c, "video.bin", id, 0, 3, true, "xxx".getBytes()))));
            chmod(j.resolve("video.bin"), "rw-------");
        }
        Path target = write(root.resolve("target.txt"), "target");
        Files.createSymbolicLink(j.resolve("link.txt"), target);
        Files.createDirectory(j.resolve("folder"));
        check("  over a link or a folder: refused, whatever is asked", "link".equals(outcome(() -> piece(j, c, "link.txt", id, 0, 1, true, "x".getBytes())))
                && "nameTaken".equals(outcome(() -> piece(j, c, "folder", id, 0, 1, true, "x".getBytes()))) && Files.readString(target).equals("target"));
        check("  an empty file is a file", piece(j, c, "empty.txt", id, 0, 0, false, new byte[0]).getBoolean("done") && Files.size(j.resolve("empty.txt")) == 0);
        check("  an id that is not one, more than it said, a bad name, too large: refused", "usage".equals(outcome(() -> piece(j, c, "x", "../../x", 0, 1, false, "x".getBytes())))
                && "usage".equals(outcome(() -> piece(j, c, "x", id, 0, 1, false, "xy".getBytes()))) && "badName".equals(outcome(() -> piece(j, c, "a/x", id, 0, 1, false, "x".getBytes())))
                && "tooLarge".equals(outcome(() -> piece(j, c, "x", id, 0, SiteFilesWorker.MAX_UPLOAD + 1, false, "x".getBytes()))));
        piece(j, c, "given-up.bin", id, 0, 10, false, "12345".getBytes());
        check("given up: what had arrived is removed", SiteFilesWorker.uploadStop(id, c).getBoolean("success") && listNames(c).stream().noneMatch(n -> n.startsWith(".upload-")));
        String old = "ffffffffffffffffffffffffffffffff";
        piece(j, c, "abandoned.bin", old, 0, 10, false, "12345".getBytes());
        Files.setLastModifiedTime(c.resolve(".upload-" + old), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - SiteFilesWorker.PART_TTL_MS - 60_000));
        piece(j, c, "next.bin", id, 0, 1, false, "x".getBytes());
        check("one nobody finished: removed a day later, when another begins", !Files.exists(c.resolve(".upload-" + old)));

        // The editor: a file changed by someone else, an old character set, the previous versions.
        write(j.resolve("page.php"), "0");
        String seen = SiteFilesWorker.read(j, "page.php").getString("version");
        Files.writeString(j.resolve("page.php"), "someone else's");
        check("saved after someone else wrote it: refused, theirs as it was", "stale".equals(outcome(() -> SiteFilesWorker.save(j, "page.php", "mine".getBytes(), true, c, seen)))
                && Files.readString(j.resolve("page.php")).equals("someone else's"));
        JSONObject again = SiteFilesWorker.save(j, "page.php", "mine".getBytes(), true, c, SiteFilesWorker.read(j, "page.php").getString("version"));
        check("  with what it is now: saved, and the answer says what it is after", again.getString("version").equals(SiteFilesWorker.read(j, "page.php").getString("version")));
        Files.write(j.resolve("old.txt"), new byte[] { 'c', 'a', 'f', (byte) 0xe9 });
        JSONObject latin = SiteFilesWorker.read(j, "old.txt");
        check("a text in ISO-8859-1 is read as what it is", latin.getString("content").equals("caf\u00e9") && latin.getString("charset").equals("iso-8859-1"));
        SiteFilesWorker.run(new String[] { "save", j.toString(), "old.txt", "", "private", c.toString(), "{\"charset\":\"iso-8859-1\"}" },
                new ByteArrayInputStream("caf\u00e9 \u00e0".getBytes(StandardCharsets.UTF_8)));
        check("  and saved back the same", java.util.Arrays.equals(Files.readAllBytes(j.resolve("old.txt")), new byte[] { 'c', 'a', 'f', (byte) 0xe9, ' ', (byte) 0xe0 }));
        JSONObject euro = SiteFilesWorker.run(new String[] { "save", j.toString(), "old.txt", "", "private", c.toString(), "{\"charset\":\"iso-8859-1\"}" },
                new ByteArrayInputStream("10 \u20ac".getBytes(StandardCharsets.UTF_8)));
        check("  a letter it does not have: refused, the file as it was", euro.optString("code").equals("charset") && Files.size(j.resolve("old.txt")) == 6);

        write(j.resolve("a/b_c.txt"), "slash");
        write(j.resolve("a_b/c.txt"), "underscore");
        SiteFilesWorker.save(j, "a/b_c.txt", "2".getBytes(), true, c, "");
        check("the previous versions of a file, never another's with a similar path", SiteFilesWorker.versions("a/b_c.txt", c).getJSONArray("versions").length() == 1
                && SiteFilesWorker.versions("a_b/c.txt", c).getJSONArray("versions").isEmpty());
        for (int i = 0; i < SiteFilesWorker.MAX_COPIES + 3; i++) {
            SiteFilesWorker.save(j, "page.php", ("v" + i).getBytes(), true, c, "");
            Thread.sleep(3);
        }
        JSONArray versions = SiteFilesWorker.versions("page.php", c).getJSONArray("versions");
        check("  the last " + SiteFilesWorker.MAX_COPIES + ", the newest first", versions.length() == SiteFilesWorker.MAX_COPIES
                && versions.getJSONObject(0).getLong("time") > versions.getJSONObject(1).getLong("time")
                && SiteFilesWorker.readVersion("page.php", versions.getJSONObject(0).getLong("time"), c).getString("content").equals("v" + (SiteFilesWorker.MAX_COPIES + 1)));
        check("  one that is not there, through the command line too: refused", "noItem".equals(outcome(() -> SiteFilesWorker.readVersion("page.php", 1234567890123L, c)))
                && "noItem".equals(SiteFilesWorker.run(new String[] { "read_version", j.toString(), "page.php", "", "private", c.toString(), "{\"time\":1234567890123}" }, none).optString("code")));
    }

    /** Since 23/12/2026: what is saved, copied or taken out of an archive is there whole, or not at all. */
    static void wholeOrNot(Path root) throws Exception {
        System.out.println("\n== 2e. Whole or not at all ==");
        Path j = Files.createDirectories(root.resolve("site/public_html")).toRealPath(), c = Files.createDirectories(root.resolve("site/copies")).toRealPath();
        Path f = write(j.resolve("page.php"), "before");
        chmod(f, "rw-------");
        Object was = Files.readAttributes(f, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        try (var open = Files.newInputStream(f)) {
            SiteFilesWorker.save(j, "page.php", "after, longer".getBytes(), true, c, "");
            check("saved in one move: who was reading the file reads the one of before to its end", new String(open.readAllBytes()).equals("before"));
        }
        check("  another file in its place, with its permissions, and nothing left beside the copies", Files.readString(f).equals("after, longer")
                && !was.equals(Files.readAttributes(f, java.nio.file.attribute.BasicFileAttributes.class).fileKey()) && mode(f).equals("rw-------")
                && listNames(c).stream().noneMatch(n -> n.startsWith(".upload-")));
        check("  the group of the file, the folder's for a new one", "ok".equals(outcome(() -> SiteFilesWorker.save(j, "new.php", "n".getBytes(), true, c, "")))
                && group(j.resolve("new.php")).equals(group(j)) && group(f).equals(group(j)));
        SiteFilesWorker.save(j, "page.php", "no copies' folder".getBytes(), true, null, "");
        check("  without the copies' folder: in place", Files.readString(f).equals("no copies' folder") && mode(f).equals("rw-------"));
        if (!isRoot()) {
            Path closed = Files.createDirectories(j.resolve("closed"));
            write(closed.resolve("mine.txt"), "1");
            chmod(closed, "r-xr-x---");
            check("  in a folder closed to the site, a file it may write: in place", "ok".equals(outcome(() -> SiteFilesWorker.save(j, "closed/mine.txt", "22".getBytes(), true, c, "")))
                    && Files.readString(closed.resolve("mine.txt")).equals("22") && listNames(c).stream().noneMatch(n -> n.startsWith(".upload-")));
            chmod(closed, "rwxr-x---");
        }
        check("a reason of the system for a full disk is said as one", SiteFilesWorker.full("No space left on device") && SiteFilesWorker.full("Disc quota exceeded")
                && !SiteFilesWorker.full("Permission denied") && !SiteFilesWorker.full(null));

        // A copy that cannot be finished: deeper than the panel goes.
        Path deep = Files.createDirectories(j.resolve("deep"));
        write(deep.resolve("a.txt"), "a");
        for (int i = 0; i < SiteFilesWorker.MAX_DEPTH + 2; i++) deep = Files.createDirectory(deep.resolve("d"));
        check("a copy that fails halfway leaves nothing of itself", "tooDeep".equals(outcome(() -> SiteFilesWorker.copy(j, "deep", "", "deep-copy", true, "")))
                && !Files.exists(j.resolve("deep-copy")) && Files.exists(j.resolve("deep/a.txt")));
        for (Path p = deep; !p.equals(j); p = p.getParent()) { Files.deleteIfExists(p.resolve("a.txt")); Files.delete(p); }
    }

    static String group(Path p) throws Exception {
        return Files.readAttributes(p, java.nio.file.attribute.PosixFileAttributes.class).group().getName();
    }

    /** As root on FreeBSD: a site on a disk of its own of 4 MB, full. */
    static void diskFull(Path root) throws Exception {
        System.out.println("\n== 4b. A disk that is full ==");
        Path site = Files.createDirectories(root.resolve("site"));
        run("mount", "-t", "tmpfs", "-o", "size=4194304", "tmpfs", site.toString());
        try {
            check("a disk of 4 MB of its own", Files.getFileStore(site).type().equals("tmpfs"));
            Path j = Files.createDirectories(site.resolve("public_html")).toRealPath(), c = Files.createDirectories(site.resolve("copies")).toRealPath();
            Path f = write(j.resolve("config.php"), "<?php // the site's");
            run("chown", "nobody", f.toString());
            Files.write(site.resolve("filler"), new byte[3 * 1024 * 1024]);
            byte[] big = new byte[2 * 1024 * 1024];
            java.util.Arrays.fill(big, (byte) 'x');
            JSONObject r = SiteFilesWorker.run(new String[] { "save", j.toString(), "config.php", "", "private", c.toString(), "{}" }, new ByteArrayInputStream(big));
            check("a text there is no room for: said (" + r + "), the file as it was, nothing left", "noSpace".equals(r.optString("code"))
                    && Files.readString(f).equals("<?php // the site's") && listNames(c).stream().noneMatch(n -> n.startsWith(".upload-")));
            r = SiteFilesWorker.run(new String[] { "save", j.toString(), "config.php", "", "private", "", "{}" }, new ByteArrayInputStream(big));
            check("  the same without the copies' folder (" + r + ")", "noSpace".equals(r.optString("code")) && Files.readString(f).equals("<?php // the site's"));
            r = SiteFilesWorker.run(new String[] { "save", j.toString(), "config.php", "", "private", c.toString(), "{}" }, new ByteArrayInputStream("small".getBytes()));
            check("a small one: saved, still its owner's (" + r.optBoolean("success") + ")", r.optBoolean("success") && Files.readString(f).equals("small") && Files.getOwner(f).getName().equals("nobody"));
        } finally {
            run("umount", site.toString());
        }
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
            check("  as a job, a copy: whole, nothing of its making left", SiteFiles.call("e2e.example.net", "copy", "made.php", "copy.php", new JSONObject().put("to", ""), null).optBoolean("success")
                    && Files.getOwner(jail.resolve("copy.php")).getName().equals("nobody") && listNames(jail).stream().noneMatch(n -> n.startsWith(".partial-"))
                    && Files.deleteIfExists(jail.resolve("copy.php")));
            // The worker stopped by its limit while it copies: what it was making is removed by the same user.
            SiteFiles.Launcher real = SiteFiles.launcher;
            String[] making = { null };
            SiteFiles.launcher = (argv, env, stdin, to, timeout) -> {
                if (making[0] != null) return real.run(argv, env, stdin, to, timeout);
                making[0] = new JSONObject(argv.get(argv.size() - 1)).getString("making");
                Path half = Files.createDirectories(jail.resolve(making[0]).resolve("in"));
                Files.writeString(half.resolve("half.txt"), "half");
                run("chown", "-R", "nobody:nobody", jail.resolve(making[0]).toString());
                return new SiteFiles.Outcome(-1, new byte[0], true);
            };
            check("a copy stopped by its limit: said (timeout), and what it was making removed", "timeout".equals(SiteFiles.call("e2e.example.net", "copy", "made.php", "copy.php",
                    new JSONObject().put("to", ""), null).optString("code")) && making[0].matches("\\.partial-[0-9a-f]{32}") && !Files.exists(jail.resolve(making[0])));
            SiteFiles.launcher = real;
            check("  outside public_html: refused", "outside".equals(SiteFiles.call("e2e.example.net", "read", "../passwd", "", null).optString("code")));
            JSONObject notMine = SiteFiles.call("e2e.example.net", "chmod", "rootfile.txt", "", new JSONObject().put("mode", "600"), null);
            check("the permissions of a file of root's: refused as not the site's (" + notMine.optString("code") + ")", "notMine".equals(notMine.optString("code"))
                    && mode(jail.resolve("rootfile.txt")).equals("rw-r--r--"));
            JSONObject everything = SiteFiles.call("e2e.example.net", "chmod", "", "", new JSONObject().put("inside", true).put("files", "600").put("folders", "700"), null);
            check("  of everything in public_html: the site's own changed, root's left and counted (" + everything + ")", everything.optInt("changed") == 1 && everything.optInt("left") == 1
                    && mode(madePath).equals("rw-------") && mode(jail.resolve("rootfile.txt")).equals("rw-r--r--"));
            JSONObject in = SiteFiles.call("e2e.example.net", "upload", "", "in.txt", new JSONObject().put("id", "0123456789abcdef0123456789abcdef").put("offset", 0).put("total", 2), "in".getBytes());
            check("a file brought in through the real worker: the site user's (" + in + ")", in.optBoolean("done") && Files.getOwner(jail.resolve("in.txt")).getName().equals("nobody"));
            JSONObject over = SiteFiles.call("e2e.example.net", "upload", "", "rootfile.txt", new JSONObject().put("id", "0123456789abcdef0123456789abcdee").put("offset", 0).put("total", 2)
                    .put("replace", true), "in".getBytes());
            System.out.println("    over a file of root's: " + over + ", now of " + Files.getOwner(jail.resolve("rootfile.txt")).getName());
            // What is being made is not in the list, by the name root gave it; the same name of the site's own is.
            Path planted = Files.createDirectories(jail.resolve(".partial-" + "a".repeat(32)));
            SiteFiles.Launcher whole = SiteFiles.launcher;
            List<List<String>> lists = new ArrayList<>();
            SiteFiles.launcher = (argv, env, stdin, to, timeout) -> {
                if (!argv.contains("copy")) return whole.run(argv, env, stdin, to, timeout);
                String name = new JSONObject(argv.get(argv.size() - 1)).getString("making");
                Files.createDirectories(jail.resolve(name));
                List<String> shown = new ArrayList<>();
                for (String op : List.of("list", "find"))
                    SiteFiles.call("e2e.example.net", op, "", "partial-", null).getJSONArray("entries").forEach(e -> shown.add(op + " " + ((JSONObject) e).getString("name")));
                lists.add(shown);
                Files.delete(jail.resolve(name));
                return new SiteFiles.Outcome(0, "{\"success\":true}".getBytes(), false);
            };
            SiteFiles.call("e2e.example.net", "copy", "made.php", "copy2.php", new JSONObject().put("to", ""), null);
            SiteFiles.launcher = whole;
            List<String> partial = lists.get(0).stream().filter(n -> n.contains(".partial-")).toList();
            check("while a copy is made: not in the list nor found, one of the same shape planted by the site is (" + partial + ")",
                    partial.equals(List.of("list " + planted.getFileName(), "find " + planted.getFileName())));
            Files.delete(planted);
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
            check("  nothing half made beside it", listNames(folder).equals(List.of("e2e_example_net.zip")));
            check("  the same name again: refused, the first archive as it was", "exists".equals(SiteFiles.zip("e2e.example.net", archive).optString("code"))
                    && Files.size(archive) > 0);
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
        // A copy being made: hidden, in the list only once whole (HalfMade).
        Path whole = backups.resolve("shop_example_net_20261223_190000.zip");
        write(HalfMade.start(whole), "half");
        check("a copy being made: not at its place, in a folder of its owner alone", !Files.exists(whole) && mode(HalfMade.folder(whole)).equals("rwx------")
                && HalfMade.folder(whole).getFileName().toString().startsWith("."));
        boolean twice = false;
        try { HalfMade.start(whole); } catch (java.nio.file.FileAlreadyExistsException e) { twice = true; }
        check("  the same copy asked again meanwhile: refused, the first one not touched", twice && Files.exists(HalfMade.folder(whole).resolve(whole.getFileName())));
        Files.createSymbolicLink(HalfMade.folder(whole).resolve("link"), target);
        check("  a start after a power cut: removed, a link in it never followed", HalfMade.clean(backups) == 1 && !Files.exists(HalfMade.folder(whole))
                && Files.exists(target) && Files.exists(zip) && HalfMade.clean(backups) == 0);
        write(HalfMade.start(whole), "all of it");
        HalfMade.done(whole);
        check("  whole: at its place, nothing else left", Files.readString(whole).equals("all of it") && !Files.exists(HalfMade.folder(whole)));
        write(HalfMade.start(whole), "half again");
        HalfMade.drop(whole);
        check("  stopped: nothing of it, the copy of before as it was", Files.readString(whole).equals("all of it") && !Files.exists(HalfMade.folder(whole)));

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
                        && siteOps.split("SiteFiles\\.call\\(", -1).length - 1 == 4);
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
        check("the site backup: SiteFiles.zip, a job outside the handlers' lock, no zip of root's", backups.contains("SSLWebServer.unlocked(() -> org.daemoxcp.web.system.FileJobs.run(domain, admin, org.daemoxcp.web.system.FileJobs.BACKUP, () -> {")
                && backups.contains("= org.daemoxcp.web.system.SiteFiles.zip(domain, zipPath);")
                && !backups.contains("new ProcessBuilder(\"zip\""));
        String dump = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/MysqlBackup.java"));
        check("a dump is born 0600, before mysqldump writes in it", dump.indexOf("SiteFiles.FILE_0600") > 0
                && dump.indexOf("SiteFiles.FILE_0600") < dump.indexOf("Files.newBufferedWriter(file"));
        String main = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        check("every start makes the folders of the sites' copies private", main.contains("SiteFiles.privateFoldersAtBoot();"));
    }
}
