package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.logging.Logger;

/**
 * A copy being made (a site's backup, a database's dump): in a hidden folder beside its place, and at its place in one
 * move, once whole and on the disk. Until 23/12/2026 it was written at its place: a power cut, or an export that failed,
 * left half a copy in the list, with the look of a good one.
 */
public final class HalfMade {

    private static final Logger LOGGER = Logger.getLogger(HalfMade.class.getName());

    /** No list of the panel shows a name that begins with a dot, nor a folder. */
    static final String PREFIX = ".partial-";

    private HalfMade() {}

    static Path folder(Path file) {
        return file.resolveSibling(PREFIX + file.getFileName());
    }

    /** Where to write {@code file} meanwhile: a folder of its own, for its owner alone. Fails if the same copy is being made already. */
    static Path start(Path file) throws IOException {
        Path f = folder(file);
        Files.createDirectory(f, PosixFilePermissions.asFileAttribute(SiteFiles.FOLDER_0700));
        return f.resolve(file.getFileName());
    }

    /** Whole: on the disk first, then at its place. */
    static void done(Path file) throws IOException {
        Path half = folder(file).resolve(file.getFileName());
        try (FileChannel c = FileChannel.open(half, StandardOpenOption.WRITE)) {
            c.force(true);
        }
        Files.move(half, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (FileChannel c = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
            c.force(true);
        } catch (IOException e) {
            LOGGER.fine("[HalfMade] the folder of " + file.getFileName() + " not synced: " + e.getMessage());
        }
        remove(folder(file));
    }

    /** Not finished: nothing of it stays. */
    static void drop(Path file) {
        try {
            remove(folder(file));
        } catch (IOException e) {
            LOGGER.warning("[HalfMade] what was begun of " + file.getFileName() + " is still there: " + e.getClass().getSimpleName());
        }
    }

    /** At a start, when nothing is being made: what a power cut left. The line says how many. */
    public static int clean(Path parent) {
        int n = 0;
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) return 0;
        try (DirectoryStream<Path> all = Files.newDirectoryStream(parent, p -> p.getFileName().toString().startsWith(PREFIX))) {
            for (Path p : all) {
                remove(p);
                n++;
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException e) {
            LOGGER.warning("[HalfMade] " + parent + " not cleaned: " + e.getClass().getSimpleName());
        }
        if (n > 0) LOGGER.info("[HalfMade] " + n + " unfinished " + (n == 1 ? "copy" : "copies") + " removed from " + parent);
        return n;
    }

    /** The folder with the files in it: no folder inside is expected, and none is entered. A link is removed, never followed. */
    private static void remove(Path f) throws IOException {
        if (Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> in = Files.newDirectoryStream(f)) {
                for (Path p : in) Files.delete(p);
            }
        }
        Files.deleteIfExists(f);
    }
}
