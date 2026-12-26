package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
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
import java.util.stream.Stream;

/**
 * The race the security review of 01/12/2026 found (F1, F3, F4, F33, F48), for real on the test VM as root: a site's
 * user swaps a folder of its own public_html for a link to a folder of root's, over and over, while root gives the
 * site's tree an owner and a mode. The folder of root's ("vault") is a temporary folder of this test, never a system
 * one.
 *
 *  1. control: what the panel ran until 01/12/2026, find(1) handing full paths to chown -h. The swapping user must win
 *     at least once (a vault file becomes the user's), or the bench was not hostile enough to judge anything and the
 *     test fails saying so;
 *  2. SafeTree.tree, owner and mode, for as many rounds and at least as long as the control needed: the vault never
 *     touched;
 *  3. SiteUser.systemFiles (isolation and "Fix permissions" of an isolated site) on a site whose tmp/ and logs/ are
 *     links to the vault and whose ssl/ is a link too (SiteKeys): nothing made or changed there (F14, F22).
 *
 * Root on FreeBSD only (elsewhere it says SKIPPED). From a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SafeTreeRaceTest
 */
public class SafeTreeRaceTest {

    private static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static final boolean ROOT = "root".equals(System.getProperty("user.name"));
    static final boolean FREEBSD = System.getProperty("os.name", "").toLowerCase().contains("freebsd");
    static final String USER = "nobody";
    static final int FILES = 200;

    static String describe(Path p) throws IOException {
        PosixFileAttributes a = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }

    /** Vault files that are no longer root:wheel rw-------. */
    static List<String> touched(Path vault) throws IOException {
        List<String> out = new ArrayList<>();
        if (!describe(vault).equals("root:wheel rwx------")) out.add("vault " + describe(vault));
        try (Stream<Path> s = Files.list(vault)) {
            for (Path f : s.toList()) if (!describe(f).equals("root:wheel rw-------")) out.add(f.getFileName() + " " + describe(f));
        }
        return out;
    }

    static void putBack(Path vault) throws IOException {
        Shell.run(Duration.ofSeconds(30), "/usr/sbin/chown", "-R", "root:wheel", vault.toString());
        Shell.run(Duration.ofSeconds(30), "/bin/chmod", "700", vault.toString());
        try (Stream<Path> s = Files.list(vault)) {
            for (Path f : s.toList()) Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        }
    }

