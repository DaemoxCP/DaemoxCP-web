package org.daemoxcp.web.system;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A write or a job stopped halfway (a kill, a power cut) leaves nothing behind for good. DaemoxCP Mail found on its VM a
 * root file's unfinished copy of the day before (#368): the copy has the text the file was meant to have and its
 * permissions, so a secret's old value stays beside the new one. The web panel had the same in every writer that makes a
 * new file of a random name next to the file (AtomicReplace, JailFiles, the Kafka files) and in the work folders of its
 * jobs: the MySQL option files with a password, a site's new ACME key, a Kafka backup, the copy of a whole database an
 * SQL import reads, the panel's own certificate key, pf's syntax test.
 *
 *  1. AtomicReplace: the next write of a file removes its copies older than ten minutes, real files with its exact
 *     name only; a write in progress (younger), links, folders, other files' copies and look-alike names stay.
 *  2. A write that fails (an IOException, a RuntimeException) leaves no copy.
 *  3. Copies in use (an SQL import reads its own for hours) stay whatever their age.
 *  4. JailFiles: the same inside a jail, through the opened folder.
 *  5. Work folders: removed with what is in them, never following a link (in a folder or in its place), only this
 *     process's own (the MySQL option files are made in /tmp); a younger one stays; MysqlOptionFile.of removes them.
 *  6. In the sources: every temporary file or folder of the panel is made right after its leftovers are removed.
 *
 * On the VM as root (a folder of another user is part of it), from the project root:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.UnfinishedCopiesTest
 */
public class UnfinishedCopiesTest {

    static int failed = 0;
    static Path T;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The file's own times set this long ago, a link's own (not its target's) too: touch -h. */
    static void age(Path p, Duration ago) throws Exception {
        Instant t = Instant.now().minus(ago);
        if (Files.isSymbolicLink(p)) {
            String stamp = DateTimeFormatter.ofPattern("yyyyMMddHHmm.ss").withZone(ZoneId.systemDefault()).format(t);
            Process pr = new ProcessBuilder("touch", "-h", "-t", stamp, p.toString()).redirectErrorStream(true).start();
            pr.getInputStream().readAllBytes();
            pr.waitFor();
        } else {
            Files.setLastModifiedTime(p, FileTime.from(t));
        }
    }

    static Path file(Path p, String text, Duration ago) throws Exception {
        Files.writeString(p, text, StandardCharsets.UTF_8);
        age(p, ago);
        return p;
    }

    static boolean there(Path p) {
        return Files.exists(p, LinkOption.NOFOLLOW_LINKS);
    }

    static Set<String> names(Path dir) throws Exception {
        Set<String> out = new TreeSet<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.forEach(p -> out.add(p.getFileName().toString()));
        }
        return out;
    }

    static final Duration OLD = Duration.ofMinutes(11), DAY = Duration.ofDays(1), YOUNG = Duration.ofMinutes(1);

