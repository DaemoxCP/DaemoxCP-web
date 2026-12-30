package org.daemoxcp.web.security;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * /etc/pf.conf is replaced in one way only (PfConfFile, #320, as in DaemoxCP Mail). Until 18/12/2026 PfPolicy's way
 * back wrote the old text over pf.conf in place, and Fail2ban wrote its anchor in place and left a file pf refused to
 * load, so pf would refuse it again at the next boot and every port would stay open.
 * <ol>
 *   <li>replace(): a text pfctl refuses leaves pf.conf as it was (same file, same bytes), with no copy and no new file
 *       left; an accepted one replaces it in one step (a new file) with the owner, group and mode it had, after a copy
 *       of the one before in a folder only root reads; a missing pf.conf is created 0644, with no copy; two copies in
 *       the same second do not overwrite each other;</li>
 *   <li>loadOrPutBack(): loaded once if pf takes it; if pf refuses it, the text of before is back, with its mode, and is
 *       loaded; a disabled pf is not asked to load;</li>
 *   <li>a link in place of pf.conf is not written through;</li>
 *   <li>the sources: nobody else writes pf.conf; PfPolicy and Fail2ban go through PfConfFile.</li>
 * </ol>
 * pfctl is a stand-in in a folder of the test's own: it checks with the real /sbin/pfctl -nf (it only reads, nothing is
 * loaded), records the loads and answers them as the test says. Root on the VM:
 *   java -cp "tests:daemoxcp-web.jar" org.daemoxcp.web.security.PfConfFileTest
 */
