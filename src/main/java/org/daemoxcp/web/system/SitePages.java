package org.daemoxcp.web.system;

import org.daemoxcp.web.util.OthersFile;
import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * A new site's sample page and error pages, written by root without ever following a link (28/11/2026, security
 * review, group B).
 *
 * <p>create_virtualhost.sh wrote them with {@code [ ! -f errors/404.html ] && cat > errors/404.html}. errors/ and
 * public_html/ belong to the site's user and are kept when the site is deleted; a dangling link is "not a file" to
 * {@code -f}, and the redirection follows it. Measured on the VM: the site's user left errors/404.html as a link to a
 * missing file of /root, the site was deleted and created again, and root created that file with the 404 page.
 *
 * <p>Now each page is created with CREATE_NEW (O_CREAT|O_EXCL: the system refuses it if anything has the name, a link
 * included, and never follows one), only when nothing has that name; a page already there, the site's own or a link,
 * is left as it is. The sample page goes into public_html only if public_html is empty, as before.
 *
 * <p>The texts are in /site-pages/ of the jar, the panel's own since 28/12/2026: the ones of before looked like, and said the
 * words of, another web server's error pages. A site that still has those, byte for byte, gets the new ones at the panel's
 * start ({@link #renewAtBoot}); a page changed by who has the site is theirs, and stays.
 */
public final class SitePages {

    private static final Logger LOGGER = Logger.getLogger(SitePages.class.getName());

    private SitePages() {}

    /** The error pages nginx's configuration names (SiteConfig.render: error_page ... root .../errors). */
    static final List<String> ERRORS = List.of("404.html", "50x.html", "401.html", "403.html", "410.html");

    /** Writes the pages a new site lacks: what went wrong, empty if nothing. {@code domain} is a site's checked name. */
    public static List<String> writeMissing(Path site, String domain) {
        List<String> problems = new ArrayList<>();
        Path errors = site.resolve("errors");
        if (Files.isDirectory(errors, LinkOption.NOFOLLOW_LINKS))
            for (String page : ERRORS) create(errors.resolve(page), text(page), problems);
        Path html = site.resolve("public_html");
        if (Files.isDirectory(html, LinkOption.NOFOLLOW_LINKS) && empty(html, problems))
            create(html.resolve("index.html"), text("index.html").replace("{{domain}}", domain), problems);
        return problems;
    }

    /** Created only if nothing has the name: never through a link, never over the site's own page. */
    static void create(Path file, String text, List<String> problems) {
        if (text == null) { problems.add(file.getFileName() + ": no text in the jar"); return; }
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            Files.write(file, text.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException e) {
            // Something got the name in between (a link included): it is left as it is.
        } catch (IOException e) {
            problems.add(file + ": " + e.getMessage());
        }
    }

    /**
     * The pages of before, by their SHA-256: only these are written again. The sample page's is without the site's name.
     * The tests have pages of their own.
     */
    static Map<String, String> before = Map.of(
            "401.html", "55e337f0228f470fadcedb7d069ff8c759382a151dc16969cab983d71dd921d2",
            "403.html", "3b6248a0329d5d16c04c1badf5f80ce34a4212f2c365ce0eaa80cf2433c5b959",
            "404.html", "bddca50ea3ae337f7fce72a018aa0bec652b5f89e11a31711fbc78e8216cf1a4",
            "410.html", "43e839dc9b78a180d0d4525e92c2bf49502f9b210a3ac288c902ab74a8297173",
            "50x.html", "777d24205ba1aee2e6fca2600ef23cadc0fd027917b9bc86326f8020df41e894",
            "index.html", "9dc9eb44cc8f0e6d9e95b0218b97b2c00ab262732c458296fef32f14753fc2ab");

    /** Beside the page and then in its place, with its permissions; $1 is the page. */
    private static final String REPLACE = "m=$(/usr/bin/stat -f %Lp \"$1\") && t=\"$1.new.$$\" && /bin/cat > \"$t\" && /bin/chmod \"$m\" \"$t\""
            + " && /bin/mv -f \"$t\" \"$1\" || { /bin/rm -f \"$t\"; exit 1; }";

    /** Every site's pages of before made the ones of now; a site that has none costs six small reads. */
    public static void renewAtBoot() {
        int n = 0;
        try {
            for (String domain : VirtualHost.inventory()) n += renew(VirtualHost.sitesRoot().resolve(domain), domain);
        } catch (Exception e) {
            LOGGER.warning("[SitePages] the sites' pages of before: " + e.getMessage());
        }
        if (n > 0) LOGGER.info("[SitePages] " + n + " error and sample pages of before made the ones of now");
    }

    /**
     * One site's; how many were written. The folders are the site's user's, who could put a link in them at any moment: root
     * only reads, through no link, and the writing is done as the folder's owner, who can already write there.
     */
    static int renew(Path site, String domain) {
        int n = 0;
        for (Map.Entry<String, String> e : before.entrySet()) {
            String page = e.getKey();
            boolean sample = page.equals("index.html");
            Path folder = site.resolve(sample ? "public_html" : "errors"), file = folder.resolve(page);
            try {
                if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 8192) continue;
                String has = new String(OthersFile.read(file, 8192), StandardCharsets.UTF_8), now = text(page);
                if (sample) has = has.replace("</strong> " + domain + "</section>", "</strong> {{domain}}</section>");
                if (now == null || !e.getValue().equals(sha256(has))) continue;
                Map<String, Object> owner = Files.readAttributes(folder, "unix:uid,gid", LinkOption.NOFOLLOW_LINKS);
                List<String> cmd = RunAs.argv(String.valueOf(owner.get("uid")), String.valueOf(owner.get("gid")), List.of("/bin/sh", "-c", REPLACE, "sh", file.toString()));
                Shell.Result r = Shell.runWithEnvironmentAndInput(Duration.ofSeconds(20), RunAs.environment(), sample ? now.replace("{{domain}}", domain) : now, cmd.toArray(new String[0]));
                if (r.success()) n++;
                else LOGGER.warning("[SitePages] " + file + ": " + r.outputTrim());
            } catch (IOException | RuntimeException x) {
                LOGGER.warning("[SitePages] " + file + ": " + x);
            }
        }
        return n;
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean empty(Path folder, List<String> problems) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(folder)) {
            return !ds.iterator().hasNext();
        } catch (IOException e) {
            problems.add(folder + ": " + e.getMessage());
            return false;
        }
    }

    /** A page's text from the jar, null if missing. */
    static String text(String page) {
        try (InputStream in = SitePages.class.getResourceAsStream("/site-pages/" + page)) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }
}
