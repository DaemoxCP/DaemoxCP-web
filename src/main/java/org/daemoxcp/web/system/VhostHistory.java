package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The copies of a site's nginx file taken before each change (VHOST-OVERHAUL.md stage 1, 01/12/2026): root's, next to
 * nginx's folder and never in it ({@code configurations_files/vhost-history/<site>/<site>.conf.<ms>}), the last three
 * kept. Until then every writer left a {@code <site>.conf.backup.<ms>} in nginx's own folder, never removed: 91 for one
 * site on the bench of before. The folder is found from the site's file itself, so a test that moves nginx's folder
 * moves this one with it.
 */
public final class VhostHistory {

    private static final Logger LOGGER = Logger.getLogger(VhostHistory.class.getName());

    private VhostHistory() {}

    static final String FOLDER = "vhost-history";
    static final int KEEP = 3;
    /** A copy of before 01/12/2026, in nginx's folder: {@code <site>.conf.backup.<ms>}. */
    static final Pattern OLD_COPY = Pattern.compile("(.+)\\.conf\\.backup\\.([0-9]{10,16})");

    /** The site's history folder, next to nginx's folder that holds its file. */
    static Path folder(Path conf, String domain) {
        return conf.toAbsolutePath().getParent().resolveSibling(FOLDER).resolve(domain);
    }

    /** A folder of root's alone, made if missing; a link where it should be is refused. */
    static Path made(Path dir) throws IOException {
        for (Path p : List.of(dir.getParent(), dir)) {
            if (Files.isSymbolicLink(p)) throw new IOException(p + " is a link");
            if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(p);
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
        }
        return dir;
    }

    /**
     * A copy of the site's file as it is now, before a change: where it is (to put it back), or null when there is no
     * file. The oldest copies beyond the last three removed.
     */
    public static Path keep(String domain, Path conf) throws IOException {
        if (!Files.isRegularFile(conf, LinkOption.NOFOLLOW_LINKS)) return null;
        Path dir = made(folder(conf, domain));
        long ms = System.currentTimeMillis();
        Path copy = dir.resolve(domain + ".conf." + ms);
        while (Files.exists(copy, LinkOption.NOFOLLOW_LINKS)) copy = dir.resolve(domain + ".conf." + (++ms));
        Files.copy(conf, copy, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
        prune(dir, domain);
        return copy;
    }

    /** The copies of a site, oldest first. */
    static List<Path> copies(Path dir, String domain) throws IOException {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return out;
        Pattern p = Pattern.compile(Pattern.quote(domain) + "\\.conf\\.([0-9]{10,16})");
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path f : ds) if (p.matcher(f.getFileName().toString()).matches() && Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) out.add(f);
        }
        out.sort((a, b) -> Long.compare(stamp(a), stamp(b)));
        return out;
    }

    static long stamp(Path f) {
        String n = f.getFileName().toString();
        return Long.parseLong(n.substring(n.lastIndexOf('.') + 1));
    }

    static void prune(Path dir, String domain) throws IOException {
        List<Path> all = copies(dir, domain);
        for (int i = 0; i < all.size() - KEEP; i++) Files.delete(all.get(i));
    }

    /**
     * At every start: the copies the writers of before left in nginx's folder ({@code <site>.conf.backup.<ms>}) moved to
     * their site's history, the last three kept; what was moved, as "site: n". The second start: nothing.
     */
    public static List<String> ensureAtBoot(Path vhosts) {
        List<String> moved = new ArrayList<>();
        try {
            if (!Files.isDirectory(vhosts, LinkOption.NOFOLLOW_LINKS)) return moved;
            java.util.Map<String, List<Path>> bySite = new java.util.TreeMap<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(vhosts)) {
                for (Path f : ds) {
                    Matcher m = OLD_COPY.matcher(f.getFileName().toString());
                    if (m.matches() && Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) bySite.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(f);
                }
            }
            for (var e : bySite.entrySet()) {
                String domain = e.getKey();
                if (!VirtualHost.acceptableName(domain)) continue;
                Path dir = made(vhosts.toAbsolutePath().resolveSibling(FOLDER).resolve(domain));
                for (Path f : e.getValue()) {
                    Matcher m = OLD_COPY.matcher(f.getFileName().toString());
                    m.matches();
                    Path to = dir.resolve(domain + ".conf." + m.group(2));
                    if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) Files.delete(f);
                    else Files.move(f, to, StandardCopyOption.ATOMIC_MOVE);
                }
                prune(dir, domain);
                moved.add(domain + ": " + e.getValue().size());
            }
            if (!moved.isEmpty()) LOGGER.info("[VhostHistory] DONE: the copies of the sites' nginx files moved out of nginx's folder, the last "
                    + KEEP + " kept: " + String.join(", ", moved));
        } catch (Throwable t) {
            LOGGER.warning("[VhostHistory] not checked at this start: " + t.getMessage());
        }
        return moved;
    }
}
