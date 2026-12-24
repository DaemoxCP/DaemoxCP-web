package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The file manager's operations on a site's files, in a process of their own (26/11/2026, stage 0 of
 * PRIVILEGE-SEPARATION.md). SiteFiles starts it as the site's own user, so a link the site planted gives only what
 * that user could already reach; as root only for a site with no user of its own, where nobody else writes.
 *
 * <p>It never follows a symbolic link, whoever runs it. Every folder is opened from the one above it
 * ({@link SecureDirectoryStream}, openat with O_NOFOLLOW), so between the check and the action nobody can put a link
 * in the way:
 * <ul>
 *   <li>a link in the path is refused, never crossed;</li>
 *   <li>deleting a folder deletes the links inside it, never what they point to (the panel used to empty the target
 *       of a link, as root: measured on the VM with build 243);</li>
 *   <li>reading, saving, renaming act on the entry itself: a link is refused, or moved as a link.</li>
 * </ul>
 *
 * <p>The command line: {@code <op> <public_html> <path> [<name>] [private|shared] [<copies folder>] [<options>]}, the
 * options a JSON object; a file's bytes on standard input; one JSON object on standard output, with {@code success} and,
 * on a refusal, a {@code code} that the panel turns into a sentence.
 *
 * <p>Since 23/12/2026 also: permissions (chmod), moving and copying, looking for a name, taking a file away and bringing
 * one in, a piece at a time, opening a .zip, and the previous versions of a file. What it lets a file's permissions be is {@link #allowedMode}: never anything for the others
 * on this server, never writable by the web server.
 */
public final class SiteFilesWorker {

    /** The editor's limit, as before. */
    public static final long MAX_READ = 2L * 1024 * 1024;
    /** The largest text that can be saved, as before. */
    public static final int MAX_WRITE = 8_000_000;
    /** The deepest tree a delete walks into. */
    static final int MAX_DEPTH = 256;
    /** The most entries of one folder that are listed: the page says when there are more. */
    static final int MAX_LISTED = 5000;
    /** The most names a search gives back, and how long it may look (ms). */
    static final int MAX_FOUND = 300;
    static final long MAX_SEARCH_MS = 20_000;
    /** The most entries one copy, or one change of permissions, goes through. */
    static final int MAX_ENTRIES = 200_000;
    /** The most of a file one answer carries (its bytes, before base64). */
    public static final int MAX_CHUNK = 4 * 1024 * 1024;
    /** The largest file that can be brought in, and what must stay free on the disk after it. */
    public static final long MAX_UPLOAD = 4L * 1024 * 1024 * 1024;
    static final long KEPT_FREE = 1024L * 1024 * 1024;
    /** A file being brought in: in the copies' folder, outside public_html, under a name of its own until it is whole. */
    static final String PART_PREFIX = ".upload-";
    private static final Pattern UPLOAD_ID = Pattern.compile("[0-9a-f]{32}");
    /** A part left there this long is of an upload nobody will finish. */
    static final long PART_TTL_MS = 24L * 60 * 60 * 1000;
    /** The previous versions kept of one file: the oldest beyond them is removed when another is made. */
    static final int MAX_COPIES = 10;
    /**
     * A copy, or what comes out of an archive, on its way: in the folder it goes to, under a name of its own, until it is
     * whole. A worker stopped halfway leaves it (SiteFiles removes it then); one a day old is nobody's any more.
     */
    static final String MAKING_PREFIX = ".partial-";
    static final Pattern MAKING = Pattern.compile("\\.partial-[0-9a-f]{32}");
    /** What an archive may hold, once out of it. */
    static final long MAX_EXTRACTED = 20L * 1024 * 1024 * 1024;

    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

    private SiteFilesWorker() {}

    /** A refusal with its code: the panel turns the code into a sentence (FilesApi). */
    static final class Refused extends Exception {
        final String code;
        Refused(String code) { super(code, null, false, false); this.code = code; }
    }

    // ===================== paths =====================

    /** The path from public_html, one name per folder: no "..", no empty name, nothing outside. A backslash is a letter of a name. */
    static List<String> components(String rel) throws Refused {
        List<String> out = new ArrayList<>();
        if (rel == null) return out;
        for (String c : rel.split("/")) {
            if (c.isEmpty() || c.equals(".")) continue;
            if (c.equals("..") || c.indexOf('\0') >= 0 || c.length() > 255) throw new Refused("outside");
            out.add(c);
        }
        return out;
    }

