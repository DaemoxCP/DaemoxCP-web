package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The files of a manual DNS challenge for MySQL's Let's Encrypt certificate: certbot's hook, the TXT value it writes,
 * and the "go" file the panel writes when the record is in place. One folder of root's per challenge, never /tmp.
 *
 * <p>Until 28/11/2026 they were /tmp/le-hook-ID.sh, /tmp/le-val-ID.txt and /tmp/le-go-ID, written and run by root. In
 * /tmp every user of the server (a site's PHP, its cron jobs) sees the hook appear and can put a link where root's
 * hook writes the TXT value: measured on the VM, user nobody had root overwrite a file in /etc, and the panel showed
 * the first line of that file as the TXT value. In a folder only root can enter, nobody else can put anything.
 */
public final class CertbotChallenge {

    private static final Logger LOGGER = Logger.getLogger(CertbotChallenge.class.getName());

    /** The challenges' folder, root's only. The tests put it elsewhere. */
    static Path root = Path.of("/var/db/" + Product.SLUG + "/le-challenges");

    static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rwx------");

    private CertbotChallenge() {}

    /** An identifier the panel gives (UUID without dashes): the only one that becomes a folder's name. */
    public static boolean validId(String id) {
        return id != null && id.matches("[0-9a-f]{32}");
    }

    /** The folder of a challenge (whether it exists or not). */
    public static Path folder(String id) {
        if (!validId(id)) throw new IllegalArgumentException("not a challenge id");
        return root.resolve(id);
    }

    public static Path hook(String id) { return folder(id).resolve("hook.sh"); }
    public static Path validation(String id) { return folder(id).resolve("validation.txt"); }
    public static Path go(String id) { return folder(id).resolve("go"); }

    /**
     * A new challenge: its folder made (it must not exist yet), root's only, with the hook in it, ready for certbot.
     * The hook writes the TXT value and the domain, then waits up to ten minutes for "go".
     */
    public static Path create(String id) throws IOException {
        Path dir = folder(id);
        Files.createDirectories(root);
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException(root + " is not a plain folder");
        Files.setPosixFilePermissions(root, OWNER_ONLY);
        Files.createDirectory(dir);
        Files.setPosixFilePermissions(dir, OWNER_ONLY);
        Path hook = hook(id);
        Files.writeString(hook, hookText(id), StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(hook, OWNER_ONLY);
        return dir;
    }

    /**
     * The hook's text: only the challenge's own paths, which have no character the shell reads. Its files root's only
     * whatever umask the panel was started with (022 from "service", 077 from the upgrade script). Pure.
     */
    static String hookText(String id) {
        String val = validation(id).toString(), go = go(id).toString();
        return "#!/bin/sh\n"
             + "umask 077\n"
             + "echo \"$CERTBOT_VALIDATION\" > " + val + "\n"
             + "echo \"$CERTBOT_DOMAIN\" >> " + val + "\n"
             + "COUNT=0\n"
             + "while [ ! -f " + go + " ] && [ $COUNT -lt 300 ]; do\n"
             + "  sleep 2\n"
             + "  COUNT=$((COUNT+1))\n"
             + "done\n"
             + "if [ ! -f " + go + " ]; then exit 1; fi\n";
    }

    /** The challenge's folder and what is in it, never through a link; nothing if it is not there. */
    public static void remove(String id) {
        if (!validId(id)) return;
        removeFolder(folder(id));
    }

    /**
     * Every challenge's folder: at startup, none survives a restart (certbot belonged to the panel before it, and its
     * hook stops waiting by itself).
     */
    public static int removeAll() {
        int n = 0;
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return 0;
        try (DirectoryStream<Path> in = Files.newDirectoryStream(root)) {
            for (Path p : in)
                if (validId(p.getFileName().toString()) && removeFolder(p)) n++;
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "[CertbotChallenge] the challenges' folder could not be read", e);
        }
        return n;
    }

    private static boolean removeFolder(Path dir) {
        try {
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return false;
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                Files.delete(dir); // a link or a file in its place: removed itself, never followed
                return true;
            }
            try (DirectoryStream<Path> in = Files.newDirectoryStream(dir)) {
                for (Path p : in) Files.delete(p); // plain files (or a link: the link goes, not what it points to)
            }
            Files.delete(dir);
            return true;
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "[CertbotChallenge] " + dir + " not removed", e);
            return false;
        }
    }

    /** certbot and what it started (the hook waiting for "go"): stopping certbot alone left the hook running. */
    public static void stop(Process certbot) {
        if (certbot == null) return;
        certbot.descendants().forEach(ProcessHandle::destroyForcibly);
        certbot.destroyForcibly();
    }
}
