package org.daemoxcp.web.system;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * The copies of /etc the FreeBSD upgrade's preparation keeps are root's only (security review 01/12/2026, F10). The
 * preparation copies the whole /etc, master.passwd and the SSH host's private keys included, into
 * {@code /var/db/daemoxcp-web/system/<time>/etc.tar}; it was made 0644 in 0755 folders, so every user of the machine,
 * a site's PHP included, could read root's password hash and the host's keys.
 *
 * <p>1. The preparation's own commands, run by sh with the panel's umask 022 on a folder of the test: the folders
 * 0700, etc.tar 0600, and the copy holds master.passwd. 2. The repair at start (UpgradeCopies) on copies made before:
 * closed, links never followed, what is not root's left alone, a second run changes nothing. 3. The source: the
 * repair is called at start, the jump's state folder is made 0700, no other mkdir of the folder.
 *
 * Run it on the VM as root (the copy reads /etc and the files are made root's and nobody's):
 *   java -cp tests:daemoxcp-web.jar org.daemoxcp.web.system.UpgradeCopiesTest
 */
public class UpgradeCopiesTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String sh(String command) throws Exception {
        Process p = new ProcessBuilder("/bin/sh", "-c", command).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor();
        return out + "\n[exit " + p.exitValue() + "]";
    }

    static String perms(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    public static void main(String[] args) throws Exception {
        source();
        if (!"root".equals(System.getProperty("user.name"))) {
            System.out.println("  (not root: the copies are checked on the VM, as root)");
        } else {
            Path base = Files.createTempDirectory(Path.of("/var/tmp"), "upgrade-copies-test-");
            try {
                preparation(base);
                repair(base);
            } finally {
                sh("rm -rf " + base);
            }
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void source() throws Exception {
        System.out.println("\n== 1. The source ==");
        String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        check("the repair runs at every start of the root part", start.contains("org.daemoxcp.web.system.UpgradeCopies.ensureAtBoot();"));
        String prep = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/FreebsdPreparation.java"));
        check("the preparation makes its folder and copy with the commands tested below",
                prep.contains("run(folderCommand(dir), 20)") && prep.contains("run(copyCommand(dir), 600)")
                        && !prep.contains("\"mkdir -p \" + dir") && !prep.contains("\"tar -cf \" + dir"));
        String jump = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/VersionJump.java"));
        check("the jump's state folder is made 0700 too",
                jump.contains("createDirectories(jumpState.getParent(), java.nio.file.attribute.PosixFilePermissions.asFileAttribute(\n"
                        + "                    java.nio.file.attribute.PosixFilePermissions.fromString(\"rwx------\")));") && !jump.contains("mkdir"));
        Path before = VersionJump.jumpState;
        Path there = Files.createTempDirectory("jump-state-");
        try {
            VersionJump.jumpState = there.resolve("backup/version-jump.json");
            VersionJump.writeJumpState(new org.json.JSONObject().put("phase", "fetch"));
            check("  written for real: the folder root's alone, and so the state in it", Files.isRegularFile(VersionJump.jumpState)
                    && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(VersionJump.jumpState.getParent())).equals("rwx------")
                    && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(VersionJump.jumpState)).equals("rw-------"));
        } finally {
            Files.deleteIfExists(VersionJump.jumpState);
            Files.deleteIfExists(VersionJump.jumpState.getParent());
            Files.deleteIfExists(there);
            VersionJump.jumpState = before;
        }
    }

    /** The preparation's two commands, as SystemStatus.run gives them to sh, under the panel's umask. */
    static void preparation(Path base) throws Exception {
        System.out.println("\n== 2. The preparation's commands, under umask 022 ==");
        Path folder = base.resolve("system");
        String dir = folder + "/20261201-120000";
        // The commands are built for SystemUpgrade.BACKUP_FOLDER: the test's folder in its place, nothing else changed.
        String make = FreebsdPreparation.folderCommand(dir).replace(SystemUpgrade.BACKUP_FOLDER, folder.toString());
        String copy = FreebsdPreparation.copyCommand(dir);
        check("  (the folder command names the folder of the copies)", make.contains(" " + folder + " "));
        String out = sh("umask 022; " + make);
        check("the folder made: " + out.replace('\n', ' '), out.endsWith("[exit 0]"));
        check("  the folder of the copies 0700: " + perms(folder), perms(folder).equals("rwx------"));
        check("  the copy's folder 0700: " + perms(Path.of(dir)), perms(Path.of(dir)).equals("rwx------"));
        out = sh("umask 022; " + copy);
        Path tar = Path.of(dir, "etc.tar");
        check("/etc copied: " + out.substring(Math.max(0, out.length() - 80)).replace('\n', ' '), out.endsWith("[exit 0]") && Files.isRegularFile(tar));
        check("  etc.tar 0600: " + perms(tar), perms(tar).equals("rw-------"));
        String list = sh("tar -tf " + tar + " ./master.passwd");
        check("  it holds master.passwd, which is why: " + list.replace('\n', ' '), list.startsWith("./master.passwd"));
        // A folder that was there already, open, is closed by the same command.
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
        out = sh("umask 022; " + FreebsdPreparation.folderCommand(folder + "/20261201-130000").replace(SystemUpgrade.BACKUP_FOLDER, folder.toString()));
        check("a folder of the copies already there and open is closed: " + perms(folder), out.endsWith("[exit 0]") && perms(folder).equals("rwx------"));
    }

    /** Copies made before the fix: 0755 folders, 0644 copies. */
    static void repair(Path base) throws Exception {
        System.out.println("\n== 3. The repair at start, on the copies made before ==");
        Path folder = base.resolve("before");
        Path a = folder.resolve("20261120-100000"), b = folder.resolve("20261125-100000");
        Path outside = base.resolve("outside");
        Files.createDirectories(a);
        Files.createDirectories(b);
        Files.createDirectories(outside);
        Files.writeString(a.resolve("etc.tar"), "a");
        Path target = outside.resolve("target");
        Files.writeString(target, "t");
        // b's etc.tar is a link to a file outside: it must not be followed (its target keeps its permissions).
        Files.createSymbolicLink(b.resolve("etc.tar"), target);
        // A link among the copies, to a folder outside: not followed.
        Files.createSymbolicLink(folder.resolve("20261130-100000"), outside);
        // A copy that is not root's: left alone (root made all of them; one that is not is not the panel's).
        Path foreign = folder.resolve("20261128-100000");
        Files.createDirectories(foreign);
        Files.writeString(foreign.resolve("etc.tar"), "f");
        sh("chown -h nobody " + foreign + " " + foreign.resolve("etc.tar"));
        Files.writeString(folder.resolve("version-jump.json"), "{}");
        for (Path p : new Path[]{folder, a, b, outside, foreign})
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwxr-xr-x"));
        for (Path p : new Path[]{a.resolve("etc.tar"), target, foreign.resolve("etc.tar")})
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-r--r--"));

        int changed = UpgradeCopies.close(folder);
        check("the repair changed the folder, two copies' folders and one copy: " + changed, changed == 4);
        check("  the folder of the copies 0700: " + perms(folder), perms(folder).equals("rwx------"));
        check("  each copy's folder 0700: " + perms(a) + " " + perms(b), perms(a).equals("rwx------") && perms(b).equals("rwx------"));
        check("  etc.tar 0600: " + perms(a.resolve("etc.tar")), perms(a.resolve("etc.tar")).equals("rw-------"));
        check("  a link as etc.tar is not followed: its target stays " + perms(target), perms(target).equals("rw-r--r--"));
        check("  a link among the copies is not followed: the folder outside stays " + perms(outside), perms(outside).equals("rwxr-xr-x"));
        check("  a copy that is not root's is left alone: " + perms(foreign) + " " + perms(foreign.resolve("etc.tar")),
                perms(foreign).equals("rwxr-xr-x") && perms(foreign.resolve("etc.tar")).equals("rw-r--r--"));
        check("a second run changes nothing", UpgradeCopies.close(folder) == 0);
        check("a folder that is not there: nothing, no error", UpgradeCopies.close(base.resolve("missing")) == 0);
        // The folder itself a link: not followed (whoever made it is not root's panel).
        Path linked = base.resolve("linked");
        Files.createSymbolicLink(linked, outside);
        check("the folder of the copies as a link: not followed", UpgradeCopies.close(linked) == 0 && perms(outside).equals("rwxr-xr-x"));
    }
}
