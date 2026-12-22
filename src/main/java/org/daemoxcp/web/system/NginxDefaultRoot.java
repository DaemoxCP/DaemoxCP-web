package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * At startup: the web root that the console's NGINX + PHP installer made in admin_pages/nginx_default/ until
 * 28/11/2026, with a phpinfo() file in public_html/ and an empty errors/. No server of nginx.conf ever served it (only
 * the sites' virtual hosts are included), and a phpinfo() page, if it ever were served, shows the server's versions
 * to whoever reaches it. The installer no longer makes it; this removes what it made.
 *
 * <p>Only when the folder holds exactly what the installer wrote: public_html/ with index.php, whose content is
 * exactly the installer's, and an empty errors/, all plain files and folders, never through a link. Anything else and
 * the folder stays as it is, with one line in the log at each start that says so (it is not a migration: nothing is
 * changed). admin_pages/ then goes too if it is empty (OldPageFiles, which runs before, removed the pages). Repeating
 * it changes nothing, and says nothing.
 */
public final class NginxDefaultRoot {

    private static final Logger LOGGER = Logger.getLogger(NginxDefaultRoot.class.getName());

    /** The test file the installer wrote, byte for byte. */
    static final String PHPINFO = "<?php\nphpinfo();\n";

    private NginxDefaultRoot() {}

    public static void run() {
        try {
            Path jar = Path.of(NginxDefaultRoot.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            remove(jar.getParent().resolve("admin_pages"));
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "[NginxDefaultRoot] could not remove the installer's unused web root", e);
        }
    }

    /** Removes admin_pages/nginx_default if it is exactly the installer's, then admin_pages if empty: true if it did. */
    static boolean remove(Path adminPages) throws IOException {
        Path root = adminPages.resolve("nginx_default");
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return false;
        String why = notTheInstallers(root);
        if (why != null) {
            LOGGER.info("The installer's web root " + root + " kept: " + why + " (nothing serves it)");
            return false;
        }
        Files.delete(root.resolve("public_html/index.php"));
        Files.delete(root.resolve("public_html"));
        Files.delete(root.resolve("errors"));
        Files.delete(root);
        boolean empty;
        try (DirectoryStream<Path> left = Files.newDirectoryStream(adminPages)) {
            empty = !left.iterator().hasNext();
        }
        if (empty) Files.delete(adminPages);
        LOGGER.info("[NginxDefaultRoot] DONE: " + root + " removed, the NGINX installer's web root that nothing served, with its "
                + "phpinfo() file" + (empty ? "; and the empty " + adminPages : ""));
        return true;
    }

    /** Why the folder is not exactly what the installer made, or null if it is. */
    static String notTheInstallers(Path root) throws IOException {
        if (!isFolder(root)) return "not a plain folder";
        if (!names(root).equals(Set.of("public_html", "errors"))) return "it holds " + names(root);
        Path html = root.resolve("public_html"), errors = root.resolve("errors");
        if (!isFolder(html) || !isFolder(errors)) return "public_html or errors is not a plain folder";
        if (!names(errors).isEmpty()) return "errors holds " + names(errors);
        if (!names(html).equals(Set.of("index.php"))) return "public_html holds " + names(html);
        Path index = html.resolve("index.php");
        if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) return "index.php is not a plain file";
        if (Files.size(index) != PHPINFO.length() || !new String(Files.readAllBytes(index), StandardCharsets.UTF_8).equals(PHPINFO))
            return "index.php is not the installer's";
        return null;
    }

    private static boolean isFolder(Path p) {
        return Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
    }

    private static Set<String> names(Path folder) throws IOException {
        Set<String> names = new TreeSet<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            for (Path e : entries) names.add(e.getFileName().toString());
        }
        return names;
    }
}
