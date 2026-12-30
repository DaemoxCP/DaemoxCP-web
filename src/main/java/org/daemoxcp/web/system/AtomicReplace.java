package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * A file of root's replaced in one step: the new text written next to it, under a name nobody can guess or make first
 * (Files.createTempFile: random, created only if absent), then moved over it. Never through /tmp: there any user of
 * the server makes the name first, and root then writes into that user's file, or through that user's link (measured
 * on the VM on 28/11/2026 with my.cnf, which became user nobody's).
 *
 * A write stopped between the new file and its move (a kill, a power cut) left the new file there for good, with the
 * file's permissions and the text it was meant to have (DaemoxCP Mail found one of 15/12 on its VM, #368): every write
 * first removes its own name's leftovers older than {@link #LEFTOVER_AGE}.
 */
public final class AtomicReplace {

    private static final Logger LOGGER = Logger.getLogger(AtomicReplace.class.getName());

    /**
     * A new file older than this never got its move: the process was stopped between the two. A write in progress is
     * far younger.
     */
    public static final Duration LEFTOVER_AGE = Duration.ofMinutes(10);

    private AtomicReplace() {}

    /** The target replaced by these lines, with these permissions ("rw-r--r--"). If anything fails, it stays as it was. */
    public static void lines(Path target, List<String> lines, String permissions) throws IOException {
        replace(target, permissions, null, false, tmp -> Files.write(tmp, FileText.bytes(lines.isEmpty() ? "" : String.join("\n", lines) + "\n")), null);
    }

    /** The target replaced by this text (UTF-8), with these permissions. If anything fails, it stays as it was. */
    public static void text(Path target, String text, String permissions) throws IOException {
        replace(target, permissions, null, false, tmp -> Files.write(tmp, FileText.bytes(text)), null);
    }

    /** The target replaced by these bytes, as they are, with these permissions. If anything fails, it stays as it was. */
    public static void bytes(Path target, byte[] bytes, String permissions) throws IOException {
        replace(target, permissions, null, false, tmp -> Files.write(tmp, bytes), null);
    }

    /**
     * The target replaced by this text (UTF-8), of the writer (root) and of this group, with these permissions: a file a
     * service reads through its group (Kafka's, root:kafka 0640). The group is set before the move, so the file is never
     * there with the folder's group instead.
     */
    public static void text(Path target, String text, String permissions, String group) throws IOException {
        replace(target, permissions, group, false, tmp -> Files.write(tmp, FileText.bytes(text)), null);
    }

    /**
     * As {@link #text(Path, String, String, String)} (group null: the writer's), but a file that is already that one, with those
     * rights, is not written again: a file the panel makes from its own secrets keeps its date from one start to the next.
     */
    public static void textIfOther(Path target, String text, String permissions, String group) throws IOException {
        if (is(target, FileText.bytes(text), permissions, group)) return;
        replace(target, permissions, group, false, tmp -> Files.write(tmp, FileText.bytes(text)), null);
    }

    private static boolean is(Path f, byte[] bytes, String permissions, String group) {
        try {
            PosixFileAttributes a = Files.readAttributes(f, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return a.isRegularFile() && a.size() == bytes.length && a.owner().getName().equals(System.getProperty("user.name"))
                    && a.permissions().equals(PosixFilePermissions.fromString(permissions)) && (group == null || a.group().getName().equals(group))
                    && java.util.Arrays.equals(Files.readAllBytes(f), bytes);
        } catch (IOException e) {
            return false;   // not there, or not to be read: written
        }
    }

    /** As {@link #text(Path, String, String, String)}, these bytes as they are. */
    public static void bytes(Path target, byte[] bytes, String permissions, String group) throws IOException {
        replace(target, permissions, group, false, tmp -> Files.write(tmp, bytes), null);
    }

    /**
     * The target replaced by this text (UTF-8), with the owner, the group and the permissions it has now: a file of the
     * system the panel changes (nginx.conf, jail.local), as a person may have set it. A target not there yet gets
     * newPermissions. A link stays, and what it leads to is written ({@link org.daemoxcp.web.util.LinkTarget}); a folder is refused.
     */
    public static void textKeepingRights(Path target, String text, String newPermissions) throws IOException {
        replace(target, newPermissions, null, true, tmp -> Files.write(tmp, FileText.bytes(text)), null);
    }

    /** As {@link #textKeepingRights}, these bytes as they are. */
    public static void bytesKeepingRights(Path target, byte[] bytes, String newPermissions) throws IOException {
        replace(target, newPermissions, null, true, tmp -> Files.write(tmp, bytes), null);
    }

    /** What a new file must pass before it goes over the target: null if it may go, otherwise why not. */
    public interface Check { String refusal(Path newFile) throws IOException; }

    /**
     * As {@link #textKeepingRights}, but the new file, written and given its rights, is first shown to check (pfctl -nf
     * for pf.conf): if it refuses, the new file is removed, the target is not touched, and the refusal is returned.
     * Null when the target was replaced.
     */
    public static String textKeepingRightsIf(Path target, String text, String newPermissions, Check check) throws IOException {
        return replace(target, newPermissions, null, true, tmp -> Files.write(tmp, FileText.bytes(text)), check);
    }

    /**
     * The new file of a fixed name an earlier version wrote first (name.tmp, name.new), left by a write stopped half
     * way: removed if it is a real file. A link or a folder stays, and nothing here stops the write that asks.
     */
    public static void removeOldCopy(Path old) {
        try {
            if (Files.isRegularFile(old, LinkOption.NOFOLLOW_LINKS)) Files.delete(old);
        } catch (IOException e) {
            LOGGER.warning("[AtomicReplace] the old copy " + old + " not removed: " + e.getClass().getSimpleName());
        }
    }

    private interface Writer { void write(Path tmp) throws IOException; }

    /**
     * The new file written, synced to the disk, given its rights and moved over the target. Synced before the move: on a
     * file system that may write the rename before the data (UFS), a power cut would otherwise leave the target empty
     * (DaemoxCP Mail #336). If anything fails before the move, the new file is removed and the target is as it was.
     */
    private static String replace(Path target, String permissions, String group, boolean keepRights, Writer writer, Check check) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        if (keepRights) dir = (target = org.daemoxcp.web.util.LinkTarget.of(target)).toAbsolutePath().getParent();
        // A link in the target's own place gives way; its folder, when that is one of somebody's, has to be root's alone all the same.
        else org.daemoxcp.web.util.LinkTarget.of(dir.resolve("." + target.getFileName() + ".new"));
        PosixFileAttributes now = null;
        if (keepRights && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            now = Files.readAttributes(target, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!now.isRegularFile()) throw new IOException(target + " is not a real file: not replaced");
        }
        removeLeftovers(dir, leftovers(target.getFileName().toString()), Instant.now());
        Path tmp = Files.createTempFile(dir, "." + target.getFileName() + ".", ".new");
        try {
            writer.write(tmp);
            try (java.nio.channels.FileChannel c = java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
                c.force(true);
            }
            PosixFileAttributeView view = Files.getFileAttributeView(tmp, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (now != null) {
                view.setOwner(now.owner());
                view.setGroup(now.group());
                view.setPermissions(now.permissions());
            } else {
                if (group != null) view.setGroup(dir.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(group));
                view.setPermissions(PosixFilePermissions.fromString(permissions));
            }
            String refused = check == null ? null : check.refusal(tmp);
            if (refused != null) return refused;
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            tmp = null;
            return null;
        } finally {
            if (tmp != null) Files.deleteIfExists(tmp);
        }
    }

    /**
     * The names of the new files of name's writes: "." name "." then the digits Files.createTempFile puts (an unsigned
     * long), ".new". Nothing else matches: not the file, not another file's copies.
     */
    static Pattern leftovers(String name) {
        return Pattern.compile("\\." + Pattern.quote(name) + "\\.[0-9]{1,20}\\.new");
    }

    /**
     * The files in dir whose name matches, real files only (not links, not folders), older than {@link #LEFTOVER_AGE}
     * at now: removed. Returns how many went; a folder that cannot be read is no reason to stop a write.
     */
    public static int removeLeftovers(Path dir, Pattern names, Instant now) {
        return removeLeftovers(dir, names, now, java.util.Set.of());
    }

    /** As {@link #removeLeftovers(Path, Pattern, Instant)}, the files in inUse left where they are whatever their age. */
    public static int removeLeftovers(Path dir, Pattern names, Instant now, java.util.Set<Path> inUse) {
        int removed = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path f : entries) {
                if (!names.matcher(f.getFileName().toString()).matches() || inUse.contains(f.toAbsolutePath())) continue;
                BasicFileAttributes a = Files.readAttributes(f, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!a.isRegularFile() || a.lastModifiedTime().toInstant().plus(LEFTOVER_AGE).isAfter(now)) continue;
                if (Files.deleteIfExists(f)) removed++;
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[AtomicReplace] Cannot look for unfinished copies in " + dir + ": " + e.getClass().getSimpleName());
        }
        if (removed > 0) LOGGER.info("[AtomicReplace] " + removed + " unfinished copies removed in " + dir + " (" + names + ")");
        return removed;
    }

    /** How deep a leftover folder may go: deeper, what is below stays (and so does the folder). */
    static final int FOLDER_DEPTH = 8;

    /**
     * The work folders in dir whose name matches, left by a job stopped before it removed them (a kill, a power cut):
     * real folders only, of this process's own user, older than {@link #LEFTOVER_AGE} at now, removed with what is in
     * them. Never through a path: each folder is opened from the one above it without following a link, so a link put
     * in place of a folder (dir may be a shared one, as /tmp) is removed as a link and never followed. A folder of
     * another user, a link, a file and a younger folder stay. Returns how many went.
     */
    public static int removeLeftoverFolders(Path dir, Pattern names, Instant now) {
        int removed = 0;
        try (DirectoryStream<Path> open = Files.newDirectoryStream(dir)) {
            if (!(open instanceof SecureDirectoryStream<Path> d)) throw new IOException("no SecureDirectoryStream");
            UserPrincipal me = dir.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"));
            List<Path> old = new ArrayList<>();
            for (Path entry : d) {
                Path f = entry.getFileName();
                if (!names.matcher(f.toString()).matches()) continue;
                PosixFileAttributes a = d.getFileAttributeView(f, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
                if (!a.isDirectory() || !me.equals(a.owner()) || a.lastModifiedTime().toInstant().plus(LEFTOVER_AGE).isAfter(now)) continue;
                old.add(f);
            }
            for (Path f : old) if (removeTree(d, f, 0)) removed++;
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[AtomicReplace] Cannot look for unfinished work folders in " + dir + ": " + e.getClass().getSimpleName());
        }
        if (removed > 0) LOGGER.info("[AtomicReplace] " + removed + " unfinished work folders removed in " + dir + " (" + names + ")");
        return removed;
    }

    /** The folder name in parent and what is in it, never following a link; true if it is gone. */
    private static boolean removeTree(SecureDirectoryStream<Path> parent, Path name, int depth) {
        if (depth >= FOLDER_DEPTH) return false;
        try (SecureDirectoryStream<Path> d = parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
            List<Path> files = new ArrayList<>(), folders = new ArrayList<>();
            for (Path entry : d) {
                Path f = entry.getFileName();
                BasicFileAttributes a = d.getFileAttributeView(f, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
                (a.isDirectory() ? folders : files).add(f);
            }
            for (Path f : files) d.deleteFile(f);
            for (Path f : folders) removeTree(d, f, depth + 1);
        } catch (IOException | RuntimeException e) {
            return false;
        }
        try {
            parent.deleteDirectory(name);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
