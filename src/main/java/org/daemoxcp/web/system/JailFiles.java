package org.daemoxcp.web.system;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * A jail's files as the server's root reads and writes them (PHP-JAILS.md stage 4, 01/12/2026): never through a link.
 *
 * <p>The panel works on a jail from outside it, as the server's root. A jail's root, if it were ever someone's (a site's
 * PHP that broke out of its user inside the jail), could leave a link where the panel reads or writes: the jail's
 * php.ini pointing at the server's {@code /etc/master.passwd}, and the panel, outside the jail, would show or overwrite
 * the server's file. So every folder from the jail's root down is opened without following a link, and the file is
 * opened relative to the folder already open (openat; SecureDirectoryStream, measured on the VM: a link is refused):
 * there is no moment between a check and the use in which a folder can be swapped for a link. A file is replaced
 * through a new one of a random name in the same folder, created only if absent, then moved over it (renameat): a link
 * in its place is replaced, never followed. A link removed is the link itself.
 *
 * <p>The jail's root folder itself is the panel's ({@code /usr/local/daemoxcp_php/phpXY}, made by it, root's), so it is
 * opened as it is.
 */
public final class JailFiles {

    private JailFiles() {}

    /** The most a file read here may hold: php.ini, a pool, a log's end are far smaller. */
    static final long MAX_READ = 16L * 1024 * 1024;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Logger LOGGER = Logger.getLogger(JailFiles.class.getName());

    /** The path of the file below the root, checked: absolute, inside the root, no "." nor "..". */
    static Path relative(Path root, Path file) throws IOException {
        if (!root.isAbsolute() || !file.isAbsolute()) throw new IOException("not an absolute path: " + file);
        for (Path part : file) {
            String n = part.toString();
            if (n.equals("..") || n.equals(".")) throw new IOException("not a plain path: " + file);
        }
        if (!file.startsWith(root) || file.equals(root)) throw new IOException(file + " is not inside " + root);
        return root.relativize(file);
    }

    /** The folder, opened from the jail's root one step at a time, each without following a link. The caller closes it. */
    static SecureDirectoryStream<Path> open(Path root, Path dir) throws IOException {
        DirectoryStream<Path> first = Files.newDirectoryStream(root);
        if (!(first instanceof SecureDirectoryStream<Path> at)) {
            first.close();
            throw new IOException("this system opens no folder safely (no SecureDirectoryStream)");
        }
        if (dir.equals(root)) return at;
        SecureDirectoryStream<Path> current = at;
        try {
            for (Path part : relative(root, dir)) {
                SecureDirectoryStream<Path> next = current.newDirectoryStream(part, LinkOption.NOFOLLOW_LINKS);
                current.close();
                current = next;
            }
            return current;
        } catch (NoSuchFileException e) {
            // A folder that is not there is "not there" (a file of a jail not made yet), not a link: said as such.
            current.close();
            throw e;
        } catch (IOException e) {
            current.close();
            throw new IOException(dir + " not opened without a link on the way: " + e.getMessage(), e);
        }
    }

    /** The file's attributes in the open folder, without following a link; null when it is not there. */
    static BasicFileAttributes attributes(SecureDirectoryStream<Path> d, Path name) throws IOException {
        try {
            return d.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /** True when the file is there and is a regular file (a link is not). */
    public static boolean isFile(Path root, Path file) {
        try (SecureDirectoryStream<Path> d = open(root, file.getParent())) {
            BasicFileAttributes a = attributes(d, file.getFileName());
            return a != null && a.isRegularFile();
        } catch (IOException e) {
            return false;
        }
    }

    /** A file larger than the reader accepts: never read whole. */
    public static final class TooLarge extends IOException {
        public final long limit;

        TooLarge(Path file, long limit) {
            super(file + " is larger than " + limit + " bytes");
            this.limit = limit;
        }
    }

    /** The file's bytes: refused if it is a link or not a regular file, or larger than MAX_READ. */
    public static byte[] readBytes(Path root, Path file) throws IOException {
        return readBytes(root, file, MAX_READ);
    }

    /** The file's bytes, at most {@code max} (TooLarge past it): refused if it is a link or not a regular file. */
    public static byte[] readBytes(Path root, Path file, long max) throws IOException {
        try (SecureDirectoryStream<Path> d = open(root, file.getParent())) {
            Path name = file.getFileName();
            BasicFileAttributes a = attributes(d, name);
            if (a == null) throw new NoSuchFileException(file.toString());
            if (!a.isRegularFile()) throw new IOException(file + " is not a regular file");
            if (a.size() > max) throw new TooLarge(file, max);
            try (SeekableByteChannel c = d.newByteChannel(name, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(a.size(), max));
                ByteBuffer b = ByteBuffer.allocate(64 * 1024);
                long total = 0;
                while (c.read(b) > 0) {
                    total += b.position();
                    if (total > max) throw new TooLarge(file, max);
                    out.write(b.array(), 0, b.position());
                    b.clear();
                }
                return out.toByteArray();
            }
        }
    }

    /** The file's text (UTF-8). */
    public static String read(Path root, Path file) throws IOException {
        return new String(readBytes(root, file), StandardCharsets.UTF_8);
    }

    /**
     * The file replaced by this text, in one step: a new file of a random name next to it (created only if absent),
     * given {@code permissions} ("rw-r--r--"; null keeps the file's own, or rw-r--r-- for a new one), then moved over
     * it. A link in its place is replaced, not followed. If anything fails, the file stays as it was. The new files an
     * earlier write left without their move (stopped in between) are removed first ({@link #removeLeftovers}).
     */
    public static void replace(Path root, Path file, String text, String permissions) throws IOException {
        replace(root, file, text, permissions, -1);
    }

    /**
     * The same, the new file also given this group (its number: a site's group, MYSQL-ACCOUNT-CERTS.md stage 3) before
     * it is moved over the old one, so that no moment shows the text with another group; -1 keeps root's.
     */
    public static void replace(Path root, Path file, String text, String permissions, int gid) throws IOException {
        try (SecureDirectoryStream<Path> d = open(root, file.getParent())) {
            Path name = file.getFileName();
            removeLeftovers(d, name.toString(), Instant.now());
            Set<PosixFilePermission> want;
            if (permissions != null) {
                want = PosixFilePermissions.fromString(permissions);
            } else {
                BasicFileAttributes a = attributes(d, name);
                want = a != null && a.isRegularFile()
                        ? d.getFileAttributeView(name, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes().permissions()
                        : PosixFilePermissions.fromString("rw-r--r--");
            }
            Path tmp = Path.of("." + name + "." + HexFormat.of().formatHex(randomBytes()) + ".new");
            boolean moved = false;
            try {
                Set<OpenOption> create = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                try (SeekableByteChannel c = d.newByteChannel(tmp, create)) {
                    ByteBuffer b = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
                    while (b.hasRemaining()) c.write(b);
                }
                PosixFileAttributeView view = d.getFileAttributeView(tmp, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                if (gid >= 0) view.setGroup(root.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(String.valueOf(gid)));
                view.setPermissions(want);
                d.move(tmp, d, name);
                moved = true;
            } finally {
                if (!moved) {
                    try { d.deleteFile(tmp); } catch (IOException ignored) { }
                }
            }
        }
    }

    /** A new file with this text, only if no file (nor link) of that name is there: false when one is. */
    public static boolean createNew(Path root, Path file, String text, String permissions) throws IOException {
        try (SecureDirectoryStream<Path> d = open(root, file.getParent())) {
            Path name = file.getFileName();
            if (attributes(d, name) != null) return false;
            Set<OpenOption> create = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try (SeekableByteChannel c = d.newByteChannel(name, create)) {
                ByteBuffer b = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
                while (b.hasRemaining()) c.write(b);
            }
            d.getFileAttributeView(name, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                    .setPermissions(PosixFilePermissions.fromString(permissions == null ? "rw-r--r--" : permissions));
            return true;
        }
    }

    /** The file (or a link of that name) removed, never what a link points to: false when nothing was there. */
    public static boolean delete(Path root, Path file) throws IOException {
        try (SecureDirectoryStream<Path> d = open(root, file.getParent())) {
            if (attributes(d, file.getFileName()) == null) return false;
            d.deleteFile(file.getFileName());
            return true;
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    /**
     * The file's permissions set, if it is a regular file of root's (a link, or someone else's file, is left alone):
     * true when they changed.
     */
    public static boolean permissions(Path root, Path file, String permissions) throws IOException {
        try (SecureDirectoryStream<Path> d = open(root, file.getParent())) {
            Path name = file.getFileName();
            BasicFileAttributes b = attributes(d, name);
            if (b == null || !b.isRegularFile()) return false;
            PosixFileAttributeView v = d.getFileAttributeView(name, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            PosixFileAttributes a = v.readAttributes();
            if (!"root".equals(a.owner().getName())) return false;
            Set<PosixFilePermission> want = PosixFilePermissions.fromString(permissions);
            if (a.permissions().equals(want)) return false;
            v.setPermissions(want);
            return true;
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    /**
     * A folder's permissions set, if it is a folder of root's (a link, or someone else's folder, is left alone): true
     * when they changed.
     */
    public static boolean folderPermissions(Path root, Path folder, String permissions) throws IOException {
        try (SecureDirectoryStream<Path> d = open(root, folder.getParent())) {
            Path name = folder.getFileName();
            BasicFileAttributes b = attributes(d, name);
            if (b == null || !b.isDirectory()) return false;
            PosixFileAttributeView v = d.getFileAttributeView(name, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            PosixFileAttributes a = v.readAttributes();
            Set<PosixFilePermission> want = PosixFilePermissions.fromString(permissions);
            if (!"root".equals(a.owner().getName()) || a.permissions().equals(want)) return false;
            v.setPermissions(want);
            return true;
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    /** An entry of a folder: its name, whether it is a regular file or a folder (never a link), its size and time. */
    public record Entry(String name, boolean file, boolean folder, long size, long modified) {}

    /** The folder's entries whose names the filter takes; a link is listed as neither file nor folder. */
    public static List<Entry> list(Path root, Path dir, Predicate<String> names) throws IOException {
        List<Entry> out = new ArrayList<>();
        try (SecureDirectoryStream<Path> d = open(root, dir)) {
            for (Path p : d) {
                Path name = p.getFileName();
                if (!names.test(name.toString())) continue;
                BasicFileAttributes a = attributes(d, name);
                if (a == null) continue;
                out.add(new Entry(name.toString(), a.isRegularFile(), a.isDirectory(), a.size(), a.lastModifiedTime().toMillis()));
            }
        }
        return out;
    }

    /**
     * The new files of name's earlier writes left without their move ("." name "." 16 hex digits ".new", a real file,
     * older than AtomicReplace.LEFTOVER_AGE at now), removed from the open folder d: never through a path, so a link
     * on the way changes nothing. Links, folders, other names and younger files stay. Returns how many went; a folder
     * that cannot be read is no reason to stop the write. d's one listing is spent here.
     */
    static int removeLeftovers(SecureDirectoryStream<Path> d, String name, Instant now) {
        Pattern leftover = Pattern.compile("\\." + Pattern.quote(name) + "\\.[0-9a-f]{16}\\.new");
        int removed = 0;
        try {
            List<Path> old = new ArrayList<>();
            for (Path entry : d) {
                Path f = entry.getFileName();
                if (!leftover.matcher(f.toString()).matches()) continue;
                BasicFileAttributes a = attributes(d, f);
                if (a == null || !a.isRegularFile() || a.lastModifiedTime().toInstant().plus(AtomicReplace.LEFTOVER_AGE).isAfter(now)) continue;
                old.add(f);
            }
            for (Path f : old) {
                try {
                    d.deleteFile(f);
                    removed++;
                } catch (NoSuchFileException gone) { /* removed meanwhile */ }
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[JailFiles] Cannot look for unfinished copies of " + name + ": " + e.getClass().getSimpleName());
        }
        if (removed > 0) LOGGER.info("[JailFiles] " + removed + " unfinished copies of " + name + " removed");
        return removed;
    }

    private static byte[] randomBytes() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return b;
    }
}