    /**
     * A new name: no slash, not "." or "..", not empty, no control character, at most 255 bytes (the file system's own
     * limit: an accented letter is two). Null when it is not one.
     */
    static String safeName(String name) {
        if (name == null) return null;
        name = name.trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) return null;
        if (name.contains("/") || name.contains("\\") || odd(name) || name.chars().anyMatch(Character::isISOControl)) return null;
        return name.getBytes(StandardCharsets.UTF_8).length > 255 ? null : name;
    }

    // ===================== names that are not UTF-8 =====================

    /**
     * Whether a name has bytes that are not UTF-8: an old site's, in Latin-1. Each of those bytes (0x80 to 0xFF) is one
     * character of U+EF80 to U+EFFF here and on the page, a range no alphabet uses.
     */
    static boolean odd(String name) {
        return name.chars().anyMatch(c -> c >= 0xEF80 && c <= 0xEFFF);
    }

    /**
     * An entry's name, from which {@link #pathOf} finds the same entry again, whatever its bytes are. As Java's own string
     * such a name lost them: until 23/12/2026 the entry was not found, and a copy went on without it.
     */
    static String nameOf(Path p) {
        String s = p.getFileName().toString();
        if (s.indexOf('\uFFFD') < 0 && !odd(s)) return s;
        // The path's bytes, which only its URI gives.
        String uri = p.getFileName().toUri().getRawPath();
        while (uri.endsWith("/")) uri = uri.substring(0, uri.length() - 1);
        uri = uri.substring(uri.lastIndexOf('/') + 1);
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (int i = 0; i < uri.length(); i++) {
            if (uri.charAt(i) != '%') { raw.write(uri.charAt(i)); continue; }
            raw.write(Integer.parseInt(uri.substring(i + 1, i + 3), 16));
            i += 2;
        }
        return named(raw.toByteArray());
    }

    /** These bytes as a name: their UTF-8 where they are, {@link #odd} characters where they are not. Pure. */
    static String named(byte[] b) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < b.length; ) {
            int c = b[i] & 0xFF, length = c < 0x80 ? 1 : c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : 2;
            String text = i + length > b.length ? null : strictUtf8(java.util.Arrays.copyOfRange(b, i, i + length));
            // A character of the range itself is written by its bytes too, or it would be taken for one of them.
            if (text == null || odd(text)) { out.append((char) (0xEF00 + c)); i++; }
            else { out.append(text); i += length; }
        }
        return out.toString();
    }

    /** A name for people: its odd bytes as the Latin-1 letters they were on an old site. Pure. */
    public static String readable(String name) {
        StringBuilder out = new StringBuilder();
        for (char c : name.toCharArray()) out.append(c < 0xEF80 || c > 0xEFFF ? c : c < 0xEFA0 ? '_' : (char) (c & 0xFF));
        return out.toString();
    }

    /** The path of a name in its folder, with the bytes {@link #nameOf} read. */
    static Path pathOf(String name) {
        if (!odd(name)) return Path.of(name);
        StringBuilder uri = new StringBuilder("file:///");
        for (int i = 0; i < name.length(); ) {
            int c = name.codePointAt(i);
            i += Character.charCount(c);
            if (c >= 0xEF80 && c <= 0xEFFF) uri.append(String.format("%%%02X", c & 0xFF));
            else for (byte x : Character.toString(c).getBytes(StandardCharsets.UTF_8)) uri.append(String.format("%%%02X", x & 0xFF));
        }
        return Path.of(java.net.URI.create(uri.toString())).getFileName();
    }

    // ===================== permissions =====================

    /**
     * The permissions a file or a folder of a site may be given, as three octal digits; null when they are not these.
     * <ul>
     *   <li>the owner always reads (and enters a folder): without it the site and this page lose the file;</li>
     *   <li>the group is the web server's: it reads, or nothing. It never writes: a hole in the web server must not
     *       change the sites;</li>
     *   <li>the others are the other sites on this server: nothing, ever, for a site with its own user. A site without
     *       one ({@code privateModes} false) is read by its PHP as "others", so there they may read;</li>
     *   <li>three digits: never setuid, setgid or sticky.</li>
     * </ul>
     */
    static Set<PosixFilePermission> allowedMode(String mode, boolean folder, boolean privateModes) {
        if (mode == null || !mode.matches("[0-7]{3}")) return null;
        int u = mode.charAt(0) - '0', g = mode.charAt(1) - '0', o = mode.charAt(2) - '0';
        if ((u & 4) == 0 || (folder && (u & 1) == 0)) return null;
        for (int x : new int[] { g, o }) {
            if ((x & 2) != 0) return null;
            // A folder that lists its names but lets nobody in, or a file that runs without being read: mistakes, both.
            if (x != 0 && (x & 4) == 0) return null;
            if (folder && x != 0 && x != 5) return null;
        }
        if (privateModes && o != 0) return null;
        StringBuilder b = new StringBuilder(9);
        for (int x : new int[] { u, g, o }) b.append((x & 4) != 0 ? 'r' : '-').append((x & 2) != 0 ? 'w' : '-').append((x & 1) != 0 ? 'x' : '-');
        return PosixFilePermissions.fromString(b.toString());
    }

    /** Whether a permission of an entry is wider than any the panel gives: the page says it, in words. */
    static boolean tooOpen(Set<PosixFilePermission> p, boolean privateModes) {
        return p.contains(PosixFilePermission.GROUP_WRITE) || p.contains(PosixFilePermission.OTHERS_WRITE)
                || (privateModes && (p.contains(PosixFilePermission.OTHERS_READ) || p.contains(PosixFilePermission.OTHERS_EXECUTE)));
    }

    /** Who runs this process: what belongs to it can be given other permissions, the rest cannot. */
    private static String me() { return System.getProperty("user.name", ""); }

    /** A file as it was when it was read or asked for: its size, its time and which file it is. */
    static String version(BasicFileAttributes a) {
        return a.size() + "-" + a.lastModifiedTime().toMillis() + "-" + (a.fileKey() == null ? "" : Integer.toHexString(a.fileKey().hashCode()));
    }

    /**
     * public_html opened as a folder: it must be one, not a link, with no link anywhere in its path (the sites' folder
     * and the site's folder belong to root, so nobody but root can change them).
     */
    static SecureDirectoryStream<Path> openJail(Path jail) throws IOException, Refused {
        BasicFileAttributes a;
        try {
            a = Files.readAttributes(jail, BasicFileAttributes.class, NOFOLLOW);
        } catch (NoSuchFileException e) {
            throw new Refused("site");
        }
        if (!a.isDirectory() || !jail.toRealPath().equals(jail)) throw new Refused("site");
        DirectoryStream<Path> ds = Files.newDirectoryStream(jail);
        if (ds instanceof SecureDirectoryStream<Path> sds) return sds;
        ds.close();
        throw new IOException("this system does not open folders relative to each other");
    }

    /** The attributes of an entry of a folder, without following it; null when there is no such entry. */
    static PosixFileAttributes attributes(SecureDirectoryStream<Path> dir, String name) throws IOException {
        try {
            return dir.getFileAttributeView(pathOf(name), PosixFileAttributeView.class, NOFOLLOW).readAttributes();
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /** A folder inside another one, opened without following a link. */
    static SecureDirectoryStream<Path> openDir(SecureDirectoryStream<Path> parent, String name) throws IOException, Refused {
        PosixFileAttributes a = attributes(parent, name);
        if (a == null) throw new Refused("noItem");
        if (a.isSymbolicLink()) throw new Refused("link");
        if (!a.isDirectory()) throw new Refused("notDir");
        try {
            return parent.newDirectoryStream(pathOf(name), NOFOLLOW);
        } catch (FileSystemException e) {
            // Checked a moment ago as a folder: something swapped it for a link in between.
            if (isLoop(e)) throw new Refused("link");
            throw e;
        }
    }

    /** Opens the folders of {@code comps} one inside the other, from public_html; the caller closes the result. */
    static SecureDirectoryStream<Path> walk(SecureDirectoryStream<Path> jail, List<String> comps) throws IOException, Refused {
        SecureDirectoryStream<Path> current = jail;
        try {
            for (String c : comps) {
                SecureDirectoryStream<Path> next = openDir(current, c);
                if (current != jail) current.close();
                current = next;
            }
            return current;
        } catch (IOException | Refused e) {
            if (current != jail) current.close();
            throw e;
        }
    }

    /**
     * An open refused because the entry is a link: ELOOP ("Too many levels of symbolic links") as POSIX says, or
     * EMLINK ("Too many links"), which FreeBSD's open(2) gives for O_NOFOLLOW on a link.
     */
    static boolean isLoop(FileSystemException e) {
        String r = e.getReason();
        return r != null && (r.contains("symbolic links") || r.contains("Too many links"));
    }

    /** Files and folders the worker creates: private for an isolated site (as SiteUser sets them), open otherwise. */
    static FileAttribute<Set<PosixFilePermission>> mode(boolean dir, boolean privateModes) {
        String m = privateModes ? (dir ? "rwxr-x---" : "rw-r-----") : (dir ? "rwxr-xr-x" : "rw-r--r--");
        return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(m));
    }

    // ===================== operations =====================

    /** One entry as the page shows it. */
    private static JSONObject entry(String name, PosixFileAttributes a, boolean privateModes) {
        JSONObject o = new JSONObject().put("name", name)
                .put("dir", a.isDirectory())
                .put("link", a.isSymbolicLink())
                .put("size", a.isRegularFile() ? a.size() : 0)
                .put("modified", a.lastModifiedTime().toMillis())
                .put("perms", PosixFilePermissions.toString(a.permissions()))
                .put("octal", octal(a.permissions()))
                .put("owner", a.owner().getName())
                .put("group", a.group().getName())
                .put("mine", me().equals(a.owner().getName()));
        // Neither a file, nor a folder, nor a link: a socket, a FIFO. Shown, never opened.
        if (a.isOther()) o.put("other", true);
        if (odd(name)) o.put("odd", true);
        if (!a.isSymbolicLink() && tooOpen(a.permissions(), privateModes)) o.put("open", true);
        return o;
    }

    /** The entries of a folder, folders first, by name, and the folder itself. */
    public static JSONObject list(Path jailPath, String rel, boolean privateModes) throws IOException, Refused {
        List<String> comps = components(rel);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, comps);
            try {
                List<JSONObject> items = new ArrayList<>();
                boolean more = false;
                for (Path p : dir) {
                    if (items.size() == MAX_LISTED) { more = true; break; }
                    String name = nameOf(p);
                    PosixFileAttributes a = attributes(dir, name);
                    if (a != null) items.add(entry(name, a, privateModes));
                }
                items.sort((x, y) -> {
                    boolean dx = x.getBoolean("dir"), dy = y.getBoolean("dir");
                    if (dx != dy) return dx ? -1 : 1;
                    return x.getString("name").compareToIgnoreCase(y.getString("name"));
                });
                JSONObject self = entry(comps.isEmpty() ? "" : comps.get(comps.size() - 1),
                        dir.getFileAttributeView(PosixFileAttributeView.class).readAttributes(), privateModes);
                return new JSONObject().put("success", true).put("path", String.join("/", comps)).put("entries", new JSONArray(items))
                        .put("folder", self).put("more", more).put("shared", !privateModes);
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /** A text file, for the editor. */
    public static JSONObject read(Path jailPath, String rel) throws IOException, Refused {
        List<String> comps = components(rel);
        if (comps.isEmpty()) throw new Refused("notFile");
        String name = comps.get(comps.size() - 1);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, comps.subList(0, comps.size() - 1));
            try {
                PosixFileAttributes a = attributes(dir, name);
                if (a == null) throw new Refused("noItem");
                if (a.isSymbolicLink()) throw new Refused("link");
                if (!a.isRegularFile()) throw new Refused("notFile");
                if (a.size() > MAX_READ) throw new Refused("tooBig");
                byte[] data;
                try (SeekableByteChannel ch = open(dir, name, Set.of(StandardOpenOption.READ, NOFOLLOW))) {
                    data = readUpTo(ch, MAX_READ + 1);
                }
                if (data.length > MAX_READ) throw new Refused("tooBig");
                if (looksBinary(data)) throw new Refused("binary");
                // A text that is not UTF-8 (an old site's, in Latin-1) is opened as what it is and saved back the same:
                // read as UTF-8, every accented letter became a question mark, and saving wrote them that way.
                String text = strictUtf8(data);
                return new JSONObject().put("success", true).put("content", text != null ? text : new String(data, StandardCharsets.ISO_8859_1))
                        .put("charset", text != null ? "utf-8" : "iso-8859-1").put("name", name).put("version", version(a))
                        .put("writable", me().equals(a.owner().getName()) ? a.permissions().contains(PosixFilePermission.OWNER_WRITE) : root());
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /** Root writes whatever the permissions say: only for a site without a user of its own. */
    private static boolean root() { return "root".equals(me()); }

    /** The text of these bytes when they are UTF-8 to the last one; null when they are not. */
    static String strictUtf8(byte[] data) {
        try {
            CharBuffer c = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data));
            return c.toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** A text sent by the page, in UTF-8, written in the file's own charset; refused when it has a letter that has none. */
    static byte[] inCharset(byte[] utf8, String charset) throws Refused {
        if (!"iso-8859-1".equals(charset)) return utf8;
        try {
            Charset latin = StandardCharsets.ISO_8859_1;
            ByteBuffer b = latin.newEncoder().onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(new String(utf8, StandardCharsets.UTF_8)));
            byte[] out = new byte[b.remaining()];
            b.get(out);
            return out;
        } catch (CharacterCodingException e) {
            throw new Refused("charset");
        }
    }

    /**
     * Saves a text file; the previous version first goes into {@code backups}, outside public_html, when there is one
     * and the file is not empty. The answer says where the copy went ({@code copy}), or that it could not be made.
     * {@code version} is the file as it was opened: changed since by someone else, it is refused ({@code stale}) and the
     * page asks; empty, it is not looked at.
     *
     * <p>The new text is written whole beside the copies, and takes the old one's place in one move ({@link #inOneMove}):
     * with the disk full, or the current gone in the middle, the site keeps the file it had. Until 23/12/2026 it was
     * written over the old one, emptied first.
     */
    public static JSONObject save(Path jailPath, String rel, byte[] content, boolean privateModes, Path backups, String version) throws IOException, Refused {
        List<String> comps = components(rel);
        if (comps.isEmpty()) throw new Refused("notFile");
        String name = comps.get(comps.size() - 1);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, comps.subList(0, comps.size() - 1));
            try {
                PosixFileAttributes a = attributes(dir, name);
                JSONObject r = new JSONObject().put("success", true);
                if (a != null) {
                    if (a.isSymbolicLink()) throw new Refused("link");
                    if (!a.isRegularFile()) throw new Refused("notFile");
                    if (!version.isEmpty() && !version.equals(version(a))) throw new Refused("stale");
                    if (!root() && me().equals(a.owner().getName()) && !a.permissions().contains(PosixFilePermission.OWNER_WRITE))
                        throw new Refused("readOnly");
                    if (a.size() > 0 && backups != null) {
                        String copy = backup(dir, name, copyName(comps), backups, privateModes);
                        if (copy != null) r.put("copy", copy); else r.put("copyFailed", true);
                    }
                }
                if (!inOneMove(dir, name, a, content, privateModes, backups)) {
                    // Over the file itself: never emptied for a text there is no room for.
                    if (Files.getFileStore(jailPath).getUsableSpace() < content.length) throw new Refused("noSpace");
                    Set<OpenOption> opts = Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, NOFOLLOW);
                    try (SeekableByteChannel ch = dir.newByteChannel(pathOf(name), opts, mode(false, privateModes))) {
                        ByteBuffer b = ByteBuffer.wrap(content);
                        while (b.hasRemaining()) ch.write(b);
                    } catch (FileSystemException e) {
                        if (isLoop(e)) throw new Refused("link");
                        throw e;
                    }
                }
                PosixFileAttributes now = attributes(dir, name);
                return now == null ? r : r.put("version", version(now));
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /**
     * The text written in a file of its own in the copies' folder, on the disk to its last byte, then moved to its place,
     * with the owner, the group and the permissions of the file it takes the place of. False when it cannot be done so
     * and nothing was changed: no copies' folder, or on another file system, or a file of someone else's, which would
     * change hands. A failure leaves the site's file as it was.
     */
    private static boolean inOneMove(SecureDirectoryStream<Path> dir, String name, PosixFileAttributes was, byte[] content, boolean privateModes,
                                     Path copies) throws IOException, Refused {
        if (copies == null || (was != null && !root() && !me().equals(was.owner().getName()))) return false;
        if (!Files.isDirectory(copies, NOFOLLOW) || !copies.toRealPath().equals(copies)) return false;
        byte[] r = new byte[16];
        new java.security.SecureRandom().nextBytes(r);
        String part = PART_PREFIX + java.util.HexFormat.of().formatHex(r);
        try (SecureDirectoryStream<Path> parts = secure(copies)) {
            boolean done = false;
            try {
                try (SeekableByteChannel ch = parts.newByteChannel(pathOf(part), Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, NOFOLLOW),
                        mode(false, privateModes))) {
                    ByteBuffer b = ByteBuffer.wrap(content);
                    while (b.hasRemaining()) ch.write(b);
                    onDisk(ch);
                }
                if (!sameHands(parts, part, dir, was)) return false;
                if (was != null) setMode(parts, part, was.permissions());
                try {
                    parts.move(pathOf(part), dir, pathOf(name));
                } catch (FileSystemException e) {
                    // A folder the site may not write in, with a file it may: only in place.
                    if (e instanceof AccessDeniedException || String.valueOf(e.getReason()).contains("not permitted")) return false;
                    throw e;
                }
                return done = true;
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                return false;
            } finally {
                if (!done) remove(parts, part);
            }
        }
    }

    /**
     * The owner and the group a file brought to its place must have: those of the one it takes the place of ({@code was}),
     * or, new, the folder's group as every new file has. False when they cannot be given.
     */
    private static boolean sameHands(SecureDirectoryStream<Path> parts, String part, SecureDirectoryStream<Path> dir, PosixFileAttributes was) throws IOException {
        PosixFileAttributes now = attributes(parts, part);
        if (now == null) return false;
        PosixFileAttributeView v = parts.getFileAttributeView(pathOf(part), PosixFileAttributeView.class, NOFOLLOW);
        java.nio.file.attribute.GroupPrincipal group = was != null ? was.group() : dir.getFileAttributeView(PosixFileAttributeView.class).readAttributes().group();
        try {
            if (!now.group().equals(group)) v.setGroup(group);
            if (was != null && root() && !now.owner().equals(was.owner())) v.setOwner(was.owner());
            return true;
        } catch (FileSystemException e) {
            return false;
        }
    }

    /** What was written, on the disk: before the move that makes it the site's file. */
    private static void onDisk(SeekableByteChannel ch) throws IOException {
        if (ch instanceof java.nio.channels.FileChannel f) f.force(true);
    }

    private static void remove(SecureDirectoryStream<Path> dir, String name) {
        try {
            dir.deleteFile(pathOf(name));
        } catch (IOException e) {
            // Already gone; one left is removed with the uploads nobody finished.
        }
    }

    /**
     * What the copies of a file are called, before their time: its path with "_" for the slashes (its end, when it is
     * longer than a name can be), and eight digits of the path's own hash, so that "a/b_c" and "a_b/c" are not taken one
     * for the other when the previous versions are shown.
     */
    static String copyName(List<String> comps) {
        String flat = String.join("_", comps).replaceAll("[\uEF80-\uEFFF]", "_");
        while (flat.getBytes(StandardCharsets.UTF_8).length > 180) flat = flat.substring(flat.offsetByCodePoints(0, 1));
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(String.join("/", comps).getBytes(StandardCharsets.UTF_8));
            return flat + "." + java.util.HexFormat.of().formatHex(h, 0, 4) + ".bak.";
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The times (ms) of the copies of a file in the copies' folder, the newest first. */
    private static List<Long> copyTimes(SecureDirectoryStream<Path> copies, String prefix) {
        List<Long> times = new ArrayList<>();
        for (String n : names(copies))
            if (n.startsWith(prefix) && n.substring(prefix.length()).matches("[0-9]{10,16}")) times.add(Long.parseLong(n.substring(prefix.length())));
        times.sort(java.util.Comparator.reverseOrder());
        return times;
    }

    /**
     * The copy of the previous version, in the copies' folder: never over an entry that is there, never through a link.
     * The last {@link #MAX_COPIES} of each file are kept. Null when it could not be made.
     */
    static String backup(SecureDirectoryStream<Path> dir, String name, String prefix, Path backups, boolean privateModes) {
        try {
            BasicFileAttributes b = Files.readAttributes(backups, BasicFileAttributes.class, NOFOLLOW);
            if (!b.isDirectory() || !backups.toRealPath().equals(backups)) return null;
            try (SecureDirectoryStream<Path> target = secure(backups)) {
                String copyName = prefix + System.currentTimeMillis();
                try (SeekableByteChannel in = open(dir, name, Set.of(StandardOpenOption.READ, NOFOLLOW))) {
                    if (Files.getFileStore(backups).getUsableSpace() - in.size() < KEPT_FREE / 4) return null;
                    try (SeekableByteChannel out = target.newByteChannel(pathOf(copyName),
                            Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, NOFOLLOW), mode(false, privateModes))) {
                        pour(in, out);
                    }
                }
                // A stream gives its entries once: another one to look at what is there now.
                try (SecureDirectoryStream<Path> again = secure(backups)) {
                    List<Long> times = copyTimes(again, prefix);
                    for (int i = MAX_COPIES; i < times.size(); i++) target.deleteFile(pathOf(prefix + times.get(i)));
                } catch (IOException e) {
                    // The copy was made: one too many is no reason to say it was not.
                }
                return backups.resolve(copyName).toString();
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** The previous versions kept of a file: when each was replaced and its size, the newest first. */
    public static JSONObject versions(String rel, Path copies) throws IOException, Refused {
        List<String> comps = components(rel);
        if (comps.isEmpty()) throw new Refused("notFile");
        JSONArray out = new JSONArray();
        if (copies == null || !Files.isDirectory(copies, NOFOLLOW)) return new JSONObject().put("success", true).put("versions", out);
        String prefix = copyName(comps);
        List<Long> times;
        try (SecureDirectoryStream<Path> d = secure(copies)) {
            times = copyTimes(d, prefix);
        }
        try (SecureDirectoryStream<Path> d = secure(copies)) {
            for (long t : times) {
                PosixFileAttributes a = attributes(d, prefix + t);
                if (a != null && a.isRegularFile()) out.put(new JSONObject().put("time", t).put("size", a.size()));
            }
        }
        return new JSONObject().put("success", true).put("versions", out);
    }

    /** The text of a previous version, for the editor: the administrator sees it and saves it, or does not. */
    public static JSONObject readVersion(String rel, long time, Path copies) throws IOException, Refused {
        List<String> comps = components(rel);
        if (comps.isEmpty()) throw new Refused("notFile");
        if (copies == null || !Files.isDirectory(copies, NOFOLLOW)) throw new Refused("noItem");
        String copy = copyName(comps) + time;
        try (SecureDirectoryStream<Path> d = secure(copies)) {
            PosixFileAttributes a = attributes(d, copy);
            if (a == null) throw new Refused("noItem");
            if (!a.isRegularFile()) throw new Refused("notFile");
            if (a.size() > MAX_READ) throw new Refused("tooBig");
            byte[] data;
            try (SeekableByteChannel ch = open(d, copy, Set.of(StandardOpenOption.READ, NOFOLLOW))) {
                data = readUpTo(ch, MAX_READ + 1);
            }
            if (data.length > MAX_READ) throw new Refused("tooBig");
            if (looksBinary(data)) throw new Refused("binary");
            String text = strictUtf8(data);
            return new JSONObject().put("success", true).put("content", text != null ? text : new String(data, StandardCharsets.ISO_8859_1))
                    .put("charset", text != null ? "utf-8" : "iso-8859-1");
        }
    }

    /** A new empty file, or a new folder, inside a folder. */
    public static JSONObject create(Path jailPath, String rel, String rawName, boolean folder, boolean privateModes) throws IOException, Refused {
        List<String> comps = components(rel);
        String name = safeName(rawName);
        if (name == null) throw new Refused("badName");
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir;
            try {
                dir = walk(jail, comps);
            } catch (Refused e) {
                throw "notDir".equals(e.code) || "noItem".equals(e.code) ? new Refused("notFolder") : e;
            }
            try {
                if (attributes(dir, name) != null) throw new Refused("exists");
                if (!folder) {
                    try (SeekableByteChannel ch = dir.newByteChannel(pathOf(name),
                            Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, NOFOLLOW), mode(false, privateModes))) {
                        // empty
                    } catch (FileAlreadyExistsException e) {
                        throw new Refused("exists");
                    }
                } else {
                    // The path was opened folder by folder a moment ago; if someone swapped a folder for a link in
                    // between, the new folder is not found here and it is said.
                    Path byPath = jailPath;
                    for (String c : comps) byPath = byPath.resolve(pathOf(c));
                    try {
                        makeFolder(dir, byPath, name, privateModes);
                    } catch (FileAlreadyExistsException e) {
                        throw new Refused("exists");
                    }
                }
                return new JSONObject().put("success", true);
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /** Renames an entry in its folder: a link is renamed as a link. */
    public static JSONObject rename(Path jailPath, String rel, String rawName) throws IOException, Refused {
        List<String> comps = components(rel);
        if (comps.isEmpty()) throw new Refused("isRoot");
        String newName = safeName(rawName);
        if (newName == null) throw new Refused("badName");
        String name = comps.get(comps.size() - 1);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, comps.subList(0, comps.size() - 1));
            try {
                if (attributes(dir, name) == null) throw new Refused("noItem");
                if (attributes(dir, newName) != null) throw new Refused("nameTaken");
                dir.move(pathOf(name), dir, pathOf(newName));
                return new JSONObject().put("success", true);
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /** Deletes a file, a link (not what it points to) or a folder with everything in it, never crossing a link. */
    public static JSONObject delete(Path jailPath, String rel) throws IOException, Refused { return delete(jailPath, rel, false); }

    /** {@link #delete(Path, String)}; {@code single}: only one entry, a folder is refused ({@code isDir}): it may take long, and is a job (FileJobs). */
    static JSONObject delete(Path jailPath, String rel, boolean single) throws IOException, Refused {
        List<String> comps = components(rel);
        if (comps.isEmpty()) throw new Refused("isRoot");
        String name = comps.get(comps.size() - 1);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, comps.subList(0, comps.size() - 1));
            try {
                PosixFileAttributes a = attributes(dir, name);
                if (a == null) throw new Refused("noItem");
                if (single && a.isDirectory() && !a.isSymbolicLink()) throw new Refused("isDir");
                deleteEntry(dir, name, a, 0);
                return new JSONObject().put("success", true);
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    private static void deleteEntry(SecureDirectoryStream<Path> dir, String name, PosixFileAttributes a, int depth) throws IOException, Refused {
        if (a.isDirectory() && !a.isSymbolicLink()) {
            if (depth >= MAX_DEPTH) throw new Refused("tooDeep");
            try (SecureDirectoryStream<Path> sub = openDir(dir, name)) {
                List<String> names = new ArrayList<>();
                for (Path p : sub) names.add(nameOf(p));
                for (String n : names) {
                    PosixFileAttributes c = attributes(sub, n);
                    if (c != null) deleteEntry(sub, n, c, depth + 1);
                }
            }
            dir.deleteDirectory(pathOf(name));
        } else {
            // A file, or a link: unlinkat removes the entry itself.
            dir.deleteFile(pathOf(name));
        }
    }

    // ===================== permissions, on disk =====================

    /**
     * The permissions of one entry ({@code mode}), and with {@code inside} those of everything in a folder: the files'
     * {@code files}, the folders' {@code folders}. Links are never touched nor crossed. What belongs to someone else is
     * left as it is and counted ({@code left}): the page offers to give the site its files back.
     */
    public static JSONObject chmod(Path jailPath, String rel, String mode, boolean inside, String files, String folders, boolean privateModes)
            throws IOException, Refused {
        List<String> comps = components(rel);
        if (comps.isEmpty() && !inside) throw new Refused("isRoot");
        Set<PosixFilePermission> f = inside ? allowedMode(files, false, privateModes) : null;
        Set<PosixFilePermission> d = inside ? allowedMode(folders, true, privateModes) : null;
        if (inside && (f == null || d == null)) throw new Refused("badMode");
        int[] n = new int[2]; // changed, left
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            if (comps.isEmpty()) {
                // public_html itself keeps its own: closed to nginx, or to its owner, it would take the whole site away.
                chmodInside(jail, f, d, n, 0);
                return new JSONObject().put("success", true).put("changed", n[0]).put("left", n[1]);
            }
            String name = comps.get(comps.size() - 1);
            SecureDirectoryStream<Path> dir = walk(jail, comps.subList(0, comps.size() - 1));
            try {
                PosixFileAttributes a = attributes(dir, name);
                if (a == null) throw new Refused("noItem");
                if (a.isSymbolicLink()) throw new Refused("link");
                if (a.isOther() || (inside && !a.isDirectory())) throw new Refused("notFile");
                Set<PosixFilePermission> own = allowedMode(mode, a.isDirectory(), privateModes);
                if (own == null) throw new Refused("badMode");
                if (!root() && !me().equals(a.owner().getName())) throw new Refused("notMine");
                if (inside) {
                    // Its owner's own rights first, or a folder closed to it could not be entered.
                    if (!a.permissions().contains(PosixFilePermission.OWNER_READ) || !a.permissions().contains(PosixFilePermission.OWNER_EXECUTE))
                        setMode(dir, name, own);
                    try (SecureDirectoryStream<Path> sub = openDir(dir, name)) {
                        chmodInside(sub, f, d, n, 1);
                    }
                }
                setMode(dir, name, own);
                n[0]++;
                return new JSONObject().put("success", true).put("changed", n[0]).put("left", n[1]).put("octal", octal(own));
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    private static void chmodInside(SecureDirectoryStream<Path> dir, Set<PosixFilePermission> files, Set<PosixFilePermission> folders, int[] n, int depth)
            throws IOException, Refused {
        if (depth >= MAX_DEPTH) throw new Refused("tooDeep");
        for (String name : names(dir)) {
            PosixFileAttributes a = attributes(dir, name);
            if (a == null || a.isSymbolicLink() || a.isOther()) continue;
            if (n[0] + n[1] >= MAX_ENTRIES) throw new Refused("tooMany");
            if (!root() && !me().equals(a.owner().getName())) {
                n[1]++;
                continue;
            }
            if (a.isDirectory()) {
                if (!a.permissions().contains(PosixFilePermission.OWNER_READ) || !a.permissions().contains(PosixFilePermission.OWNER_EXECUTE))
                    setMode(dir, name, folders);
                try (SecureDirectoryStream<Path> sub = openDir(dir, name)) {
                    chmodInside(sub, files, folders, n, depth + 1);
                }
            }
            setMode(dir, name, a.isDirectory() ? folders : files);
            n[0]++;
        }
    }

    private static void setMode(SecureDirectoryStream<Path> dir, String name, Set<PosixFilePermission> mode) throws IOException, Refused {
        try {
            dir.getFileAttributeView(pathOf(name), PosixFileAttributeView.class, NOFOLLOW).setPermissions(mode);
        } catch (FileSystemException e) {
            if (isLoop(e)) throw new Refused("link");
            throw e;
        }
    }

    /** The names in a folder, read whole before anything is done to them. */
    private static List<String> names(SecureDirectoryStream<Path> dir) {
        List<String> names = new ArrayList<>();
        for (Path p : dir) names.add(nameOf(p));
        return names;
    }

    // ===================== moving and copying =====================

    /** Moves an entry into another folder of the site, with its name: a link is moved as a link. */
    public static JSONObject move(Path jailPath, String rel, String toRel) throws IOException, Refused {
        List<String> from = components(rel), to = components(toRel);
        if (from.isEmpty()) throw new Refused("isRoot");
        inItself(from, to);
        String name = from.get(from.size() - 1);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath); SecureDirectoryStream<Path> again = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, from.subList(0, from.size() - 1));
            try {
                if (attributes(dir, name) == null) throw new Refused("noItem");
                SecureDirectoryStream<Path> target = folder(again, to);
                try {
                    if (attributes(target, name) != null) throw new Refused("nameTaken");
                    dir.move(pathOf(name), target, pathOf(name));
                    return new JSONObject().put("success", true);
                } finally {
                    if (target != again) target.close();
                }
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /**
     * Copies a file, or a folder with what is in it, into a folder of the site; {@code name} is the copy's (empty: the
     * same). Links are not copied, and counted ({@code links}): a copy never reaches what one points to. The copies have
     * the permissions of what they come from, without what {@link #allowedMode} would not give. The copy has its name only
     * once it is whole ({@code given}: the name it is made under).
     */
    public static JSONObject copy(Path jailPath, String rel, String toRel, String rawName, boolean privateModes, String given) throws IOException, Refused {
        List<String> from = components(rel), to = components(toRel);
        if (from.isEmpty()) throw new Refused("isRoot");
        inItself(from, to);
        String name = from.get(from.size() - 1), as = rawName.isEmpty() ? name : safeName(rawName);
        if (as == null) throw new Refused("badName");
        try (SecureDirectoryStream<Path> jail = openJail(jailPath); SecureDirectoryStream<Path> again = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, from.subList(0, from.size() - 1));
            try {
                PosixFileAttributes a = attributes(dir, name);
                if (a == null) throw new Refused("noItem");
                if (a.isSymbolicLink()) throw new Refused("link");
                if (a.isOther()) throw new Refused("notFile");
                SecureDirectoryStream<Path> target = folder(again, to);
                try {
                    if (attributes(target, as) != null) throw new Refused("nameTaken");
                    int[] n = new int[2]; // copied, links
                    String making = makingName(given);
                    removeOldMaking(target);
                    whole(target, making, () -> {
                        copyEntry(dir, name, a, target, byPath(jailPath, to), making, privateModes, n, 0);
                        place(target, making, as);
                    });
                    return new JSONObject().put("success", true).put("copied", n[0]).put("links", n[1]);
                } finally {
                    if (target != again) target.close();
                }
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /** The folder an entry goes into: "not a folder" said as such. */
    private static SecureDirectoryStream<Path> folder(SecureDirectoryStream<Path> jail, List<String> comps) throws IOException, Refused {
        try {
            return walk(jail, comps);
        } catch (Refused e) {
            throw "notDir".equals(e.code) || "noItem".equals(e.code) ? new Refused("notFolder") : e;
        }
    }

    private static Path byPath(Path jailPath, List<String> comps) {
        Path p = jailPath;
        for (String c : comps) p = p.resolve(pathOf(c));
        return p;
    }

    @FunctionalInterface
    private interface Making {
        void run() throws IOException, Refused;
    }

    /**
     * Something new made as {@code making}, a name of its own, and brought to its place at the end of {@code work}: whole
     * or not at all. A failure halfway (the disk full, too many files, no more memory) takes away what was made.
     */
    private static void whole(SecureDirectoryStream<Path> target, String making, Making work) throws IOException, Refused {
        boolean done = false;
        try {
            work.run();
            done = true;
        } finally {
            if (!done) drop(target, making);
        }
    }

    /** The answer's field that says it: something made halfway could not be removed. */
    static final String LEFT_BEHIND = "leftBehind";
    private static final ThreadLocal<Boolean> leftBehind = ThreadLocal.withInitial(() -> false);

    /**
     * What was being made, removed; the reason it was not finished is what matters: what stays is said beside it, for the
     * log ({@link #LEFT_BEHIND}), and is on the page like any other folder.
     */
    private static boolean drop(SecureDirectoryStream<Path> target, String making) {
        boolean gone;
        try {
            PosixFileAttributes a = attributes(target, making);
            gone = a == null || dropped(target, making, a, 0);
        } catch (IOException e) {
            gone = false;
        }
        if (!gone) leftBehind.set(true);
        return gone;
    }

    /**
     * An entry made by a copy or an archive, removed with all it holds: a folder that came locked (550, like the one it
     * was copied from) is opened to its owner first, or its content could not be taken away. One entry that stays does not
     * keep the others.
     */
    private static boolean dropped(SecureDirectoryStream<Path> dir, String name, PosixFileAttributes a, int depth) {
        try {
            if (!a.isDirectory() || a.isSymbolicLink()) {
                dir.deleteFile(pathOf(name));
                return true;
            }
            if (depth >= MAX_DEPTH) return false;
            if (!a.permissions().containsAll(OPEN_TO_OWNER)) setMode(dir, name, OPEN_TO_OWNER);
            boolean all = true;
            try (SecureDirectoryStream<Path> sub = openDir(dir, name)) {
                for (String n : names(sub)) {
                    PosixFileAttributes c = attributes(sub, n);
                    if (c != null) all &= dropped(sub, n, c, depth + 1);
                }
            }
            if (all) dir.deleteDirectory(pathOf(name));
            return all;
        } catch (IOException | Refused left) {
            return false;
        }
    }

    private static final Set<PosixFilePermission> OPEN_TO_OWNER = PosixFilePermissions.fromString("rwx------");

    /** What was made, under the name it was made for; what somebody put there meanwhile is not touched. */
    private static void place(SecureDirectoryStream<Path> target, String making, String as) throws IOException, Refused {
        if (attributes(target, as) != null) throw new Refused("nameTaken");
        target.move(pathOf(making), target, pathOf(as));
    }

    /** Those of a day ago in this folder, of a worker that was stopped with the whole server: removed. */
    private static void removeOldMaking(SecureDirectoryStream<Path> target) {
        try (SecureDirectoryStream<Path> look = target.newDirectoryStream(Path.of("."), NOFOLLOW)) {
            for (String n : names(look)) {
                PosixFileAttributes a = MAKING.matcher(n).matches() ? attributes(target, n) : null;
                if (a != null && a.lastModifiedTime().toMillis() < System.currentTimeMillis() - PART_TTL_MS) dropped(target, n, a, 0);
            }
        } catch (IOException e) {
            // They are on the page, to delete.
        }
    }

    /** The name something is made under: the one the panel gave, which it removes if this process is stopped, or one of its own. */
    private static String makingName(String given) {
        return given != null && MAKING.matcher(given).matches() ? given : newMakingName();
    }

    static String newMakingName() {
        byte[] r = new byte[16];
        new java.security.SecureRandom().nextBytes(r);
        return MAKING_PREFIX + java.util.HexFormat.of().formatHex(r);
    }

    /** What a worker stopped halfway was making in a folder: removed. */
    public static JSONObject dropMaking(Path jailPath, String rel, String making) throws IOException, Refused {
        if (making == null || !MAKING.matcher(making).matches()) throw new Refused("usage");
        List<String> comps = components(rel);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = folder(jail, comps);
            try {
                return new JSONObject().put("success", drop(dir, making));
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /** A folder never goes inside itself. */
    private static void inItself(List<String> from, List<String> to) throws Refused {
        if (to.size() >= from.size() && to.subList(0, from.size()).equals(from)) throw new Refused("inItself");
    }

    private static void copyEntry(SecureDirectoryStream<Path> dir, String name, PosixFileAttributes a, SecureDirectoryStream<Path> target,
                                  Path targetPath, String as, boolean privateModes, int[] n, int depth) throws IOException, Refused {
        if (depth >= MAX_DEPTH) throw new Refused("tooDeep");
        if (n[0] >= MAX_ENTRIES) throw new Refused("tooMany");
        if (a.isSymbolicLink() || a.isOther()) {
            n[1]++;
            return;
        }
        Set<PosixFilePermission> mode = allowedMode(octal(a.permissions()), a.isDirectory(), privateModes);
        FileAttribute<Set<PosixFilePermission>> made = mode == null ? mode(a.isDirectory(), privateModes) : PosixFilePermissions.asFileAttribute(mode);
        if (a.isDirectory()) {
            Path path = targetPath.resolve(pathOf(as));
            makeFolder(target, targetPath, as, privateModes);
            try (SecureDirectoryStream<Path> from = openDir(dir, name)) {
                try (SecureDirectoryStream<Path> to = openDir(target, as)) {
                    for (String x : names(from)) {
                        PosixFileAttributes c = attributes(from, x);
                        if (c != null) copyEntry(from, x, c, to, path, x, privateModes, n, depth + 1);
                    }
                }
            }
            if (mode != null) setMode(target, as, mode);
        } else {
            if (Files.getFileStore(targetPath).getUsableSpace() - a.size() < KEPT_FREE) throw new Refused("noSpace");
            try (SeekableByteChannel in = open(dir, name, Set.of(StandardOpenOption.READ, NOFOLLOW));
                 SeekableByteChannel out = target.newByteChannel(pathOf(as), Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, NOFOLLOW), made)) {
                pour(in, out);
            }
        }
        n[0]++;
    }

    private static void pour(SeekableByteChannel in, SeekableByteChannel out) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(256 * 1024);
        while (in.read(buf) > 0) {
            buf.flip();
            while (buf.hasRemaining()) out.write(buf);
            buf.clear();
        }
    }

    // ===================== an archive opened =====================

    /**
     * A .zip of the site's files opened into {@code toRel}, a folder of the site; {@code rawName}, when not empty, a new
     * folder made there for it. First everything is read and checked, and nothing is written: every name stays inside the
     * folder (no "..", no path from the root, no name twice), nothing that is there is replaced, and what comes out fits.
     * Then it is written, each file with the site's normal permissions, never the archive's, in a folder of its own
     * ({@code given}: its name), and what came out goes to its place only when everything has. A link inside an archive
     * comes out as a small text file, never as a link.
     */
    public static JSONObject extract(Path jailPath, String rel, String toRel, String rawName, boolean privateModes, String given) throws IOException, Refused {
        List<String> from = components(rel), to = new ArrayList<>(components(toRel));
        if (from.isEmpty()) throw new Refused("notFile");
        String name = from.get(from.size() - 1), into = rawName.isEmpty() ? null : safeName(rawName);
        if (!rawName.isEmpty() && into == null) throw new Refused("badName");
        try (SecureDirectoryStream<Path> jail = openJail(jailPath); SecureDirectoryStream<Path> again = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, from.subList(0, from.size() - 1));
            try {
                PosixFileAttributes a = attributes(dir, name);
                if (a == null) throw new Refused("noItem");
                if (a.isSymbolicLink()) throw new Refused("link");
                if (!a.isRegularFile()) throw new Refused("notFile");
                SecureDirectoryStream<Path> target = folder(again, to);
                try {
                    if (into != null && attributes(target, into) != null) throw new Refused("nameTaken");
                    long[] n = new long[3]; // files, folders, bytes
                    long room = Math.min(MAX_EXTRACTED, Files.getFileStore(jailPath).getUsableSpace() - KEPT_FREE);
                    Charset names = StandardCharsets.UTF_8;
                    try {
                        archive(dir, name, names, into == null ? target : null, null, null, privateModes, n, room);
                    } catch (Refused e) {
                        // An archive made by Windows may write its accented names in the old way of its system.
                        if (!"notZip".equals(e.code) || !Charset.isSupported("IBM850")) throw e;
                        names = Charset.forName("IBM850");
                        java.util.Arrays.fill(n, 0);
                        archive(dir, name, names, into == null ? target : null, null, null, privateModes, n, room);
                    }
                    if (n[0] + n[1] == 0) throw new Refused("notZip");
                    Path byPath = byPath(jailPath, to);
                    Charset read = names;
                    String making = makingName(given);
                    removeOldMaking(target);
                    whole(target, making, () -> {
                        makeFolder(target, byPath, making, privateModes);
                        try (SecureDirectoryStream<Path> inside = openDir(target, making)) {
                            archive(dir, name, read, null, inside, byPath.resolve(making), privateModes, new long[3], room);
                        }
                        if (into != null) {
                            place(target, making, into);
                            return;
                        }
                        // Looked at whole first, then moved: what appeared there meanwhile stops it before anything moves.
                        for (boolean move : new boolean[] { false, true })
                            try (SecureDirectoryStream<Path> out = openDir(target, making)) {
                                bringIn(out, target, move, 0);
                            }
                        drop(target, making);
                    });
                    return new JSONObject().put("success", true).put("files", n[0]).put("folders", n[1]);
                } finally {
                    if (target != again) target.close();
                }
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /**
     * What came out of an archive, into the folder it was opened in: each entry moved, and a folder that is there already
     * joined. Without {@code move} only looked at: something of that name there is refused.
     */
    private static void bringIn(SecureDirectoryStream<Path> from, SecureDirectoryStream<Path> to, boolean move, int depth) throws IOException, Refused {
        if (depth >= MAX_DEPTH) throw new Refused("tooDeep");
        for (String x : names(from)) {
            PosixFileAttributes a = attributes(from, x), b = attributes(to, x);
            if (a == null) continue;
            if (b == null) {
                if (move) from.move(pathOf(x), to, pathOf(x));
            } else if (a.isDirectory() && b.isDirectory()) {
                try (SecureDirectoryStream<Path> f = openDir(from, x); SecureDirectoryStream<Path> t = openDir(to, x)) {
                    bringIn(f, t, move, depth + 1);
                }
            } else {
                throw new Refused("zipTaken");
            }
        }
    }

    /**
     * How many entries an archive says it has, in the record at its end (the .ZIP file format, 4.3.16; 4.3.14 for a large
     * one); -1 without that record: the file was cut short.
     */
    static long entriesSaid(SeekableByteChannel ch) throws IOException {
        long size = ch.size();
        int length = (int) Math.min(size, 22 + 65535);
        ByteBuffer end = piece(ch, size - length, length);
        for (int i = length - 22; i >= 0; i--) {
            if (end.getInt(i) != 0x06054b50 || i + 22 + Short.toUnsignedInt(end.getShort(i + 20)) > length) continue;
            int said = Short.toUnsignedInt(end.getShort(i + 10));
            long at = size - length + i;
            if (said != 0xFFFF || at < 20 + 56) return said;
            ByteBuffer where = piece(ch, at - 20, 20);
            long record = where.getInt(0) == 0x07064b50 ? where.getLong(8) : -1;
            if (record < 0 || record > at - 20 - 56) return said;
            ByteBuffer large = piece(ch, record, 56);
            return large.getInt(0) == 0x06064b50 ? large.getLong(32) : said;
        }
        return -1;
    }

    private static ByteBuffer piece(SeekableByteChannel ch, long at, int length) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        ch.position(at);
        while (b.hasRemaining()) if (ch.read(b) < 0) throw new java.io.EOFException();
        return b.flip();
    }

    /**
     * One pass over an archive: what is in it counted and checked ({@code target} null; {@code taken}, when not null, the
     * folder in which nothing of the archive may be there already), or written into {@code target}.
     */
    private static void archive(SecureDirectoryStream<Path> dir, String name, Charset names, SecureDirectoryStream<Path> taken,
                                SecureDirectoryStream<Path> target, Path targetPath, boolean privateModes, long[] n, long room) throws IOException, Refused {
        Set<String> files = new java.util.HashSet<>(), folders = new java.util.HashSet<>();
        byte[] buf = new byte[64 * 1024];
        long said, seen = 0;
        try (SeekableByteChannel ch = open(dir, name, Set.of(StandardOpenOption.READ, NOFOLLOW))) {
            said = entriesSaid(ch);
        } catch (java.io.EOFException e) {
            said = -1;
        }
        if (said < 0) throw new Refused("notZip");
        try (SeekableByteChannel ch = open(dir, name, Set.of(StandardOpenOption.READ, NOFOLLOW));
             java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(new java.io.BufferedInputStream(java.nio.channels.Channels.newInputStream(ch), 256 * 1024), names)) {
            for (java.util.zip.ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                seen++;
                String path = e.getName();
                // An archive's name goes to the site as it is or not at all: never cleaned.
                if (path.startsWith("/") || path.contains("\\") || path.contains("//")) throw new Refused("zipName");
                List<String> comps;
                try {
                    comps = components(path);
                } catch (Refused bad) {
                    throw new Refused("zipName");
                }
                for (String c : comps) if (!c.equals(safeName(c))) throw new Refused("zipName");
                if (comps.isEmpty()) continue;
                if (comps.size() > MAX_DEPTH) throw new Refused("tooDeep");
                if (n[0] + n[1] >= MAX_ENTRIES) throw new Refused("tooMany");
                boolean folder = e.isDirectory();
                for (int i = 1; i <= comps.size() - (folder ? 0 : 1); i++) {
                    String f = String.join("/", comps.subList(0, i));
                    if (files.contains(f)) throw new Refused("zipName");
                    if (!folders.add(f)) continue;
                    n[1]++;
                    if (taken != null && there(taken, comps.subList(0, i), true)) throw new Refused("zipTaken");
                    if (target != null) inParent(target, targetPath, comps.subList(0, i), (d, p, x) -> {
                        PosixFileAttributes b = attributes(d, x);
                        if (b == null) makeFolder(d, p, x, privateModes);
                        else if (!b.isDirectory()) throw new Refused("changed");
                    });
                }
                if (folder) continue;
                String f = String.join("/", comps);
                if (folders.contains(f) || !files.add(f)) throw new Refused("zipName");
                n[0]++;
                if (taken != null && there(taken, comps, false)) throw new Refused("zipTaken");
                if (target == null) {
                    for (int k; (k = zip.read(buf)) > 0; ) if ((n[2] += k) > room) throw new Refused("noSpace");
                } else {
                    inParent(target, targetPath, comps, (d, p, x) -> {
                        try (SeekableByteChannel out = d.newByteChannel(pathOf(x), Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, NOFOLLOW),
                                mode(false, privateModes))) {
                            for (int k; (k = zip.read(buf)) > 0; ) {
                                if ((n[2] += k) > room) throw new Refused("noSpace");
                                ByteBuffer b = ByteBuffer.wrap(buf, 0, k);
                                while (b.hasRemaining()) out.write(b);
                            }
                        }
                    });
                }
            }
            // The reading ends without a word at the first entry it cannot make out: fewer than the archive says is a
            // damaged one. An old program writes only the last 16 bits of a number above 65535.
            if (said != seen && said != (seen & 0xFFFF)) throw new Refused("notZip");
        } catch (java.util.zip.ZipException | java.io.EOFException | IllegalArgumentException e) {
            throw new Refused("notZip");
        }
    }

    @FunctionalInterface
    private interface InFolder {
        void run(SecureDirectoryStream<Path> dir, Path path, String name) throws IOException, Refused;
    }

    /** Something done with the last name of {@code comps}, inside the folder it is in, opened one level at a time. */
    private static void inParent(SecureDirectoryStream<Path> top, Path topPath, List<String> comps, InFolder what) throws IOException, Refused {
        SecureDirectoryStream<Path> dir = top;
        try {
            Path path = topPath;
            for (String c : comps.subList(0, comps.size() - 1)) {
                SecureDirectoryStream<Path> next = openDir(dir, c);
                if (dir != top) dir.close();
                dir = next;
                path = path.resolve(pathOf(c));
            }
            what.run(dir, path, comps.get(comps.size() - 1));
        } finally {
            if (dir != top) dir.close();
        }
    }

    /**
     * Whether an entry of an archive would meet one that is there: a file any entry, a folder only something that is not a
     * folder.
     */
    private static boolean there(SecureDirectoryStream<Path> top, List<String> comps, boolean folder) throws IOException, Refused {
        boolean[] found = new boolean[1];
        try {
            inParent(top, Path.of(""), comps, (d, p, x) -> {
                PosixFileAttributes a = attributes(d, x);
                found[0] = a != null && !(folder && a.isDirectory());
            });
        } catch (Refused | NoSuchFileException e) {
            // A folder on the way is not there yet: neither is what would be in it.
            return e instanceof Refused r && !"noItem".equals(r.code);
        }
        return found[0];
    }

    /** A folder made by its path (there is no mkdirat in Java), then looked for where it should be. */
    private static void makeFolder(SecureDirectoryStream<Path> dir, Path dirPath, String name, boolean privateModes) throws IOException, Refused {
        Files.createDirectory(dirPath.resolve(pathOf(name)), mode(true, privateModes));
        PosixFileAttributes a = attributes(dir, name);
        if (a == null || !a.isDirectory()) throw new Refused("changed");
    }

    // ===================== one entry =====================

    /** An entry as it is now: for its permissions, and before a file is taken away. */
    public static JSONObject stat(Path jailPath, String rel, boolean privateModes) throws IOException, Refused {
        List<String> comps = components(rel);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            if (comps.isEmpty())
                return new JSONObject().put("success", true).put("entry", entry("", jail.getFileAttributeView(PosixFileAttributeView.class).readAttributes(), privateModes))
                        .put("shared", !privateModes);
            SecureDirectoryStream<Path> dir = walk(jail, comps.subList(0, comps.size() - 1));
            try {
                String name = comps.get(comps.size() - 1);
                PosixFileAttributes a = attributes(dir, name);
                if (a == null) throw new Refused("noItem");
                return new JSONObject().put("success", true).put("entry", entry(name, a, privateModes)).put("shared", !privateModes);
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    // ===================== looking for a name =====================

    /** The entries under a folder whose name has {@code text} in it, whatever its case; links are named, never crossed. */
    public static JSONObject find(Path jailPath, String rel, String text, boolean privateModes) throws IOException, Refused {
        return find(jailPath, rel, text, privateModes, Set.of());
    }

    private static Set<String> names(JSONArray a) {
        Set<String> s = new java.util.HashSet<>();
        if (a != null) for (int i = 0; i < a.length(); i++) s.add(a.optString(i));
        return s;
    }

    /** {@link #find(Path, String, String, boolean)}, not into {@code without}: what the panel is making now. */
    static JSONObject find(Path jailPath, String rel, String text, boolean privateModes, Set<String> without) throws IOException, Refused {
        List<String> comps = components(rel);
        if (text == null || text.isBlank() || text.length() > 255) throw new Refused("badName");
        List<JSONObject> found = new ArrayList<>();
        boolean[] cut = new boolean[1];
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, comps);
            try {
                look(dir, String.join("/", comps), text.strip().toLowerCase(java.util.Locale.ROOT), found, cut,
                        System.nanoTime() + MAX_SEARCH_MS * 1_000_000L, 0, privateModes, without);
            } finally {
                if (dir != jail) dir.close();
            }
        }
        return new JSONObject().put("success", true).put("entries", new JSONArray(found)).put("more", cut[0]);
    }

    private static void look(SecureDirectoryStream<Path> dir, String at, String text, List<JSONObject> found, boolean[] cut, long until, int depth,
                             boolean privateModes, Set<String> without) throws IOException {
        List<String> folders = new ArrayList<>();
        for (Path p : dir) {
            if (found.size() >= MAX_FOUND || System.nanoTime() > until) { cut[0] = true; return; }
            String name = nameOf(p);
            PosixFileAttributes a = without.contains(name) ? null : attributes(dir, name);
            if (a == null) continue;
            if (name.toLowerCase(java.util.Locale.ROOT).contains(text))
                found.add(entry(name, a, privateModes).put("path", at.isEmpty() ? name : at + "/" + name));
            if (a.isDirectory()) folders.add(name);
        }
        if (depth + 1 >= MAX_DEPTH) { cut[0] |= !folders.isEmpty(); return; }
        folders.sort(String.CASE_INSENSITIVE_ORDER);
        for (String f : folders) {
            if (cut[0]) return;
            try (SecureDirectoryStream<Path> sub = openDir(dir, f)) {
                look(sub, at.isEmpty() ? f : at + "/" + f, text, found, cut, until, depth + 1, privateModes, without);
            } catch (AccessDeniedException | Refused e) {
                // A folder closed to the site, or gone meanwhile: the others are looked into.
            }
        }
    }

    // ===================== files taken away and brought in, a piece at a time =====================

    /**
     * A piece of a file, from {@code offset}, at most {@link #MAX_CHUNK} bytes, in base64, with its size and its version:
     * another file by the same name, or one written meanwhile, is refused ({@code stale}), so that nobody gets half of
     * one and half of the other.
     */
    public static JSONObject chunk(Path jailPath, String rel, long offset, String version) throws IOException, Refused {
        List<String> comps = components(rel);
        if (comps.isEmpty()) throw new Refused("notFile");
        String name = comps.get(comps.size() - 1);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, comps.subList(0, comps.size() - 1));
            try {
                PosixFileAttributes a = attributes(dir, name);
                if (a == null) throw new Refused("noItem");
                if (a.isSymbolicLink()) throw new Refused("link");
                if (!a.isRegularFile()) throw new Refused("notFile");
                if (!version.isEmpty() && !version.equals(version(a))) throw new Refused("stale");
                if (offset < 0 || offset > a.size()) throw new Refused("stale");
                byte[] data = new byte[(int) Math.min(MAX_CHUNK, a.size() - offset)];
                try (SeekableByteChannel ch = open(dir, name, Set.of(StandardOpenOption.READ, NOFOLLOW))) {
                    ch.position(offset);
                    ByteBuffer b = ByteBuffer.wrap(data);
                    while (b.hasRemaining()) if (ch.read(b) < 0) throw new Refused("stale");
                }
                return new JSONObject().put("success", true).put("name", name).put("size", a.size()).put("version", version(a))
                        .put("data", Base64.getEncoder().encodeToString(data));
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /**
     * A piece of a file being brought in. The pieces gather in the copies' folder, outside public_html, under a name only
     * this upload knows ({@code id}): the site never has half a file, and what is not finished is not in it. With the last
     * one the file goes to its place in one move. A file of that name is refused ({@code nameTaken}) unless
     * {@code replace}, and then its previous version is kept first, as when one is saved, and its permissions stay.
     */
    public static JSONObject upload(Path jailPath, String rel, String rawName, String id, long offset, long total, boolean replace, byte[] data,
                                    boolean privateModes, Path copies) throws IOException, Refused {
        List<String> comps = components(rel);
        String name = safeName(rawName);
        if (name == null) throw new Refused("badName");
        if (id == null || !UPLOAD_ID.matcher(id).matches() || offset < 0 || total < 0 || offset + data.length > total) throw new Refused("usage");
        if (total > MAX_UPLOAD) throw new Refused("tooLarge");
        if (copies == null) throw new Refused("failed");
        BasicFileAttributes c = Files.readAttributes(copies, BasicFileAttributes.class, NOFOLLOW);
        if (!c.isDirectory() || !copies.toRealPath().equals(copies)) throw new Refused("failed");
        String part = PART_PREFIX + id;
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = folder(jail, comps);
            try (SecureDirectoryStream<Path> parts = secure(copies)) {
                PosixFileAttributes there = attributes(dir, name);
                if (there != null && !there.isRegularFile()) throw new Refused(there.isSymbolicLink() ? "link" : "nameTaken");
                if (there != null && !replace) throw new Refused("nameTaken");
                // A file nobody changes is not replaced either, as when one is saved.
                if (there != null && !root() && me().equals(there.owner().getName()) && !there.permissions().contains(PosixFilePermission.OWNER_WRITE))
                    throw new Refused("readOnly");
                if (offset == 0) {
                    removeOldParts(parts);
                    if (Files.getFileStore(copies).getUsableSpace() - total < KEPT_FREE) throw new Refused("noSpace");
                    if (attributes(parts, part) != null) throw new Refused("usage");
                }
                PosixFileAttributes p = attributes(parts, part);
                if (offset > 0 && (p == null || !p.isRegularFile() || p.size() != offset)) throw new Refused("stale");
                Set<OpenOption> opts = offset == 0 ? Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, NOFOLLOW)
                        : Set.of(StandardOpenOption.WRITE, StandardOpenOption.APPEND, NOFOLLOW);
                try (SeekableByteChannel ch = parts.newByteChannel(pathOf(part), opts, mode(false, privateModes))) {
                    ByteBuffer b = ByteBuffer.wrap(data);
                    while (b.hasRemaining()) ch.write(b);
                    if (offset + data.length == total) onDisk(ch);
                }
                if (offset + data.length < total) return new JSONObject().put("success", true).put("received", offset + data.length);
                JSONObject r = new JSONObject().put("success", true).put("done", true);
                if (there != null && there.size() > 0) {
                    List<String> whole = new ArrayList<>(comps);
                    whole.add(name);
                    String copy = backup(dir, name, copyName(whole), copies, privateModes);
                    if (copy != null) r.put("copy", copy); else r.put("copyFailed", true);
                }
                // The new file has the permissions of the one it takes the place of: a private one stays private.
                Set<PosixFilePermission> kept = there == null ? null : allowedMode(octal(there.permissions()), false, privateModes);
                sameHands(parts, part, dir, there);
                if (kept != null) setMode(parts, part, kept);
                parts.move(pathOf(part), dir, pathOf(name));
                return r;
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /** An upload given up: what had arrived is removed. */
    public static JSONObject uploadStop(String id, Path copies) throws IOException, Refused {
        if (id == null || !UPLOAD_ID.matcher(id).matches() || copies == null) throw new Refused("usage");
        try (SecureDirectoryStream<Path> parts = secure(copies)) {
            if (attributes(parts, PART_PREFIX + id) != null) parts.deleteFile(pathOf(PART_PREFIX + id));
        }
        return new JSONObject().put("success", true);
    }

    private static SecureDirectoryStream<Path> secure(Path folder) throws IOException {
        DirectoryStream<Path> ds = Files.newDirectoryStream(folder);
        if (ds instanceof SecureDirectoryStream<Path> sds) return sds;
        ds.close();
        throw new IOException("this system does not open folders relative to each other");
    }

    /** The parts of uploads nobody finished: a day old, removed when another begins. */
    private static void removeOldParts(SecureDirectoryStream<Path> parts) throws IOException {
        long old = System.currentTimeMillis() - PART_TTL_MS;
        for (String n : names(parts)) {
            if (!n.startsWith(PART_PREFIX) || !UPLOAD_ID.matcher(n.substring(PART_PREFIX.length())).matches()) continue;
            PosixFileAttributes a = attributes(parts, n);
            if (a != null && a.isRegularFile() && a.lastModifiedTime().toMillis() < old) parts.deleteFile(pathOf(n));
        }
    }

    // ===================== helpers =====================

    private static SeekableByteChannel open(SecureDirectoryStream<Path> dir, String name, Set<OpenOption> opts) throws IOException, Refused {
        try {
            return dir.newByteChannel(pathOf(name), opts);
        } catch (FileSystemException e) {
            if (isLoop(e)) throw new Refused("link");
            throw e;
        }
    }

    private static byte[] readUpTo(SeekableByteChannel ch, long max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
        while (out.size() < max) {
            buf.clear();
            int n = ch.read(buf);
            if (n < 0) break;
            out.write(buf.array(), 0, n);
        }
        return out.toByteArray();
    }

    static boolean looksBinary(byte[] data) {
        int n = Math.min(data.length, 8000);
        for (int i = 0; i < n; i++) if (data[i] == 0) return true;
        return false;
    }

    /** The POSIX permissions as three octal digits ("644", "750"). */
    static String octal(Set<PosixFilePermission> p) {
        int o = 0;
        if (p.contains(PosixFilePermission.OWNER_READ)) o += 0400;
        if (p.contains(PosixFilePermission.OWNER_WRITE)) o += 0200;
        if (p.contains(PosixFilePermission.OWNER_EXECUTE)) o += 0100;
        if (p.contains(PosixFilePermission.GROUP_READ)) o += 040;
        if (p.contains(PosixFilePermission.GROUP_WRITE)) o += 020;
        if (p.contains(PosixFilePermission.GROUP_EXECUTE)) o += 010;
        if (p.contains(PosixFilePermission.OTHERS_READ)) o += 04;
        if (p.contains(PosixFilePermission.OTHERS_WRITE)) o += 02;
        if (p.contains(PosixFilePermission.OTHERS_EXECUTE)) o += 01;
        return String.format("%03o", o);
    }

    /** One operation, as the command line says; the answer as JSON. */
    static JSONObject run(String[] args, InputStream in) {
        leftBehind.set(false);
        JSONObject out = operation(args, in);
        return leftBehind.get() ? out.put(LEFT_BEHIND, true) : out;
    }

    private static JSONObject operation(String[] args, InputStream in) {
        try {
            if (args.length < 3) return refusal("usage");
            String op = args[0];
            Path jail = Path.of(args[1]);
            if (!jail.isAbsolute()) return refusal("site");
            String rel = args[2];
            String name = args.length > 3 ? args[3] : "";
            boolean privateModes = args.length > 4 && "private".equals(args[4]);
            Path copies = args.length > 5 && !args[5].isEmpty() ? Path.of(args[5]) : null;
            JSONObject o = args.length > 6 && !args[6].isEmpty() ? new JSONObject(args[6]) : new JSONObject();
            return switch (op) {
                case "list" -> list(jail, rel, privateModes);
                case "read" -> read(jail, rel);
                case "save" -> {
                    byte[] content = in.readNBytes(MAX_WRITE + 1);
                    if (content.length > MAX_WRITE) yield refusal("tooLarge");
                    yield save(jail, rel, inCharset(content, o.optString("charset", "")), privateModes, copies, o.optString("version", ""));
                }
                case "stat" -> stat(jail, rel, privateModes);
                case "find" -> find(jail, rel, name, privateModes, names(o.optJSONArray("without")));
                case "versions" -> versions(rel, copies);
                case "read_version" -> readVersion(rel, o.optLong("time", 0), copies);
                case "extract" -> extract(jail, rel, o.optString("to", ""), name, privateModes, o.optString("making", ""));
                case "chunk" -> chunk(jail, rel, o.optLong("offset", 0), o.optString("version", ""));
                case "chmod" -> chmod(jail, rel, o.optString("mode", ""), o.optBoolean("inside"), o.optString("files", ""), o.optString("folders", ""), privateModes);
                case "move" -> move(jail, rel, o.optString("to", ""));
                case "copy" -> copy(jail, rel, o.optString("to", ""), name, privateModes, o.optString("making", ""));
                case "drop_making" -> dropMaking(jail, rel, name);
                case "upload" -> {
                    byte[] data = in.readNBytes(MAX_CHUNK + 1);
                    if (data.length > MAX_CHUNK) yield refusal("tooLarge");
                    yield upload(jail, rel, name, o.optString("id", ""), o.optLong("offset", -1), o.optLong("total", -1), o.optBoolean("replace"), data,
                            privateModes, copies);
                }
                case "upload_stop" -> uploadStop(o.optString("id", ""), copies);
                case "newfile" -> create(jail, rel, name, false, privateModes);
                case "mkdir" -> create(jail, rel, name, true, privateModes);
                case "rename" -> rename(jail, rel, name);
                case "delete" -> delete(jail, rel, o.optBoolean("single"));
                default -> refusal("usage");
            };
        } catch (Refused r) {
            return refusal(r.code);
        } catch (AccessDeniedException e) {
            return refusal("denied");
        } catch (NoSuchFileException e) {
            return refusal("noItem");
        } catch (FileAlreadyExistsException e) {
            return refusal("exists");
        } catch (FileSystemException e) {
            return isLoop(e) ? refusal("link") : full(e.getReason()) ? refusal("noSpace")
                    : refusal("failed").put("message", e.getClass().getSimpleName() + ": " + e.getReason());
        } catch (IOException e) {
            // A write that finds the disk full, or the space of the site's folder used up, has no class of its own.
            return full(e.getMessage()) ? refusal("noSpace") : refusal("failed").put("message", e.getClass().getSimpleName());
        } catch (Exception e) {
            return refusal("failed").put("message", e.getClass().getSimpleName());
        }
    }

    /** ENOSPC and EDQUOT, as the C library writes them (the worker runs with LANG=C.UTF-8). */
    static boolean full(String reason) {
        return reason != null && (reason.contains("No space left") || reason.contains("quota exceeded"));
    }

    static JSONObject refusal(String code) {
        return new JSONObject().put("success", false).put("code", code);
    }

    public static void main(String[] args) {
        JSONObject r = run(args, System.in);
        System.out.print(r);
        System.out.flush();
        System.exit(0);
    }
}
