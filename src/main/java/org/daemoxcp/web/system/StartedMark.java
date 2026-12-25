package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Says to the programs outside the panel that its start is complete: a file with the pid of the root part.
 *
 * <p>/health is not enough to know it: the web part answers it by itself, seconds before the root part and the work part,
 * without which nobody can do anything, are ready. The program that updates the panel's Java (daemoxcp-web-java) asked for
 * /health only: a new Java on which the web part starts and the others do not would have been called good. Found in
 * DaemoxCP Mail on its test VM on 24/12/2026.
 */
public final class StartedMark {

    private static final Logger LOGGER = Logger.getLogger(StartedMark.class.getName());

    private StartedMark() {}

    /** In the panel's folder under /var/run: root's, and the web part cannot write in it. */
    static Path file() { return PanelSeparation.runDir.resolve("started"); }

    /** The start is complete, the work part answers too: from here on this panel answers whatever it is asked. */
    public static void write() {
        Path f = file(), half = f.resolveSibling("started.new");
        try {
            Files.createDirectories(f.getParent());
            Files.deleteIfExists(half);
            Files.writeString(half, ProcessHandle.current().pid() + "\n", StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            Files.move(half, f, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "[StartedMark] " + f + " not written: the update of the panel's Java would not see that this panel has started", e);
        }
    }

    /** At the beginning of a start and at the end of the panel's life. */
    public static void clear() {
        try { Files.deleteIfExists(file()); }
        catch (IOException e) { LOGGER.log(Level.WARNING, "[StartedMark] " + file() + " not removed", e); }
    }
}