    public static void main(String[] args) throws Exception {
        if (!"root".equals(System.getProperty("user.name"))) {
            System.out.println("This test needs root (a folder of another user is part of it): run it on the VM.");
            System.exit(2);
        }
        T = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "unfinished-copies-");
        try {
            atomicReplace();
            failures();
            inUse();
            jailFiles();
            workFolders();
            sources();
        } finally {
            try (Stream<Path> s = Files.walk(T)) {
                for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void atomicReplace() throws Exception {
        System.out.println("== 1. AtomicReplace: the next write removes its old copies ==");
        Path d = Files.createDirectory(T.resolve("etc"));
        Path target = file(d.resolve("f.conf"), "old\n", YOUNG);
        Path outside = file(T.resolve("outside.txt"), "outside\n", OLD);
        Path old1 = file(d.resolve(".f.conf.1234567890.new"), "a copy\n", OLD);
        Path old2 = file(d.resolve(".f.conf.18446744073709551615.new"), "a copy\n", DAY);
        Path young = file(d.resolve(".f.conf.555.new"), "a write in progress\n", YOUNG);
        Path link = Files.createSymbolicLink(d.resolve(".f.conf.666.new"), outside);
        age(link, OLD);
        Path folder = Files.createDirectory(d.resolve(".f.conf.777.new"));
        age(folder, OLD);
        List<Path> others = new ArrayList<>();
        for (String n : new String[] {".g.conf.123.new", ".f.conf.12a.new", ".f.conf.123.new.bak", "f.conf.123.new",
                ".f.conf.123456789012345678901.new", ".F.conf.123.new", ".f.conf..new", ".f.conf.123.tmp"})
            others.add(file(d.resolve(n), "not a copy of f.conf's writes\n", DAY));
        AtomicReplace.text(target, "new\n", "rw-r-----");
        check("the file written, with its permissions", "new\n".equals(Files.readString(target))
                && "rw-r-----".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(target))));
        check("its copies of 11 minutes and of a day ago removed (10 and 20 digits)", !there(old1) && !there(old2));
        check("a copy of a minute ago stays (a write in progress)", there(young));
        check("a link with a copy's name stays, and what it points to", Files.isSymbolicLink(link) && "outside\n".equals(Files.readString(outside)));
        check("a folder with a copy's name stays", Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS));
        check("another file's copies and look-alike names stay " + others.stream().filter(p -> !there(p)).toList(),
                others.stream().allMatch(UnfinishedCopiesTest::there));
        Pattern copy = AtomicReplace.leftovers("f.conf");
        // Of the real files with a copy's name, only the young one: this write's own new file was moved, not left (the
        // link and the folder with a copy's name stay, checked above).
        check("no copy of this write left beside the file " + names(d),
                names(d).stream().filter(n -> copy.matcher(n).matches() && Files.isRegularFile(d.resolve(n), LinkOption.NOFOLLOW_LINKS))
                        .toList().equals(List.of(".f.conf.555.new")));
    }

    static void failures() throws Exception {
        System.out.println("\n== 2. A write that fails leaves no copy ==");
        Path d = Files.createDirectory(T.resolve("fail"));
        Path target = file(d.resolve("g.conf"), "old\n", YOUNG);
        Set<String> before = names(d);
        boolean threw = false;
        try {
            AtomicReplace.text(target, "new\n", "not permissions");
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check("a RuntimeException (wrong permissions, after the text is written): the file as it was, no copy " + names(d),
                threw && "old\n".equals(Files.readString(target)) && names(d).equals(before));
        Path busy = Files.createDirectory(d.resolve("busy.conf"));
        Files.writeString(busy.resolve("inside"), "x");
        before = names(d);
        threw = false;
        try {
            AtomicReplace.text(busy, "new\n", "rw-r--r--");
        } catch (java.io.IOException e) {
            threw = true;
        }
        check("an IOException (the target a folder that is not empty): no copy " + names(d), threw && names(d).equals(before));
    }

    static void inUse() throws Exception {
        System.out.println("\n== 3. Copies in use stay ==");
        Path d = Files.createDirectory(T.resolve("sql"));
        Pattern cleaned = Pattern.compile("sql_import_cleaned_[0-9]{1,20}\\.sql");
        Path gone = file(d.resolve("sql_import_cleaned_111.sql"), "a database\n", DAY);
        Path read = file(d.resolve("sql_import_cleaned_222.sql"), "a database being imported\n", DAY);
        int n = AtomicReplace.removeLeftovers(d, cleaned, Instant.now(), Set.of(read.toAbsolutePath()));
        check("the old copy of a stopped import removed, the one an import reads stays (" + n + " removed)",
                n == 1 && !there(gone) && there(read));
    }

    static void jailFiles() throws Exception {
        System.out.println("\n== 4. JailFiles: the same inside a jail ==");
        Path root = Files.createDirectory(T.resolve("jail"));
        Path etc = Files.createDirectories(root.resolve("usr/local/etc"));
        Path target = file(etc.resolve("x.conf"), "old\n", YOUNG);
        Path outside = file(T.resolve("jail-outside.txt"), "outside\n", OLD);
        Path old = file(etc.resolve(".x.conf.0123456789abcdef.new"), "a copy\n", OLD);
        Path young = file(etc.resolve(".x.conf.fedcba9876543210.new"), "a write in progress\n", YOUNG);
        Path short15 = file(etc.resolve(".x.conf.0123456789abcde.new"), "not a copy\n", DAY);
        Path upper = file(etc.resolve(".x.conf.0123456789ABCDEF.new"), "not a copy\n", DAY);
        Path link = Files.createSymbolicLink(etc.resolve(".x.conf.1111111111111111.new"), outside);
        age(link, OLD);
        Path folder = Files.createDirectory(etc.resolve(".x.conf.2222222222222222.new"));
        age(folder, OLD);
        JailFiles.replace(root, target, "new\n", null);
        check("the file written", "new\n".equals(Files.readString(target)));
        check("its copy of 11 minutes ago removed", !there(old));
        check("a younger copy, 15 digits, capitals, a link and a folder stay",
                there(young) && there(short15) && there(upper) && Files.isSymbolicLink(link) && Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)
                && "outside\n".equals(Files.readString(outside)));
    }

    static Path workFolder(Path base, String name, Duration ago) throws Exception {
        Path f = Files.createDirectory(base.resolve(name));
        file(f.resolve("client.cnf"), "[client]\npassword=\"secret\"\n", ago);
        age(f, ago);
        return f;
    }

    static void workFolders() throws Exception {
        System.out.println("\n== 5. Work folders: removed whole, never through a link, only this process's own ==");
        Path base = Files.createDirectory(T.resolve("tmp"));
        Pattern names = MysqlOptionFile.LEFTOVERS;
        Path secret = file(T.resolve("secret.txt"), "not the panel's to remove\n", DAY);
        Path victim = Files.createDirectory(T.resolve("victim"));
        Path victimFile = file(victim.resolve("data"), "keep\n", DAY);

        Path old = workFolder(base, "mysql-option-111", OLD);
        Path young = workFolder(base, "mysql-option-222", YOUNG);
        // A link in place of the file, and a folder in it with a file and a link to a folder.
        Path inner = Files.createDirectory(base.resolve("mysql-option-333"));
        Files.createSymbolicLink(inner.resolve("client.cnf"), secret);
        Path sub = Files.createDirectory(inner.resolve("sub"));
        file(sub.resolve("left.txt"), "x", OLD);
        Files.createSymbolicLink(sub.resolve("to-victim"), victim);
        age(sub, OLD);
        age(inner, OLD);
        // A link in place of the folder.
        Path linkFolder = Files.createSymbolicLink(base.resolve("mysql-option-444"), victim);
        age(linkFolder, OLD);
        // Another user's folder.
        Path foreign = workFolder(base, "mysql-option-555", OLD);
        var nobody = base.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("nobody");
        Files.setOwner(foreign.resolve("client.cnf"), nobody);
        Files.setOwner(foreign, nobody);
        age(foreign, OLD);
        Path plainFile = file(base.resolve("mysql-option-666"), "a file", OLD);
        Path other = workFolder(base, "mysql-optional-777", OLD);
        // Deeper than FOLDER_DEPTH: what is below stays, so the folder does too.
        Path deep = Files.createDirectory(base.resolve("mysql-option-888"));
        Path p = deep;
        for (int i = 0; i < AtomicReplace.FOLDER_DEPTH + 2; i++) p = Files.createDirectory(p.resolve("d" + i));
        file(p.resolve("bottom.txt"), "x", OLD);
        age(deep, OLD);

        int n = AtomicReplace.removeLeftoverFolders(base, names, Instant.now());
        check("an old folder of its own removed with its file", !there(old));
        check("a younger one stays (a job running)", there(young.resolve("client.cnf")));
        check("a folder with links in it removed, and nothing where the links pointed",
                !there(inner) && "not the panel's to remove\n".equals(Files.readString(secret)) && "keep\n".equals(Files.readString(victimFile)));
        check("a link in place of a folder stays, and the folder it points to is untouched",
                Files.isSymbolicLink(linkFolder) && "keep\n".equals(Files.readString(victimFile)));
        check("another user's folder stays", there(foreign.resolve("client.cnf")));
        check("a file with the name and a folder of another name stay", there(plainFile) && there(other.resolve("client.cnf")));
        check("a folder deeper than " + AtomicReplace.FOLDER_DEPTH + " levels stays (its bottom never reached)", there(deep) && there(p.resolve("bottom.txt")));
        check("two removed, the old one of its own and the one with links (" + n + ")", n == 2);

        Path ofBase = Files.createDirectory(T.resolve("of"));
        Path left = workFolder(ofBase, "mysql-option-999", DAY);
        Path saved = MysqlOptionFile.base;
        MysqlOptionFile.base = ofBase;
        try (MysqlOptionFile o = MysqlOptionFile.of("pw")) {
            check("MysqlOptionFile.of removes a stopped one's folder, and makes its own", !there(left) && there(o.file()));
        } finally {
            MysqlOptionFile.base = saved;
        }
        check("its own folder removed at close " + names(ofBase), names(ofBase).isEmpty());
    }

    /** The method around position at: from the last declaration line before it ("  static"/"  public"/"  private"). */
    static String before(String src, int at, int lines) {
        int start = at;
        for (int i = 0; i < lines && start > 0; i++) start = src.lastIndexOf('\n', start - 1);
        return src.substring(Math.max(0, start), at);
    }

    static void sources() throws Exception {
        System.out.println("\n== 6. In the sources: every temporary file or folder made after its leftovers are removed ==");
        Pattern make = Pattern.compile("Files\\.createTemp(File|Directory)\\(");
        List<String> without = new ArrayList<>();
        int count = 0;
        try (Stream<Path> s = Files.walk(Path.of("src/main/java"))) {
            for (Path f : s.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                String src = Files.readString(f);
                for (Matcher m = make.matcher(src); m.find(); ) {
                    count++;
                    String where = f.getFileName() + ":" + (src.substring(0, m.start()).split("\n", -1).length);
                    if (!before(src, m.start(), 12).contains("removeLeftover")) without.add(where);
                }
            }
        }
        check(count + " temporary files and folders made in the panel (8 on 17/12/2026)", count >= 8);
        check("each right after its leftovers are removed (removeLeftovers, removeLeftoverFolders) " + without, without.isEmpty());
        List<String> shells = new ArrayList<>();
        try (Stream<Path> s = Files.walk(Path.of("src/main/java"))) {
            for (Path f : s.filter(x -> x.toString().endsWith(".java")).sorted().toList())
                for (String l : Files.readAllLines(f))
                    if (l.contains("mktemp") && !l.strip().startsWith("*") && !l.strip().startsWith("/") && !shells.contains(f.getFileName().toString())) shells.add(f.getFileName().toString());
        }
        check("mktemp in the shell lines only where the script removes its folder however it ends " + shells,
                shells.equals(List.of("KafkaScript.java", "MysqlScript.java", "JavaUpdate.java"))
                && JavaUpdate.FETCH.contains("trap 'rm -rf \"$t\"' EXIT; trap 'exit 1' HUP INT TERM; ") && JavaUpdate.FETCH.startsWith("find /var/tmp -maxdepth 1 -type d -user root "));
        check("PackagePlan removes the copies interrupted simulations left before it makes its own",
                Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/PackagePlan.java")).contains("AtomicReplace.removeLeftoverFolders(COPIES, COPY_NAMES, "));
        String jail = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/JailFiles.java"));
        int r = jail.indexOf("public static void replace(");
        int n = jail.indexOf(".new\")", r);
        check("JailFiles.replace removes its leftovers before it makes its new file",
                r > 0 && n > 0 && jail.substring(r, n).contains("removeLeftovers(d, "));
    }
}
