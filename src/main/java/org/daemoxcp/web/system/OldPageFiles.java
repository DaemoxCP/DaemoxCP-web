package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * At startup: the page files the panel wrote in admin_pages/, next to its jar, at every start until CLASS-SPLIT.md
 * stage 2e. The pages now live in the jar (Pages) and nobody reads those files any more: they are removed, so that a
 * copy from before cannot be taken for the panel's pages.
 *
 * <p>Only the files the panel wrote, by their names, and only as plain files: what else is in the folder stays, in
 * particular nginx_default/, which the NGINX + PHP installer of the console put there until 28/11/2026 (NginxDefaultRoot,
 * which runs after this, takes care of it). The folder goes only if it is empty then. Repeating it changes nothing, and
 * says nothing.
 */
public final class OldPageFiles {

    private static final Logger LOGGER = Logger.getLogger(OldPageFiles.class.getName());

    /** Every name PanelContent.generateAllContent() wrote (the git history has no other). */
    static final List<String> NAMES = List.of("index.html", "home.html", "kafka.html", "primary_keys.html", "php_config.html",
            "mysql_config.html", "virtualhosts.html", "add_vhost.html", "mod_vhost.html", "list_mysql_user_db.html",
            "add_mysql_user_db.html", "change_mysql_password.html", "account.html", "sql_import.html",
            "website_backups.html", "cloudflare.html", "files.html");

    private OldPageFiles() {}

    public static void run() {
        try {
            Path jar = Path.of(OldPageFiles.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            remove(jar.getParent().resolve("admin_pages"));
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "[OldPageFiles] could not look at the old page files", e);
        }
    }

    /** Removes the old page files in folder (and the folder, if then empty); returns how many files it removed. */
    static int remove(Path folder) throws IOException {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return 0;
        List<String> removed = new ArrayList<>();
        for (String name : NAMES) {
            Path file = folder.resolve(name);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                Files.delete(file);
                removed.add(name);
            }
        }
        boolean empty;
        try (DirectoryStream<Path> left = Files.newDirectoryStream(folder)) {
            empty = !left.iterator().hasNext();
        }
        if (empty) Files.delete(folder);
        if (!removed.isEmpty() || empty)
            LOGGER.info("[OldPageFiles] DONE: " + removed.size() + " page file(s) the panel no longer uses removed from " + folder
                    + (empty ? ", and the empty folder" : " (the folder stays: it holds other things)"));
        return removed.size();
    }
}
