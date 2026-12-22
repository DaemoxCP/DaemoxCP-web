package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * A site's certificate and private key: root's only (28/11/2026, security review, group C). The one place that says
 * what their owners and modes are: the site's creation and update, "Fix SSL permissions", the checks of the SSL pages.
 *
 * <p>Until then the key was root:www 0640 in an ssl/ folder root:www 0750, "because nginx runs as www". nginx does not
 * need it: its master process reads the certificates and keys as root when it loads the configuration, before its
 * workers become www (measured on the VM: with the keys root:wheel 0600 nginx -t, a reload and a restart pass, and
 * every site answers with its certificate). With the group www able to read them, a link in a site's public_html made
 * nginx serve the site's own private key (measured on the VM, 28/11/2026), and any process running as www read every
 * site's key. Now: ssl/ root:wheel 0700, the key root:wheel 0600, the certificate and the chain root:wheel 0644 (public
 * anyway, unreachable through the folder).
 */
public final class SiteKeys {

    private static final Logger LOGGER = Logger.getLogger(SiteKeys.class.getName());

    private SiteKeys() {}

    public static final String FOLDER_MODE = "rwx------";
    public static final String KEY_MODE = "rw-------";
    public static final String CERTIFICATE_MODE = "rw-r--r--";
    public static final String OWNER = "root";
    public static final String GROUP = "wheel";

    /** The ssl/ folder of a site's folder. */
    public static Path folder(Path site) {
        return site.resolve("ssl");
    }

    /** The mode a file of ssl/ must have: the key's for a .key, the certificate's for the rest. */
    static String modeOf(String fileName) {
        return fileName.endsWith(".key") ? KEY_MODE : CERTIFICATE_MODE;
    }

    /**
     * ssl/ and its files as they must be: root:wheel, the folder 0700, keys 0600, the rest 0644. Never through a link:
     * a link in ssl/ is removed (only root writes there; the panel never makes one). By name inside the folders already
     * open, never by full path (SafeTree.flat): a PHP jail's root writes in the site's folder and could swap ssl/ for a
     * link to a host folder between the check and the change (security review 01/12/2026, F22). What changed, empty
     * if nothing; an IOException if something could not be done.
     */
    public static List<String> secure(Path site) throws IOException {
        SafeTree.Result r = SafeTree.flat(site.getParent(), List.of(site.getFileName().toString(), "ssl"),
                OWNER + ":" + GROUP, "700", name -> name.endsWith(".key") ? "600" : "644");
        List<String> done = new ArrayList<>(r.changes());
        for (String other : r.otherNames()) done.add(other + ": another name somewhere (a hard link), left as it is");
        if (!r.ok()) throw new IOException(r.errorText());
        return done;
    }

    /** secure() for a handler: true if it went well, the reason in the log otherwise. */
    public static boolean secureQuietly(Path site) {
        try {
            List<String> done = secure(site);
            if (!done.isEmpty()) LOGGER.info("[SiteKeys] " + folder(site) + ": " + String.join("; ", done));
            return true;
        } catch (Exception e) {
            LOGGER.warning("[SiteKeys] " + folder(site) + " not made root's: " + e.getMessage());
            return false;
        }
    }

    /** What is not as it must be in ssl/ (for the SSL pages' checks): "path: now -> expected", empty if all is right. */
    public static List<String> problems(Path site) throws IOException {
        List<String> out = new ArrayList<>();
        Path ssl = folder(site);
        if (!Files.isDirectory(ssl, LinkOption.NOFOLLOW_LINKS)) return out;
        check(ssl, FOLDER_MODE, out);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(ssl)) {
            for (Path f : ds) {
                if (Files.isSymbolicLink(f)) out.add(f + ": a link");
                else if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) check(f, modeOf(f.getFileName().toString()), out);
            }
        }
        return out;
    }

    /** At every start: every site's ssl/ root's. */
    public static void ensureAtBoot() {
        List<String> all = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(VirtualHost.sitesRoot())) {
            for (Path site : ds) {
                if (!Files.isDirectory(site, LinkOption.NOFOLLOW_LINKS) || !VirtualHost.acceptableName(site.getFileName().toString())) continue;
                try {
                    List<String> done = secure(site);
                    if (!done.isEmpty()) all.add(site.getFileName() + " (" + String.join("; ", done) + ")");
                } catch (IOException e) {
                    LOGGER.warning("[SiteKeys] " + folder(site) + " not made root's: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            LOGGER.warning("[SiteKeys] the sites' folder not read: " + e.getMessage());
            return;
        }
        if (!all.isEmpty()) LOGGER.info("[SiteKeys] DONE: the certificates and keys root's only: " + String.join(", ", all));
    }

    private static void check(Path p, String mode, List<String> out) throws IOException {
        PosixFileAttributes a = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        String now = a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
        String expected = OWNER + ":" + GROUP + " " + mode;
        if (!now.equals(expected)) out.add(p + ": " + now + " -> " + expected);
    }
}
