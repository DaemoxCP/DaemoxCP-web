package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.logging.Logger;

/**
 * The copies the FreeBSD upgrade's preparation keeps (SystemUpgrade.BACKUP_FOLDER): readable by root only.
 *
 * <p>Security review 01/12/2026, F10: the preparation copies the whole /etc into {@code <folder>/<time>/etc.tar}, with
 * master.passwd, spwd.db and the SSH host's private keys, and it was made 0644 in 0755 folders (the panel's programs run
 * with umask 022): every user of the machine could read root's password hash and the host's keys. Since then the
 * preparation makes them 0700 and 0600; at every start the ones made before are closed: the folder and each copy's
 * folder 0700, each etc.tar 0600. Links are never followed, and only what is root's is touched.
 */
public final class UpgradeCopies {

    private static final Logger LOGGER = Logger.getLogger(UpgradeCopies.class.getName());

    private UpgradeCopies() {}

    /** At start, in the root part. */
    public static void ensureAtBoot() {
        try {
            int closed = close(Path.of(SystemUpgrade.BACKUP_FOLDER));
            if (closed > 0) LOGGER.info("[UpgradeCopies] DONE: " + closed + " copies of the upgrade (/etc included) readable by root only");
        } catch (Exception e) {
            LOGGER.warning("[UpgradeCopies] LEFT: the upgrade's copies were not checked: " + e.getMessage());
        }
    }

    /** The folder, its copies' folders and their etc.tar closed; how many were changed. Package-private for the test. */
    static int close(Path folder) throws IOException {
        int changed = 0;
        if (!rootsDirectory(folder)) return 0;
        if (restrict(folder, "rwx------")) changed++;
        try (DirectoryStream<Path> copies = Files.newDirectoryStream(folder)) {
            for (Path copy : copies) {
                if (!rootsDirectory(copy)) continue;
                if (restrict(copy, "rwx------")) changed++;
                Path tar = copy.resolve("etc.tar");
                if (rootsFile(tar) && restrict(tar, "rw-------")) changed++;
            }
        }
        return changed;
    }

    private static PosixFileAttributes attributes(Path p) {
        try {
            return Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean rootsDirectory(Path p) {
        PosixFileAttributes a = attributes(p);
        return a != null && a.isDirectory() && "root".equals(a.owner().getName());
    }

    private static boolean rootsFile(Path p) {
        PosixFileAttributes a = attributes(p);
        return a != null && a.isRegularFile() && "root".equals(a.owner().getName());
    }

    /** Those permissions, if it does not have them already; true if it changed. Never through a link. */
    private static boolean restrict(Path p, String perms) throws IOException {
        PosixFileAttributes a = attributes(p);
        if (a == null || a.isSymbolicLink()) return false;
        if (PosixFilePermissions.toString(a.permissions()).equals(perms)) return false;
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms));
        return true;
    }
}
