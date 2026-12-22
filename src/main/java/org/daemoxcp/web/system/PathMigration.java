package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * At startup: the file and folder names that the panel used to write in Italian.
 *
 * <p>The names in the code have moved to English (r26), but a server already running has the
 * old ones on disk. Without this step the panel would no longer find them and would lose its
 * state: the system copies taken before an upgrade, the archive of deleted virtual
 * hosts, the log of the last restart and the file that pins the package branch.
 *
 * <p>Each step checks first: repeating it changes nothing. If BOTH names exist the
 * old one is left where it is and a warning is logged, because deciding which of the two is valid
 * is not the job of a migration.
 *
 * <p>The package branch file keeps the "zz" prefix: pkg reads
 * /usr/local/etc/pkg/repos in alphabetical order and for each field the last one wins, so the new
 * name must stay alphabetically last like the old one.
 */
public final class PathMigration {

    private static final Logger LOGGER = Logger.getLogger(PathMigration.class.getName());

    private PathMigration() {}

    public static void run() {
        rename("/var/db/webpanel/sistema", "/var/db/webpanel/system");
        rename("/var/db/webpanel/riavvio.log", "/var/db/webpanel/reboot.log");
        rename("/home/panel/configurations_files/vhosts_eliminati",
               "/home/panel/configurations_files/vhosts_deleted");
        rename("/usr/local/etc/pkg/repos/zz-pannello-ramo.conf",
               "/usr/local/etc/pkg/repos/zz-panel-branch.conf");
    }

    /** Moves oldName to newName if the first exists and the second does not. Does not follow links. */
    private static void rename(String oldName, String newName) {
        Path from = Path.of(oldName);
        Path to = Path.of(newName);
        // If the two names are the same there is nothing to move. The guard exists because
        // a rename pass over the code can ALSO change the old name in here,
        // and the result would be a false warning instead of a visible error.
        if (oldName.equals(newName)) return;
        if (!Files.exists(from, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) {
            LOGGER.warning("Both " + oldName + " and " + newName + " exist: leaving the old one in place");
            return;
        }
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
            LOGGER.info("Renamed " + oldName + " to " + newName);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Could not rename " + oldName + " to " + newName, e);
        }
    }
}