public class PfConfFileTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String GOOD = "set skip on lo0\nblock drop in all\npass out all keep state\n";
    static final String GOOD2 = "set skip on lo0\nblock drop in all\npass in proto tcp to port 443\npass out all keep state\n";

    static Path dir;

    /** Where PfConfFile puts its copies: a folder of a test's own, or (null) the panel's again. For RootTempFilesTest too. */
    public static void useBackups(Path backups) {
        PfConfFile.backups = backups == null ? PfPolicy.BACKUPS : backups;
    }

    static List<String> named(Path in, String regex) throws Exception {
        if (!Files.isDirectory(in)) return List.of();
        try (Stream<Path> s = Files.list(in)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.matches(regex)).sorted().toList();
        }
    }

    static String mode(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    static Object inode(Path p) throws Exception {
        return Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
    }

    static List<String> loads() throws Exception {
        Path calls = dir.resolve("calls");
        if (!Files.exists(calls)) return List.of();
        return Files.readAllLines(calls).stream().filter(l -> l.startsWith("-f ")).toList();
    }

    public static void main(String[] a) throws Exception {
        if (!Files.isExecutable(Path.of("/sbin/pfctl")) || !"root".equals(System.getProperty("user.name"))) {
            System.out.println("  FAILED this test needs FreeBSD's pfctl and root: run it on the VM");
            System.exit(1);
        }
        dir = Files.createTempDirectory(Path.of("").toAbsolutePath(), "pfconf-test");
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        Path stand = dir.resolve("pfctl");
        Files.writeString(stand, "#!/bin/sh\n"
                + "echo \"$*\" >> '" + dir + "/calls'\n"
                + "case \"$1\" in\n"
                + "  -nf) exec /sbin/pfctl -nf \"$2\" ;;\n"
                + "  -f) if [ -f '" + dir + "/refuse-load' ]; then echo 'pfctl: DIOCADDRULE: Invalid argument'; exit 1; fi; exit 0 ;;\n"
                + "  -s) if [ -f '" + dir + "/disabled' ]; then echo 'Status: Disabled for 0 days'; else echo 'Status: Enabled for 0 days'; fi; exit 0 ;;\n"
                + "esac\nexit 2\n");
        Files.setPosixFilePermissions(stand, PosixFilePermissions.fromString("rwx------"));
        Path conf = dir.resolve("pf.conf");
        String realPfctl = PfConfFile.pfctl;
        PfConfFile.pfctl = stand.toString();
        useBackups(dir.resolve("backups"));
        try {
            run(conf);
        } catch (Exception e) {
            check("no exception: " + e, false);
        } finally {
            PfConfFile.pfctl = realPfctl;
            useBackups(null);
            try (Stream<Path> s = Files.walk(dir)) {
                for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        check("the real pfctl and copies folder are back: " + PfConfFile.pfctl + ", " + PfConfFile.backups,
                PfConfFile.pfctl.equals("/sbin/pfctl") && PfConfFile.backups.equals(PfPolicy.BACKUPS));
        System.out.println("\n== 4. The sources: nobody else writes pf.conf");
        sources();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void run(Path conf) throws Exception {
        Path backups = dir.resolve("backups");
        System.out.println("== 1. replace()");
        String slug = org.daemoxcp.web.system.Product.SLUG;
        Path oldCopy = dir.resolve("." + slug + "-pf.123.test"), youngCopy = dir.resolve("." + slug + "-pf.456.test");
        Files.writeString(oldCopy, "pass all\n");
        Files.writeString(youngCopy, "pass all\n");
        Files.setLastModifiedTime(oldCopy, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(3600)));
        PfConfFile.Replaced created = PfConfFile.replace(conf, GOOD);
        check("a missing pf.conf is created", created.done() && Files.readString(conf).equals(GOOD));
        check("  Fail2ban's old test copy left by a kill is removed, one of a test in progress stays",
                !Files.exists(oldCopy) && Files.exists(youngCopy));
        Files.delete(youngCopy);
        check("  0644, and no copy of a file that was not there (" + mode(conf) + ", " + created.backup() + ")",
                mode(conf).equals("rw-r--r--") && created.backup() == null && named(backups, "pf\\.conf\\..*").isEmpty());

        Files.setPosixFilePermissions(conf, PosixFilePermissions.fromString("rw-r-----"));
        Files.setAttribute(conf, "posix:group", conf.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName("operator"));
        Object before = inode(conf);
        PfConfFile.Replaced refused = PfConfFile.replace(conf, "this is not pf\n");
        check("a text pfctl refuses is not taken (" + refused.refused() + ")", !refused.done() && refused.refused() != null
                && !refused.refused().isBlank());
        check("  pf.conf is the same file with the same bytes and mode", inode(conf).equals(before)
                && Files.readString(conf).equals(GOOD) && mode(conf).equals("rw-r-----"));
        check("  no copy and no new file left " + named(dir, "\\.pf\\.conf\\..*") + named(backups, ".*"),
                named(dir, "\\.pf\\.conf\\..*").isEmpty() && named(backups, "pf\\.conf\\..*").isEmpty());

        PfConfFile.Replaced replaced = PfConfFile.replace(conf, GOOD2);
        check("an accepted text replaces it", replaced.done() && Files.readString(conf).equals(GOOD2));
        PosixFileAttributes attrs = Files.readAttributes(conf, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        check("  in one step: a new file, with the owner, group and mode the old one had (" + attrs.owner().getName() + ":"
                + attrs.group().getName() + " " + mode(conf) + ")", !inode(conf).equals(before) && mode(conf).equals("rw-r-----")
                && attrs.group().getName().equals("operator") && attrs.owner().getName().equals("root"));
        check("  the copy of the one before holds the old text, in a folder only root reads: " + replaced.backup(),
                replaced.backup() != null && Files.readString(replaced.backup()).equals(GOOD)
                        && named(backups, "pf\\.conf\\..*").size() == 1 && mode(backups).equals("rwx------")
                        && mode(replaced.backup()).equals("rw-------"));
        check("  no new file left " + named(dir, "\\.pf\\.conf\\..*"), named(dir, "\\.pf\\.conf\\..*").isEmpty());
        check("  replace() loads nothing", loads().isEmpty());
        PfConfFile.Replaced again = PfConfFile.replace(conf, GOOD);
        PfConfFile.Replaced third = PfConfFile.replace(conf, GOOD2);
        check("two more in the same second: two more copies, none written over (" + named(backups, "pf\\.conf\\..*") + ")",
                again.done() && third.done() && named(backups, "pf\\.conf\\..*").size() == 3
                        && Files.readString(again.backup()).equals(GOOD2) && Files.readString(third.backup()).equals(GOOD));
        // A comment of somebody's own, not in UTF-8: the copy could not be made, and pf.conf no longer changed (until 29/12/2026).
        byte[] latin = ("# caff\u00e8\n" + GOOD).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        Files.write(conf, latin);
        PfConfFile.Replaced letters = PfConfFile.replace(conf, GOOD2);
        check("a pf.conf with a letter not in UTF-8 is replaced, and its copy is the same to the byte",
                letters.done() && java.util.Arrays.equals(Files.readAllBytes(letters.backup()), latin));

        System.out.println("\n== 2. loadOrPutBack()");
        check("pf takes it: loaded once", PfConfFile.loadOrPutBack(conf, GOOD) == null && loads().equals(List.of("-f " + conf))
                && Files.readString(conf).equals(GOOD2));
        Files.writeString(dir.resolve("refuse-load"), "");
        String answer = PfConfFile.loadOrPutBack(conf, GOOD);
        check("pf refuses it: its answer comes back (" + answer + ")", answer != null && answer.contains("DIOCADDRULE"));
        check("  the text of before is back, with the mode", Files.readString(conf).equals(GOOD) && mode(conf).equals("rw-r-----"));
        check("  and is loaded: two more loads " + loads(), loads().size() == 3);
        check("  no new file left " + named(dir, "\\.pf\\.conf\\..*"), named(dir, "\\.pf\\.conf\\..*").isEmpty());
        Files.delete(dir.resolve("refuse-load"));
        Files.writeString(dir.resolve("disabled"), "");
        check("a disabled pf is not asked to load", PfConfFile.loadOrPutBack(conf, GOOD2) == null && loads().size() == 3
                && Files.readString(conf).equals(GOOD));
        Files.delete(dir.resolve("disabled"));

        System.out.println("\n== 3. A link in place of pf.conf");
        // Somebody's own, in a folder of root's: written, and the link stays; in one everybody writes in: not
        Path target = dir.resolve("elsewhere");
        Files.writeString(target, GOOD2);
        Path theirs = Files.createSymbolicLink(dir.resolve("pf-theirs.conf"), target);
        PfConfFile.Replaced done = PfConfFile.replace(theirs, GOOD);
        check("the file it leads to is written, and the link stays (" + done.refused() + ")", done.done() && Files.readString(target).equals(GOOD) && Files.isSymbolicLink(theirs));
        target = Files.createDirectory(dir.resolve("open")).resolve("elsewhere");
        Files.setPosixFilePermissions(target.getParent(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
        Files.writeString(target, "untouched\n");
        Path link = dir.resolve("pf-link.conf");
        Files.createSymbolicLink(link, target);
        String linkAnswer;
        try {
            PfConfFile.Replaced r = PfConfFile.replace(link, GOOD);
            linkAnswer = r.done() ? "replaced" : r.refused();
        } catch (java.io.IOException e) {
            linkAnswer = "refused: " + e.getMessage();
        }
        check("not written through (" + linkAnswer + ")", !"replaced".equals(linkAnswer)
                && Files.readString(target).equals("untouched\n") && Files.isSymbolicLink(link));
    }

    /** A Files.write/writeString/move/copy statement naming pf.conf, outside PfConfFile. */
    static void sources() throws Exception {
        Pattern call = Pattern.compile("Files\\s*\\.\\s*(write|writeString|move|copy|newBufferedWriter|newOutputStream)\\s*\\([^;]*;");
        Pattern names = Pattern.compile("\\b(pfConf|PF_CONF)\\b|\"/etc/pf\\.conf\"");
        List<String> found = new ArrayList<>();
        int read = 0;
        try (Stream<Path> s = Files.walk(Path.of("src/main/java"))) {
            for (Path p : s.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                if (p.getFileName().toString().equals("PfConfFile.java")) continue;
                String src = Files.readString(p, StandardCharsets.UTF_8);
                read++;
                Matcher m = call.matcher(src);
                while (m.find()) if (names.matcher(m.group()).find()) found.add(p.getFileName() + ": " + m.group().replaceAll("\\s+", " "));
            }
        }
        check("the sources read (" + read + " files)", read > 200);
        for (String f : found) System.out.println("    " + f);
        check("no statement writes pf.conf outside PfConfFile", found.isEmpty());
        String policy = Files.readString(Path.of("src/main/java/org/daemoxcp/web/security/PfPolicy.java"));
        check("PfPolicy replaces it with PfConfFile.replace, and its way back is PfConfFile.putBack",
                policy.contains("PfConfFile.replace(pfConf, next)") && policy.contains("PfConfFile.putBack(pfConf, current)"));
        String f2b = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/Fail2ban.java"));
        check("Fail2ban adds its anchor with PfConfFile.replace and loads it with loadOrPutBack",
                f2b.contains("PfConfFile.replace(pfConf, isNew)") && f2b.contains("PfConfFile.loadOrPutBack(pfConf, text)"));
    }
}
