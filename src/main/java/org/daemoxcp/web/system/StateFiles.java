package org.daemoxcp.web.system;

import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.logging.Logger;

/**
 * The panel's own state files (JSON, root's): saved whole or not at all, and one that cannot be read put aside instead
 * of written over (MAIL-PARITY.md stage 3, as DaemoxCP Mail #336 did for its firewall's state).
 *
 * <p>Until 18/12/2026 a state file that could not be read (cut half way by a stop, a full disk, a power cut) was read as
 * "no state", and the next save wrote over it: the way back of the addresses added to rc.conf, the MySQL clients let in
 * from outside, how far a FreeBSD version jump had got were gone for good. Now such a file is renamed
 * {@code <name>.unreadable-<UTC time>}, kept for a person to look at, and the panel goes on as with no file; the log
 * says where it was kept.
 *
 * <p>Only what is in the file makes it unreadable: a file the process may not read (permissions) is left where it is.
 */
public final class StateFiles {

    private static final Logger LOGGER = Logger.getLogger(StateFiles.class.getName());

    /** The UTC time in the name of a file put aside: sortable, no colon. */
    static final DateTimeFormatter ASIDE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private StateFiles() {}

    /** What a read found: the object (null if none), and where an unreadable file was put (null if none was). */
    public record Read(JSONObject state, Path setAside) {
        public boolean found() { return state != null; }
    }

    /**
     * The object in the file. No file: nothing. A file whose text is not a JSON object (cut half way, bytes that are
     * not UTF-8, another kind of value, a link or a folder in its place): put aside, and nothing. A file that cannot be
     * opened (permissions, an error of the disk): nothing, and the file left where it is.
     */
    public static Read read(Path file) {
        BasicFileAttributes a;
        try {
            a = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (java.nio.file.NoSuchFileException e) {
            return new Read(null, null);
        } catch (IOException e) {
            LOGGER.warning("[StateFiles] " + file + " not read: " + e.getClass().getSimpleName());
            return new Read(null, null);
        }
        if (!a.isRegularFile()) return new Read(null, setAside(file, "not a real file"));
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(Files.readAllBytes(file))).toString();
        } catch (CharacterCodingException e) {
            return new Read(null, setAside(file, "not UTF-8"));
        } catch (IOException e) {
            LOGGER.warning("[StateFiles] " + file + " not read: " + e.getClass().getSimpleName());
            return new Read(null, null);
        }
        try {
            JSONTokener t = new JSONTokener(text);
            Object v = t.nextValue();
            if (!(v instanceof JSONObject o)) return new Read(null, setAside(file, "not a JSON object"));
            if (t.nextClean() != 0) return new Read(null, setAside(file, "text after the object"));
            return new Read(o, null);
        } catch (RuntimeException e) {
            return new Read(null, setAside(file, "not JSON (" + e.getClass().getSimpleName() + ")"));
        }
    }

    /** The state written whole: a new file, synced, moved over the old one ({@link AtomicReplace}). */
    public static void write(Path file, JSONObject state, String permissions) throws IOException {
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        AtomicReplace.text(file, state.toString(2) + "\n", permissions);
    }

    /** The file renamed name.unreadable-time in its folder; where it went, or null if it could not be moved. */
    static Path setAside(Path file, String why) {
        String stamp = ASIDE_TIME.format(Instant.now());
        for (int i = 1; i <= 9; i++) {
            Path aside = file.resolveSibling(file.getFileName() + ".unreadable-" + stamp + (i == 1 ? "" : "-" + i));
            try {
                Files.move(file, aside);
                LOGGER.warning("[StateFiles] " + file + " could not be read (" + why + "): kept as " + aside
                        + ", the panel goes on as with no file");
                return aside;
            } catch (FileAlreadyExistsException e) {
                // another one put aside in the same second: the next name
            } catch (IOException e) {
                LOGGER.warning("[StateFiles] " + file + " could not be read (" + why + ") and not put aside: "
                        + e.getClass().getSimpleName());
                return null;
            }
        }
        LOGGER.warning("[StateFiles] " + file + " could not be read (" + why + ") and not put aside: nine names taken");
        return null;
    }
}
