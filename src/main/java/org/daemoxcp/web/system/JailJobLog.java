package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * The log of a PHP jails' job (a jail made, every site moved, the default changed, a jail updated or put back): all of it
 * on disk in root's folder ({@code /var/db/daemoxcp-web/php-jails/<job>.log}), which outlives the panel's memory; on the
 * page a long output shortened to its first and last lines with the file named for the rest, or the job's last 300
 * lines would hold only that (freebsd-update lists thousands of files, measured on the VM: the snapshot's line and the
 * steps around it pushed out of the page's log).
 */
public final class JailJobLog {

    private static final Logger LOGGER = Logger.getLogger(JailJobLog.class.getName());

    private JailJobLog() {}

    /** The logs kept on disk, the newest. */
    static final int KEPT = 20;
    /** The lines of an output the page shows whole. */
    static final int PAGE_LINES = 20;

    /** A long output as its first and last lines, the file named for the rest. Pure. */
    public static String shortened(String text, Path file) {
        String[] l = text.split("\n", -1);
        if (l.length <= PAGE_LINES) return text;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5; i++) sb.append(l[i]).append('\n');
        sb.append("[... ").append(l.length - 10).append(" lines more, all in ").append(file).append(" ...]\n");
        for (int i = l.length - 5; i < l.length; i++) sb.append(l[i]).append(i < l.length - 1 ? "\n" : "");
        return sb.toString();
    }

    /** The job's file in root's folder (rwx------); the oldest beyond KEPT removed. */
    public static Path file(String id) {
        Path dir = Path.of(PhpJails.workDirectory());
        try {
            Files.createDirectories(dir);
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
            try (var s = Files.list(dir)) {
                List<Path> logs = s.filter(p -> p.getFileName().toString().endsWith(".log")).sorted().toList();
                for (int i = 0; i < logs.size() - (KEPT - 1); i++) Files.deleteIfExists(logs.get(i));
            }
        } catch (IOException e) {
            LOGGER.warning("[JailJobLog] the logs' folder: " + e.getMessage());
        }
        return dir.resolve(id + ".log");
    }

    /** A line appended to the file. */
    public static void toDisk(Path file, String line) {
        try {
            Files.writeString(file, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // the page has the log; the file is the copy that outlives the panel's memory
        }
    }

    /** The log of a job: each line whole on disk, shortened on the page. */
    public static PhpJails.Log of(String id, Consumer<String> page) {
        Path f = file(id);
        return line -> {
            page.accept(shortened(line, f));
            toDisk(f, line);
        };
    }
}
