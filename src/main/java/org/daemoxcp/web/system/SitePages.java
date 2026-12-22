package org.daemoxcp.web.system;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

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
 * is left as it is. The sample page goes into public_html only if public_html is empty, as before. The texts are the
 * ones the script wrote, byte for byte, in /site-pages/ of the jar.
 */
public final class SitePages {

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
