package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * A kernel setting the panel keeps: its value now (sysctl) and in /etc/sysctl.conf for the next boot (28/11/2026).
 * Used by HardLinks and ProcessVisibility. A line that sets it otherwise is changed in its place; none at all gets a
 * mark of the panel's and the line at the end; a link in place of sysctl.conf is never written through.
 */
final class SysctlConf {

    private static final Logger LOGGER = Logger.getLogger(SysctlConf.class.getName());

    private SysctlConf() {}

    /** One setting: its name, the value the panel keeps, and the comment written above it. */
    record Setting(String name, String value, String mark) {}

    /** The running value and the file of each setting; what changed. {@code tag} names the caller in the log. */
    static List<String> apply(String tag, Path conf, Function<String, String> read, Predicate<String> write, List<Setting> settings)
            throws IOException {
        List<String> done = new ArrayList<>();
        for (Setting s : settings) {
            String now = read.apply(s.name());
            if (!s.value().equals(now)) {
                if (write.test(s.name() + "=" + s.value())) done.add(s.name() + " was " + now + ", now " + s.value());
                else LOGGER.warning("[" + tag + "] LEFT: sysctl " + s.name() + "=" + s.value() + " failed (it is " + now + ")");
            }
        }
        if (Files.isSymbolicLink(conf)) {
            LOGGER.warning("[" + tag + "] LEFT: " + conf + " is a link, not written");
            return done;
        }
        String text = Files.isRegularFile(conf, LinkOption.NOFOLLOW_LINKS) ? Files.readString(conf, StandardCharsets.UTF_8) : "";
        List<String> lines = null;
        for (Setting s : settings) {
            List<String> next = withSetting(lines == null ? text : String.join("\n", lines) + "\n", s);
            if (next != null) lines = next;
        }
        if (lines != null) {
            AtomicReplace.lines(conf, lines, "rw-r--r--");
            List<String> names = new ArrayList<>();
            for (Setting s : settings) names.add(s.name() + "=" + s.value());
            done.add(conf + ": " + String.join(", ", names) + ", read at every boot");
        }
        return done;
    }

    /**
     * The lines of sysctl.conf with the setting: a line that sets it otherwise is changed, none at all gets the mark and
     * the line at the end. Null if the text already says it and nothing else. Pure.
     */
    static List<String> withSetting(String text, Setting s) {
        Pattern line = Pattern.compile("[ \\t]*" + Pattern.quote(s.name()) + "[ \\t]*=.*");
        List<String> lines = new ArrayList<>(text.isEmpty() ? List.of() : List.of(text.split("\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        boolean found = false, changed = false;
        for (int i = 0; i < lines.size(); i++) {
            if (!line.matcher(lines.get(i)).matches()) continue;
            found = true;
            if (!lines.get(i).replaceAll("[ \\t]", "").equals(s.name() + "=" + s.value())) {
                lines.set(i, s.name() + "=" + s.value());
                changed = true;
            }
        }
        if (!found) {
            lines.add(s.mark());
            lines.add(s.name() + "=" + s.value());
            changed = true;
        }
        return changed ? lines : null;
    }
}
