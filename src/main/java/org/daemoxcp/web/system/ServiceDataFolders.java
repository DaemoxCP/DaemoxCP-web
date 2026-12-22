package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

/**
 * The data of Kafka and MySQL closed to the other users of the machine (30/11/2026).
 *
 * <p>Measured on the VM after the panel's umask (Shell.CHILD_UMASK): Kafka restarted from the panel with 022, as rc
 * starts it at every boot, wrote its topics' segments 0644 in /var/db/kafka, 0755: the rows Debezium copies from the
 * sites' databases readable by every user of the machine, the sites' own users among them. With the panel restarted by
 * upgrade-panel.sh (077, until then the VM's usual state) they were 0600, so the VM never showed it; a production server
 * after a reboot had them open. /var/log/kafka the same. MySQL's data folder, /var/db/mysql, was 0755 from its
 * initialisation (its files are 0640, mysqld's own umask): anyone could list the databases and tables; its siblings
 * mysql_tmpdir and mysql_secure are 0750, and so are now the folder and the copies the full way back keeps beside it.
 *
 * <p>Only the folder at the top changes, which is enough: what is below cannot be reached. Only when it is the service's
 * (its owner the service's user), a folder (never through a link), and wider than wanted; the installers make them so
 * now. Kafka and MySQL keep running: they own the folders.
 */
public final class ServiceDataFolders {

    private static final Logger LOGGER = Logger.getLogger(ServiceDataFolders.class.getName());

    private ServiceDataFolders() {}

    /** A folder, the user that must own it, and the rights it may have at most. */
    record Folder(Path path, String owner, Set<PosixFilePermission> most) {}

    static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rwx------");
    static final Set<PosixFilePermission> OWNER_AND_GROUP = PosixFilePermissions.fromString("rwxr-x---");

    /** Where they are; a test points them elsewhere. */
    static Path kafkaData = Path.of("/var/db/kafka");
    static Path kafkaLogs = Path.of("/var/log/kafka");
    static Path mysqlData = Path.of("/var/db/mysql");

    /** The folders, MySQL's with the copies the full way back keeps beside its data ("<datadir>.before-rollback-<date>"). */
    static List<Folder> folders() throws IOException {
        List<Folder> l = new ArrayList<>(List.of(
                new Folder(kafkaData, "kafka", OWNER_ONLY),
                new Folder(kafkaLogs, "kafka", OWNER_ONLY),
                new Folder(mysqlData, "mysql", OWNER_AND_GROUP)));
        Path parent = mysqlData.getParent();
        if (parent != null && Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            String prefix = mysqlData.getFileName() + ".before-rollback-";
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(parent, prefix + "*")) {
                for (Path p : ds) l.add(new Folder(p, "mysql", OWNER_AND_GROUP));
            }
        }
        return l;
    }

    /** At every start (RootPartStart.bootRepairs), as root. */
    public static void ensureAtBoot() {
        try {
            List<String> closed = apply();
            if (!closed.isEmpty())
                LOGGER.info("[ServiceDataFolders] DONE: closed to the other users of the machine: " + String.join(", ", closed));
        } catch (Throwable t) {
            LOGGER.warning("[ServiceDataFolders] not checked at this start: " + t.getClass().getSimpleName());
        }
    }

    /** The folders closed, as "path (before -> after)"; empty when there was nothing to do. */
    static List<String> apply() throws IOException {
        List<String> closed = new ArrayList<>();
        for (Folder f : folders()) {
            if (!Files.isDirectory(f.path(), LinkOption.NOFOLLOW_LINKS)) continue;
            String owner = Files.getOwner(f.path(), LinkOption.NOFOLLOW_LINKS).getName();
            if (!owner.equals(f.owner())) continue;
            Set<PosixFilePermission> now = Files.getPosixFilePermissions(f.path(), LinkOption.NOFOLLOW_LINKS);
            Set<PosixFilePermission> want = EnumSet.noneOf(PosixFilePermission.class);
            want.addAll(now);
            want.retainAll(f.most());
            if (want.equals(now)) continue;
            Files.setPosixFilePermissions(f.path(), want);
            closed.add(f.path() + " (" + PosixFilePermissions.toString(now) + " -> " + PosixFilePermissions.toString(want) + ")");
        }
        return closed;
    }
}
