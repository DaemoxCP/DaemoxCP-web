package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.logging.Logger;

/**
 * The pid files of the web and the work part, and the end of whatever those parts leave running.
 *
 * <p>daemon(8) runs as the part's own user (PanelSeparation, WorkPart) and writes its pid files in the part's own
 * folder: root reads them there, from a folder that user can change at will. Security review 01/12/2026, F56, F66: the
 * web part's were read with Files.readString, following links and whatever the file was, and the work part's after a
 * separate check; a FIFO made root wait for ever (the root part then never stopped, and never started again), a link
 * to /dev/zero or a huge sparse file ran it out of memory. Now they are read through {@link NativeFiles#readSmallFile}:
 * one open that never waits nor follows a link, a regular file only, at most {@link #MAX_BYTES} bytes, digits only.
 *
 * <p>And whoever took a part over could keep a process of its own running past a stop (the one that swaps the pid
 * file, for one): the part's user exists for that part alone, so once it is stopped every host process of that user is
 * ended ({@link #endAll}). A jail's process with the same uid is not the host's and is left alone. Before a start, the
 * pid files left are removed ({@link #removeStale}): a FIFO left there would stop daemon(8) from starting the part.
 */
final class PidFiles {

    private static final Logger LOGGER = Logger.getLogger(PidFiles.class.getName());

    private PidFiles() {}

    /** A pid is at most 99999 on FreeBSD (kern.pid_max), plus a newline: 16 bytes are plenty. */
    static final int MAX_BYTES = 16;

    /** The pid written in that pid file, or -1 if it is not there, is not a regular file, or does not hold a pid. */
    static int read(Path f) {
        try {
            byte[] b = NativeFiles.readSmallFile(f, MAX_BYTES);
            if (b == null) return -1;
            String t = new String(b, StandardCharsets.US_ASCII).trim();
            return t.matches("[0-9]{1,9}") ? Integer.parseInt(t) : -1;
        } catch (NativeFiles.Failure | RuntimeException | LinkageError e) {
            return -1;
        }
    }

    /**
     * The pid files of a part whose user runs nothing any more, removed: whatever is left under those names is stale,
     * and a FIFO, a link or a folder put there would stop daemon(8) from writing its own at the next start. The names are
     * unlinked in the part's folder (a link is removed, never followed); true if none is left.
     */
    static boolean removeStale(Path... files) {
        boolean all = true;
        for (Path f : files) {
            try {
                Files.deleteIfExists(f);
            } catch (IOException | RuntimeException e) {
                all = false;
                LOGGER.warning("[PidFiles] LEFT: " + f + " could not be removed (" + e.getClass().getSimpleName()
                        + "): the part's next start cannot write it");
            }
        }
        return all;
    }

    /**
     * Every process of the host (in no jail) whose real user is {@code user} ended with SIGKILL; true if none is left.
     * Only for a part's own user, after that part has been stopped.
     */
    static boolean endAll(String user) {
        if (user == null || !user.matches("[a-z_][a-z0-9_]{0,31}")) return false;
        // A user that does not exist runs nothing: a clean install's first start, before the part's user is made. pgrep
        // refuses such a name (exit 2), and until 12/12/2026 that was two seconds of tries and a "LEFT: processes of ...
        // still running" that was not true.
        if (!Shell.run(Duration.ofSeconds(10), "/usr/bin/id", "-u", user).success()) return true;
        Shell.run(Duration.ofSeconds(10), "/bin/pkill", "-KILL", "-j", "none", "-U", user);
        for (int i = 0; i < 20; i++) {
            Shell.Result left = Shell.run(Duration.ofSeconds(10), "/bin/pgrep", "-j", "none", "-U", user);
            if (left.exitCode() == 1) return true;
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }
}
