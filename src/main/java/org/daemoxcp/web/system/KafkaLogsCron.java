package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The nightly removal of Kafka's rolled logs as the kafka user, not as root (28/11/2026, security review, group B).
 *
 * <p>Kafka's installer wrote {@code 15 4 * * * root find /var/log/kafka ... -delete} in
 * /usr/local/etc/cron.d/kafka-logs. The folder is kafka's: root works there on what the kafka user (or whoever runs
 * as it, Kafka itself) put there. Removing old files needs no more than kafka's own rights, so the line's user is
 * kafka. The installer writes it so now; at every start this class moves the installer's older line, and only that
 * line, to kafka. A file that is not the installer's, or a link, is left alone.
 */
public final class KafkaLogsCron {

    private static final Logger LOGGER = Logger.getLogger(KafkaLogsCron.class.getName());

    private KafkaLogsCron() {}

    static Path file = Path.of("/usr/local/etc/cron.d/kafka-logs");

    /** The installer's line, with root as its user. */
    static final Pattern ROOT_LINE = Pattern.compile(
            "(15 4 \\* \\* \\*)([ \\t]+)root([ \\t]+find /var/log/kafka -type f -name '\\*\\.log\\.\\*' -mtime \\+14 -delete[ \\t]*)");

    /** At every start (RootPartStart.bootRepairs), as root. */
    public static void ensureAtBoot() {
        try {
            if (apply()) LOGGER.info("[KafkaLogsCron] DONE: " + file + " removes Kafka's old logs as kafka, no longer as root");
        } catch (Throwable t) {
            LOGGER.warning("[KafkaLogsCron] not applied: " + t.getMessage());
        }
    }

    /** True if the file was changed. */
    static boolean apply() throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        String text = Files.readString(file, StandardCharsets.UTF_8);
        List<String> lines = moved(text);
        if (lines == null) return false;
        AtomicReplace.lines(file, lines, "rw-r--r--");
        return true;
    }

    /** The lines with the installer's root line moved to kafka; null if there is none. Pure. */
    static List<String> moved(String text) {
        List<String> lines = new ArrayList<>(List.of(text.split("\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        boolean changed = false;
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = ROOT_LINE.matcher(lines.get(i));
            if (m.matches()) {
                lines.set(i, m.group(1) + m.group(2) + "kafka" + m.group(3));
                changed = true;
            }
        }
        return changed ? lines : null;
    }
}
