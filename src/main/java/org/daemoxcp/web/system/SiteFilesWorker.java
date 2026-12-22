package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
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
import java.util.List;
import java.util.Set;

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
 * <p>The command line: {@code <op> <public_html> <path> [<name>] [private|shared] [<backups folder>]}; a file's text on
 * standard input; one JSON object on standard output, with {@code success} and, on a refusal, a {@code code} that
 * the panel turns into a sentence.
 */
public final class SiteFilesWorker {

    /** The editor's limit, as before. */
    public static final long MAX_READ = 2L * 1024 * 1024;
    /** The largest text that can be saved, as before. */
    public static final int MAX_WRITE = 8_000_000;
    /** The deepest tree a delete walks into. */
    static final int MAX_DEPTH = 256;

    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

    private SiteFilesWorker() {}

    /** A refusal with its code: the panel turns the code into a sentence (FilesApi). */
    static final class Refused extends Exception {
        final String code;
        Refused(String code) { super(code, null, false, false); this.code = code; }
    }

    // ===================== paths =====================

    /** The path from public_html, one name per folder: no "..", no empty name, nothing outside. */
    static List<String> components(String rel) throws Refused {
        List<String> out = new ArrayList<>();
        if (rel == null) return out;
        for (String c : rel.replace('\\', '/').split("/")) {
            if (c.isEmpty() || c.equals(".")) continue;
            if (c.equals("..") || c.indexOf('\0') >= 0 || c.length() > 255) throw new Refused("outside");
            out.add(c);
        }
        return out;
    }

    /** A new name: no slash, not "." or "..", not empty, at most 255 characters. Null when it is not one. */
    static String safeName(String name) {
        if (name == null) return null;
        name = name.trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) return null;
        if (name.contains("/") || name.contains("\\") || name.contains("\0") || name.length() > 255) return null;
        return name;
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
            return dir.getFileAttributeView(Path.of(name), PosixFileAttributeView.class, NOFOLLOW).readAttributes();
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
            return parent.newDirectoryStream(Path.of(name), NOFOLLOW);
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