    /** The site's user swapping d (a folder with the same names as the vault) and s (a link to the vault), until stop. */
    static Process swapper(Path html, Path stop) throws IOException {
        String loop = "cd " + html + " && while [ ! -e " + stop + " ]; do mv d x; mv s d; mv d s; mv x d; done";
        return new ProcessBuilder("/usr/sbin/chroot", "-u", USER, "-g", USER, "-G", USER, "/", "/bin/sh", "-c", loop).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    public static void main(String[] args) throws Exception {
        if (!(ROOT && FREEBSD)) {
            System.out.println("SKIPPED (root on FreeBSD only)\n\nALL OK");
            return;
        }
        Path base = Files.createTempDirectory("tree-race");
        Process swap = null;
        Path stop = base.resolve("stop");
        try {
            Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwx--x--x"));
            Path site = Files.createDirectory(base.resolve("site"));
            Files.setPosixFilePermissions(site, PosixFilePermissions.fromString("rwx--x--x"));
            Path html = Files.createDirectory(site.resolve("public_html"));
            Path vault = Files.createDirectory(base.resolve("vault"));
            Files.setPosixFilePermissions(vault, PosixFilePermissions.fromString("rwx------"));
            Path d = Files.createDirectory(html.resolve("d"));
            for (int i = 0; i < FILES; i++) {
                String name = String.format("f%03d", i);
                Files.writeString(vault.resolve(name), "root's");
                Files.writeString(d.resolve(name), "the site's");
            }
            Files.createSymbolicLink(html.resolve("s"), vault);
            putBack(vault);
            Shell.run(Duration.ofSeconds(30), "/usr/sbin/chown", "-hR", USER + ":" + USER, html.toString());
            check("the bench: vault root's, the site's tree " + USER + "'s", touched(vault).isEmpty() && describe(d).startsWith(USER));

            // 1. control: the full paths of find, as until 01/12/2026.
            System.out.println("\n== 1. control: find -exec chown -h {} + ==");
            swap = swapper(html, stop);
            int controlRounds = 0;
            long controlStart = System.nanoTime();
            List<String> won = List.of();
            // Until it is redirected, up to two minutes: a cap of 2000 rounds (about 10 s on the VM) left the control
            // unredirected twice in the closing rounds of 05/12/2026, and a bench that cannot judge fails.
            while (System.nanoTime() - controlStart < 120_000_000_000L) {
                controlRounds++;
                Shell.run(Duration.ofSeconds(30), "/usr/bin/find", html.toString(), "(", "-type", "d", "-o", "-type", "l", "-o", "(",
                        "-type", "f", "-links", "1", ")", ")", "-exec", "/usr/sbin/chown", "-h", USER + ":" + USER, "{}", "+");
                won = touched(vault);
                if (!won.isEmpty()) break;
            }
            long controlMs = (System.nanoTime() - controlStart) / 1_000_000;
            check("the old way is redirected into the vault within " + controlRounds + " rounds (" + controlMs + " ms): "
                    + (won.isEmpty() ? "NOT redirected, the bench cannot judge" : won.size() + " vault entries, e.g. " + won.get(0)), !won.isEmpty());
            putBack(vault);

            // 2. SafeTree, as many rounds and at least as long.
            System.out.println("\n== 2. SafeTree.tree ==");
            int rounds = 0, errors = 0;
            long start = System.nanoTime(), least = Math.max(controlMs, 20_000) * 1_000_000L;
            List<String> hit = List.of();
            while (rounds < Math.max(controlRounds, 300) || System.nanoTime() - start < least) {
                rounds++;
                SafeTree.Result r = SafeTree.tree(base, List.of("site", "public_html"), USER + ":" + USER, "u+rwX,g+rX,g-w,o-rwx");
                if (!r.ok()) errors++;
                hit = touched(vault);
                if (!hit.isEmpty()) break;
            }
            check("SafeTree: " + rounds + " rounds in " + (System.nanoTime() - start) / 1_000_000 + " ms, the vault untouched"
                    + (hit.isEmpty() ? "" : ": " + hit), hit.isEmpty());
            System.out.println("  (" + errors + " rounds said an entry changed while it was read: expected, the swapper never rests)");
        } finally {
            Files.writeString(stop, "");
            if (swap != null && !swap.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) swap.destroyForcibly();
        }
        try {
            isolation(base);
        } finally {
            Shell.run(Duration.ofSeconds(60), "/bin/chflags", "-R", "0", base.toString());
            try (Stream<Path> s = Files.walk(base)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
        System.out.println(failures == 0 ? "\nALL OK" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    /** 3. systemFiles and SiteKeys on a site whose tmp/, logs/ and ssl/ are links to the vault. */
    static void isolation(Path base) throws Exception {
        System.out.println("\n== 3. isolation, Fix permissions, ssl/ ==");
        Path sites = Files.createDirectory(base.resolve("sites"));
        Path site = Files.createDirectory(sites.resolve("shop.example.net"));
        Path vault = base.resolve("vault");
        Files.createDirectory(site.resolve("public_html"));
        Files.createSymbolicLink(site.resolve("tmp"), vault);
        Files.createSymbolicLink(site.resolve("logs"), vault);
        Files.createSymbolicLink(site.resolve("ssl"), vault);
        // A link of another name in the site's folder: the administrator's, never the guard's to remove.
        Files.createSymbolicLink(site.resolve("backups"), vault);
        // In site_logs/ (the site's own, where its jail's root writes too): a link where cron.log goes, and one of the site's.
        Files.createDirectories(site.resolve("site_logs"));
        Files.createSymbolicLink(site.resolve("site_logs/cron.log"), vault.resolve("cron.log"));
        Files.createSymbolicLink(site.resolve("site_logs/mine"), vault);
        // The site's own entries of before (20/12/2026): FreeBSD Web Panel's PHP ran as www, and read these as www.
        var lookup = site.getFileSystem().getUserPrincipalLookupService();
        Path ownDir = Files.createDirectory(site.resolve("dbcert"));
        Path ownKey = Files.writeString(ownDir.resolve("key.pem"), "key");
        Path ownFile = Files.writeString(site.resolve("config.php"), "<?php");
        Path twoNames = Files.writeString(site.resolve("shared.txt"), "shared");
        Files.createLink(base.resolve("shared-elsewhere"), twoNames);
        for (Path q : List.of(ownDir, ownKey, ownFile, twoNames)) {
            Files.setOwner(q, lookup.lookupPrincipalByName("www"));
            Files.getFileAttributeView(q, java.nio.file.attribute.PosixFileAttributeView.class).setGroup(lookup.lookupPrincipalByGroupName("www"));
        }
        Files.setPosixFilePermissions(ownDir, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-x---"));
        Files.setPosixFilePermissions(ownKey, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        Files.setPosixFilePermissions(ownFile, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--"));
        Path rootsDir = Files.createDirectory(site.resolve("rootstuff"));
        Files.setPosixFilePermissions(rootsDir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        Path othersDir = Files.createDirectory(site.resolve("daemons"));
        Files.setOwner(othersDir, lookup.lookupPrincipalByName("daemon"));
        // A link at the site root to a folder of www's elsewhere: the link is root's, never followed.
        Path wwwElsewhere = Files.createDirectory(base.resolve("www-elsewhere"));
        Files.setOwner(wwwElsewhere, lookup.lookupPrincipalByName("www"));
        Files.createSymbolicLink(site.resolve("elsewhere"), wwwElsewhere);
        Path before = SiteUser.sites;
        SiteUser.sites = sites;
        try {
            List<String> errors = SiteUser.systemFiles(USER, site);
            check("nothing made in the vault (no php_errors.log, no cron.log): " + list(vault),
                    !Files.exists(vault.resolve("php_errors.log"), LinkOption.NOFOLLOW_LINKS) && !Files.exists(vault.resolve("cron.log"), LinkOption.NOFOLLOW_LINKS));
            check("the vault untouched: " + touched(vault), touched(vault).isEmpty());
            // SITE-JAIL-BOUNDARY.md stage 2: the site's folder is root's alone, a link with the name of one of its folders
            // is a jail's leftover (its whole folder was mounted in it): removed by the guard, the real folder made.
            check("the links where tmp, logs and ssl go removed by the guard, tmp and logs real folders now (" + errors + ")",
                    Files.isDirectory(site.resolve("tmp"), LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(site.resolve("logs"), LinkOption.NOFOLLOW_LINKS)
                            && !Files.exists(site.resolve("ssl"), LinkOption.NOFOLLOW_LINKS));
            // logs/ 751 (28/12/2026): nginx's workers, www, enter it to open the logs again after the night's rotation.
            check("  logs/ root's with its two links into site_logs/, site_logs the user's: " + describe(site.resolve("logs")) + ", " + describe(site.resolve("site_logs")),
                    describe(site.resolve("logs")).equals("root:" + USER + " rwxr-x--x") && describe(site.resolve("site_logs")).equals(USER + ":" + USER + " rwxr-x---")
                            && Files.readSymbolicLink(site.resolve("logs/php_errors.log")).toString().equals("../site_logs/php_errors.log")
                            && Files.readSymbolicLink(site.resolve("logs/cron.log")).toString().equals("../site_logs/cron.log")
                            && describe(site.resolve("site_logs/php_errors.log")).equals(USER + ":" + USER + " rw-r-----"));
            check("  in site_logs/ the link where cron.log goes removed, the log made again, its user's; the site's own link left: "
                    + describe(site.resolve("site_logs/cron.log")), Files.isRegularFile(site.resolve("site_logs/cron.log"), LinkOption.NOFOLLOW_LINKS)
                    && describe(site.resolve("site_logs/cron.log")).equals(USER + ":" + USER + " rw-r-----") && Files.isSymbolicLink(site.resolve("site_logs/mine")));
            check("  a link of another name (the administrator's) left alone, and itself untouched: " + describe(site.resolve("backups")),
                    Files.isSymbolicLink(site.resolve("backups")) && describe(site.resolve("backups")).equals("root:wheel rwxr-xr-x"));
            check("the site root root:www 751, public_html " + USER + ":www: " + describe(site) + ", " + describe(site.resolve("public_html")),
                    describe(site).equals("root:www rwxr-x--x") && describe(site.resolve("public_html")).equals(USER + ":www rwxr-x---"));
            check("a folder of www's at the site root (its own of before) given to its user as public_html, what is in it too: "
                    + describe(ownDir) + ", " + describe(ownKey), describe(ownDir).equals(USER + ":www rwxr-x---")
                    && describe(ownKey).equals(USER + ":www rw-r-----"));
            check("  a file of www's there too: " + describe(ownFile), describe(ownFile).equals(USER + ":www rw-r-----"));
            check("  a file of www's with another name somewhere: left as it is (" + describe(twoNames) + ")",
                    describe(twoNames).startsWith("www:www "));
            check("  root's folder and another user's: left as they are (" + describe(rootsDir) + ", " + describe(othersDir) + ")",
                    describe(rootsDir).equals("root:wheel rwx------") && describe(othersDir).startsWith("daemon:"));
            check("  a link to a folder of www's elsewhere: not followed, the folder still www's (" + describe(wwwElsewhere) + ")",
                    Files.isSymbolicLink(site.resolve("elsewhere")) && describe(wwwElsewhere).startsWith("www:"));
            List<String[]> again = SiteUser.ownOfBefore(USER, site);
            check("  what ownOfBefore gives: the site's own, not the panel's folders, not the link (" + again.stream().map(x -> x[0] + "=" + x[1]).toList() + ")",
                    again.size() == 2 && again.get(0)[0].equals("config.php") && again.get(0)[1].equals("entry")
                    && again.get(1)[0].equals("dbcert") && again.get(1)[1].equals("tree"));
        } finally {
            SiteUser.sites = before;
        }
        Files.createSymbolicLink(site.resolve("ssl"), vault);
        boolean refused;
        try {
            SiteKeys.secure(site);
            refused = false;
        } catch (IOException e) {
            refused = true;
            System.out.println("  (SiteKeys: " + e.getMessage() + ")");
        }
        check("ssl/ a link: SiteKeys refuses it and the vault is untouched (" + touched(vault) + ")", refused && touched(vault).isEmpty());
        Files.delete(site.resolve("ssl"));
        Path ssl = Files.createDirectory(site.resolve("ssl"));
        Files.writeString(ssl.resolve("shop.example.net.key"), "key");
        Files.writeString(ssl.resolve("shop.example.net.crt"), "crt");
        Files.createSymbolicLink(ssl.resolve("planted.key"), vault.resolve("f000"));
        Files.createLink(ssl.resolve("linked.crt"), vault.resolve("f001"));
        List<String> done = SiteKeys.secure(site);
        check("a real ssl/: key 0600, certificate 0644, folder 0700, the link removed, a hard link left, the vault untouched: " + done,
                describe(ssl).equals("root:wheel rwx------") && describe(ssl.resolve("shop.example.net.key")).equals("root:wheel rw-------")
                        && describe(ssl.resolve("shop.example.net.crt")).equals("root:wheel rw-r--r--")
                        && !Files.exists(ssl.resolve("planted.key"), LinkOption.NOFOLLOW_LINKS) && touched(vault).isEmpty());
    }

    static String list(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) { return s.map(p -> p.getFileName().toString()).sorted().limit(5).toList() + "..."; }
    }
}
