package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * JailFiles (PHP-JAILS.md stage 4): a jail's files as the server's root reads and writes them, never through a link.
 * A fake jail with a jail root's tricks against a fake server file: the file itself a link, a folder on the way a link,
 * a link where a new file goes, a link removed, permissions asked of a link and of someone else's file, a path that
 * leaves the jail. Each time the server's file must stay as it was, and nothing of the server's be read.
 *
 * Run as root on the FreeBSD machine (chown to another user, and SecureDirectoryStream as FreeBSD's JDK has it).
 */
public class JailFilesTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String perms(Path p) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    static boolean refused(IoAction a) {
        try {
            a.run();
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    interface IoAction { void run() throws IOException; }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("jailfiles");
        try {
            Path jail = Files.createDirectories(root.resolve("jail"));
            Path etc = Files.createDirectories(jail.resolve("usr/local/etc"));
            Path secret = Files.writeString(root.resolve("master.passwd"), "root:$6$secret:0:0::0:0:Charlie &:/root:/bin/sh\n");
            Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("rw-------"));
            Path hostEtc = Files.createDirectories(root.resolve("host-etc"));
            Files.writeString(hostEtc.resolve("php.ini"), "host's php.ini\n");

            System.out.println("== 1. Plain files ==");
            Path ini = Files.writeString(etc.resolve("php.ini"), "memory_limit = 256M\n");
            Files.setPosixFilePermissions(ini, PosixFilePermissions.fromString("rw-r--r--"));
            check("read", JailFiles.read(jail, ini).equals("memory_limit = 256M\n") && JailFiles.isFile(jail, ini));
            JailFiles.replace(jail, ini, "memory_limit = 512M\n", null);
            check("replaced, its permissions kept (" + perms(ini) + "), no temporary file left",
                    Files.readString(ini).equals("memory_limit = 512M\n") && perms(ini).equals("rw-r--r--")
                            && Files.list(etc).noneMatch(p -> p.getFileName().toString().endsWith(".new")));
            JailFiles.replace(jail, etc.resolve("new.ini"), "x=1\n", null);
            check("a new one rw-r--r-- whatever the umask: " + perms(etc.resolve("new.ini")), perms(etc.resolve("new.ini")).equals("rw-r--r--"));
            check("created only when absent", JailFiles.createNew(jail, etc.resolve("copy"), "a\n", "rw-------") && perms(etc.resolve("copy")).equals("rw-------")
                    && !JailFiles.createNew(jail, etc.resolve("copy"), "b\n", "rw-------") && Files.readString(etc.resolve("copy")).equals("a\n"));
            List<JailFiles.Entry> l = JailFiles.list(jail, etc, n -> true);
            check("listed: " + l.size() + " entries", l.size() == 3 && l.stream().allMatch(JailFiles.Entry::file));

            System.out.println("\n== 2. A link where the file is ==");
            Path link = etc.resolve("evil.ini");
            Files.createSymbolicLink(link, secret);
            check("read refused, nothing of the server's file", refused(() -> JailFiles.read(jail, link)) && !JailFiles.isFile(jail, link));
            JailFiles.replace(jail, link, "overwritten\n", "rw-r--r--");
            check("replaced: the link becomes a file of the jail's, the server's file untouched",
                    !Files.isSymbolicLink(link) && Files.readString(link).equals("overwritten\n")
                            && Files.readString(secret).startsWith("root:$6$secret") && perms(secret).equals("rw-------"));
            Path link2 = etc.resolve("evil2.ini");
            Files.createSymbolicLink(link2, secret);
            check("a new file where a link is: not made, the server's file untouched",
                    !JailFiles.createNew(jail, link2, "x\n", "rw-r--r--") && Files.readString(secret).startsWith("root:$6$secret"));
            check("permissions asked of a link: left alone, the server's file still rw-------",
                    !JailFiles.permissions(jail, link2, "rw-r--r--") && perms(secret).equals("rw-------"));
            check("a link removed: the link, not the server's file", JailFiles.delete(jail, link2) && !Files.exists(link2, LinkOption.NOFOLLOW_LINKS) && Files.exists(secret));
            Path link3 = etc.resolve("evil3.ini");
            Files.createSymbolicLink(link3, secret);
            check("listed as neither file nor folder", JailFiles.list(jail, etc, n -> n.equals("evil3.ini")).stream().noneMatch(e -> e.file() || e.folder()));

            System.out.println("\n== 3. A link on the way ==");
            Files.move(etc, jail.resolve("usr/local/etc-real"));
            Files.createSymbolicLink(etc, hostEtc);
            Path through = etc.resolve("php.ini");
            check("read through a folder that is a link: refused", refused(() -> JailFiles.read(jail, through)));
            check("replaced through it: refused, the server's folder untouched",
                    refused(() -> JailFiles.replace(jail, through, "evil\n", null)) && Files.readString(hostEtc.resolve("php.ini")).equals("host's php.ini\n")
                            && Files.list(hostEtc).count() == 1);
            check("a new file through it: refused", refused(() -> JailFiles.createNew(jail, etc.resolve("x"), "x\n", "rw-r--r--")) && !Files.exists(hostEtc.resolve("x")));
            check("removed through it: refused", refused(() -> JailFiles.delete(jail, through)) && Files.exists(hostEtc.resolve("php.ini")));
            check("permissions through it: refused", refused(() -> JailFiles.permissions(jail, through, "rwxrwxrwx")));
            check("listed through it: refused", refused(() -> JailFiles.list(jail, etc, n -> true)));
            Files.delete(etc);
            Files.move(jail.resolve("usr/local/etc-real"), etc);

            System.out.println("\n== 4. Paths and owners ==");
            check("a path with .. refused", refused(() -> JailFiles.read(jail, jail.resolve("usr/../../master.passwd"))));
            check("a path outside the jail refused", refused(() -> JailFiles.read(jail, secret)));
            Path other = Files.writeString(etc.resolve("others.ini"), "x\n");
            Files.setPosixFilePermissions(other, PosixFilePermissions.fromString("rw-------"));
            Files.setOwner(other, other.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("nobody"));
            check("someone else's file: its permissions left alone", !JailFiles.permissions(jail, other, "rw-r--r--") && perms(other).equals("rw-------"));
            Path mine = Files.writeString(etc.resolve("mine.ini"), "x\n");
            Files.setPosixFilePermissions(mine, PosixFilePermissions.fromString("rw-------"));
            check("root's file: made readable, and the second time nothing", JailFiles.permissions(jail, mine, "rw-r--r--")
                    && perms(mine).equals("rw-r--r--") && !JailFiles.permissions(jail, mine, "rw-r--r--"));
            check("a folder read as a file: refused", refused(() -> JailFiles.read(jail, jail.resolve("usr/local"))));
            boolean quiet;
            try {
                quiet = !JailFiles.permissions(jail, jail.resolve("usr/local/nothere/php.ini"), "rw-r--r--") && !JailFiles.isFile(jail, jail.resolve("usr/local/nothere/x"));
            } catch (IOException e) {
                quiet = false;
            }
            check("a folder not there yet (a jail just extracted, its packages to come): \"not there\", no error", quiet);
        } finally {
            try (Stream<Path> s = Files.walk(root)) {
                for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
            }
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