    /** The entries of a folder, folders first, by name. */
    public static JSONObject list(Path jailPath, String rel) throws IOException, Refused {
        List<String> comps = components(rel);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, comps);
            try {
                List<JSONObject> items = new ArrayList<>();
                for (Path p : dir) {
                    String name = p.getFileName().toString();
                    PosixFileAttributes a = attributes(dir, name);
                    if (a == null) continue;
                    JSONObject o = new JSONObject().put("name", name)
                            .put("dir", a.isDirectory())
                            .put("link", a.isSymbolicLink())
                            .put("size", a.isRegularFile() ? a.size() : 0)
                            .put("modified", a.lastModifiedTime().toMillis())
                            .put("perms", PosixFilePermissions.toString(a.permissions()))
                            .put("octal", octal(a.permissions()))
                            .put("owner", a.owner().getName())
                            .put("group", a.group().getName());
                    items.add(o);
                }
                items.sort((x, y) -> {
                    boolean dx = x.getBoolean("dir"), dy = y.getBoolean("dir");
                    if (dx != dy) return dx ? -1 : 1;
                    return x.getString("name").compareToIgnoreCase(y.getString("name"));
                });
                return new JSONObject().put("success", true).put("path", String.join("/", comps)).put("entries", new JSONArray(items));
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
                return new JSONObject().put("success", true).put("content", new String(data, StandardCharsets.UTF_8)).put("name", name);
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /**
     * Saves a text file; the previous version first goes into {@code backups}, outside public_html, when there is one
     * and the file is not empty. The answer says where the copy went ({@code copy}), or that it could not be made.
     */
    public static JSONObject save(Path jailPath, String rel, byte[] content, boolean privateModes, Path backups) throws IOException, Refused {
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
                    if (a.size() > 0 && backups != null) {
                        String copy = backup(dir, name, String.join("_", comps), backups, privateModes);
                        if (copy != null) r.put("copy", copy); else r.put("copyFailed", true);
                    }
                }
                Set<OpenOption> opts = Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, NOFOLLOW);
                try (SeekableByteChannel ch = dir.newByteChannel(Path.of(name), opts, mode(false, privateModes))) {
                    ByteBuffer b = ByteBuffer.wrap(content);
                    while (b.hasRemaining()) ch.write(b);
                } catch (FileSystemException e) {
                    if (isLoop(e)) throw new Refused("link");
                    throw e;
                }
                return r;
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /** The copy of the previous version, in the backups folder: never over an entry that is there, never through a link. */
    static String backup(SecureDirectoryStream<Path> dir, String name, String flatName, Path backups, boolean privateModes) {
        try {
            BasicFileAttributes b = Files.readAttributes(backups, BasicFileAttributes.class, NOFOLLOW);
            if (!b.isDirectory() || !backups.toRealPath().equals(backups)) return null;
            DirectoryStream<Path> ds = Files.newDirectoryStream(backups);
            if (!(ds instanceof SecureDirectoryStream<Path> target)) { ds.close(); return null; }
            try (target) {
                String copyName = flatName + ".bak." + System.currentTimeMillis();
                try (SeekableByteChannel in = open(dir, name, Set.of(StandardOpenOption.READ, NOFOLLOW));
                     SeekableByteChannel out = target.newByteChannel(Path.of(copyName),
                             Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, NOFOLLOW), mode(false, privateModes))) {
                    ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
                    while (in.read(buf) > 0) {
                        buf.flip();
                        while (buf.hasRemaining()) out.write(buf);
                        buf.clear();
                    }
                }
                return backups.resolve(copyName).toString();
            }
        } catch (Exception e) {
            return null;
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
                    try (SeekableByteChannel ch = dir.newByteChannel(Path.of(name),
                            Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, NOFOLLOW), mode(false, privateModes))) {
                        // empty
                    } catch (FileAlreadyExistsException e) {
                        throw new Refused("exists");
                    }
                } else {
                    // There is no mkdirat in Java: the folder is made by its path, then looked for where it should be.
                    // The path was opened folder by folder a moment ago; if someone swapped a folder for a link in
                    // between, the new folder is not found here and it is said.
                    Path byPath = jailPath;
                    for (String c : comps) byPath = byPath.resolve(c);
                    try {
                        Files.createDirectory(byPath.resolve(name), mode(true, privateModes));
                    } catch (FileAlreadyExistsException e) {
                        throw new Refused("exists");
                    }
                    PosixFileAttributes a = attributes(dir, name);
                    if (a == null || !a.isDirectory()) throw new Refused("changed");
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
                dir.move(Path.of(name), dir, Path.of(newName));
                return new JSONObject().put("success", true);
            } finally {
                if (dir != jail) dir.close();
            }
        }
    }

    /** Deletes a file, a link (not what it points to) or a folder with everything in it, never crossing a link. */
    public static JSONObject delete(Path jailPath, String rel) throws IOException, Refused {
        List<String> comps = components(rel);
        if (comps.isEmpty()) throw new Refused("isRoot");
        String name = comps.get(comps.size() - 1);
        try (SecureDirectoryStream<Path> jail = openJail(jailPath)) {
            SecureDirectoryStream<Path> dir = walk(jail, comps.subList(0, comps.size() - 1));
            try {
                PosixFileAttributes a = attributes(dir, name);
                if (a == null) throw new Refused("noItem");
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
                for (Path p : sub) names.add(p.getFileName().toString());
                for (String n : names) {
                    PosixFileAttributes c = attributes(sub, n);
                    if (c != null) deleteEntry(sub, n, c, depth + 1);
                }
            }
            dir.deleteDirectory(Path.of(name));
        } else {
            // A file, or a link: unlinkat removes the entry itself.
            dir.deleteFile(Path.of(name));
        }
    }

    // ===================== helpers =====================

    private static SeekableByteChannel open(SecureDirectoryStream<Path> dir, String name, Set<OpenOption> opts) throws IOException, Refused {
        try {
            return dir.newByteChannel(Path.of(name), opts);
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
        try {
            if (args.length < 3) return refusal("usage");
            String op = args[0];
            Path jail = Path.of(args[1]);
            if (!jail.isAbsolute()) return refusal("site");
            String rel = args[2];
            String name = args.length > 3 ? args[3] : "";
            boolean privateModes = args.length > 4 && "private".equals(args[4]);
            return switch (op) {
                case "list" -> list(jail, rel);
                case "read" -> read(jail, rel);
                case "save" -> {
                    byte[] content = in.readNBytes(MAX_WRITE + 1);
                    if (content.length > MAX_WRITE) yield refusal("tooLarge");
                    yield save(jail, rel, content, privateModes, args.length > 5 && !args[5].isEmpty() ? Path.of(args[5]) : null);
                }
                case "newfile" -> create(jail, rel, name, false, privateModes);
                case "mkdir" -> create(jail, rel, name, true, privateModes);
                case "rename" -> rename(jail, rel, name);
                case "delete" -> delete(jail, rel);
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
            return isLoop(e) ? refusal("link") : refusal("failed").put("message", e.getClass().getSimpleName() + ": " + e.getReason());
        } catch (Exception e) {
            return refusal("failed").put("message", e.getClass().getSimpleName());
        }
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
