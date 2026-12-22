package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A user's and a group's id by name, asked to the system every time and never remembered by the process (NativeFiles.uid,
 * NativeFiles.gid). Until 06/12/2026 they came from uid_from_user and gid_from_group, which keep every answer for the life
 * of the process (pwcache(3)), a name not found too. Measured on the VM in the flows of VHOST-OVERHAUL.md stage 5: a site
 * deleted and made again with the same name got its user back with a new uid, the panel still held the old one, and the
 * kept files of the site went to the user of the site that had been given the old uid.
 *
 * For real on the test VM as root, with a user of its own made and removed by this test (a name with a random end, uids
 * picked among the free ones, never a user of the system):
 *
 *  1. a name asked before it exists is -1, and once made it is found (not the "not found" of before);
 *  2. the site's story, with a name asked first when it exists: removed, it is -1 again (not the uid it had); made again
 *     with another uid, the new one, its group too; and SafeTree.tree with that owner gives a kept file the new uid, not
 *     the old one (what SiteUser.systemFiles runs on the kept folder of a site made again);
 *  3. root, wheel and nobody as they are; a name that is not there -1.
 *
 * Root on FreeBSD only (elsewhere it says SKIPPED). From a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.NativeIdsTest
 */
public class NativeIdsTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final boolean ROOT = "root".equals(System.getProperty("user.name"));
    static final boolean FREEBSD = System.getProperty("os.name", "").toLowerCase().contains("freebsd");

    static String run(String... command) throws Exception {
        return Shell.run(Duration.ofSeconds(30), command).output();
    }

    static boolean ok(String... command) throws Exception {
        return Shell.run(Duration.ofSeconds(30), command).exitCode() == 0;
    }

    /** A uid and gid free on the system, from 61000 up, different from the one given. */
    static int free(int not) throws Exception {
        for (int id = 61000; id < 62000; id++)
            if (id != not && !ok("/usr/sbin/pw", "usershow", "-u", String.valueOf(id)) && !ok("/usr/sbin/pw", "groupshow", "-g", String.valueOf(id)))
                return id;
        throw new IllegalStateException("no free uid between 61000 and 62000");
    }

    static void make(String name, int id) throws Exception {
        String out = run("/usr/sbin/pw", "groupadd", "-n", name, "-g", String.valueOf(id));
        out += run("/usr/sbin/pw", "useradd", "-n", name, "-u", String.valueOf(id), "-g", name, "-c", "NativeIdsTest",
                "-d", "/nonexistent", "-s", "/usr/sbin/nologin", "-w", "no");
        if (!ok("/usr/sbin/pw", "usershow", "-n", name)) throw new IllegalStateException("pw did not make " + name + ": " + out);
    }

    static void remove(String name) throws Exception {
        if (ok("/usr/sbin/pw", "usershow", "-n", name)) run("/usr/sbin/pw", "userdel", "-n", name);
        if (ok("/usr/sbin/pw", "groupshow", "-n", name)) run("/usr/sbin/pw", "groupdel", "-n", name);
    }

    public static void main(String[] args) throws Exception {
        if (!(ROOT && FREEBSD)) {
            System.out.println("SKIPPED: root on FreeBSD only");
            return;
        }
        String end = Integer.toString(ThreadLocalRandom.current().nextInt(36 * 36 * 36 * 36, 36 * 36 * 36 * 36 * 36), 36);
        String early = "ntest_ids_a" + end, site = "ntest_ids_b" + end;
        Path folder = Files.createTempDirectory(Path.of("/var/tmp"), "native-ids.");
        try {
            System.out.println("== A name asked before it exists, then made (" + early + ")");
            check("not there yet: -1 (" + NativeFiles.uid(early) + ", group " + NativeFiles.gid(early) + ")",
                    NativeFiles.uid(early) == -1 && NativeFiles.gid(early) == -1);
            int id = free(-1);
            make(early, id);
            check(early + " made with uid " + id + ": found (" + NativeFiles.uid(early) + "), its group too (" + NativeFiles.gid(early) + ")",
                    NativeFiles.uid(early) == id && NativeFiles.gid(early) == id);
            remove(early);

            System.out.println("\n== A site's user: found, removed, then made again with another uid (" + site + ")");
            int first = free(-1);
            make(site, first);
            check(site + " made with uid " + first + ": found (" + NativeFiles.uid(site) + "), its group too (" + NativeFiles.gid(site) + ")",
                    NativeFiles.uid(site) == first && NativeFiles.gid(site) == first);
            Path html = Files.createDirectory(folder.resolve("public_html"));
            Path kept = Files.writeString(html.resolve("keep.txt"), "keep");
            run("/usr/sbin/chown", "-R", first + ":" + first, html.toString());
            remove(site);
            check("removed: -1 again, not " + first + " (" + NativeFiles.uid(site) + ", group " + NativeFiles.gid(site) + ")",
                    NativeFiles.uid(site) == -1 && NativeFiles.gid(site) == -1);
            int second = free(first);
            make(site, second);
            check("made again with uid " + second + ": the new one (" + NativeFiles.uid(site) + "), its group too (" + NativeFiles.gid(site) + ")",
                    NativeFiles.uid(site) == second && NativeFiles.gid(site) == second);
            String given;
            boolean done;
            try {
                SafeTree.Result r = SafeTree.tree(folder, List.of("public_html"), site + ":" + site, "u+rwX,g+rX,g-w,o-rwx");
                int uid = (Integer) Files.getAttribute(kept, "unix:uid", LinkOption.NOFOLLOW_LINKS);
                int gid = (Integer) Files.getAttribute(kept, "unix:gid", LinkOption.NOFOLLOW_LINKS);
                given = uid + ":" + gid + (r.ok() ? "" : ", " + r.errorText());
                done = r.ok() && uid == second && gid == second;
            } catch (RuntimeException e) {
                given = "not given: " + e;
                done = false;
            }
            check("its kept file given to it: now " + given + ", the new " + second + ", never the old " + first, done);

            System.out.println("\n== The system's own names");
            check("root 0, wheel 0, nobody 65534, a name not there -1 (" + NativeFiles.uid("root") + ", " + NativeFiles.gid("wheel")
                    + ", " + NativeFiles.uid("nobody") + ", " + NativeFiles.uid(site + "x") + ")",
                    NativeFiles.uid("root") == 0 && NativeFiles.gid("wheel") == 0 && NativeFiles.uid("nobody") == 65534
                    && NativeFiles.uid(site + "x") == -1);
        } finally {
            remove(early);
            remove(site);
            run("/bin/rm", "-rf", folder.toString());
            check("afterwards: no user nor group of this test left, the folder gone",
                    !ok("/usr/sbin/pw", "usershow", "-n", early) && !ok("/usr/sbin/pw", "groupshow", "-n", early)
                    && !ok("/usr/sbin/pw", "usershow", "-n", site) && !ok("/usr/sbin/pw", "groupshow", "-n", site) && !Files.exists(folder));
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
