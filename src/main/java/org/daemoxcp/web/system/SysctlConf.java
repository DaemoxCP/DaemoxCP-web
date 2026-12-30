package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * A kernel setting the panel keeps: its value now (sysctl) and in /etc/sysctl.conf for the next boot (28/11/2026).
 * Used by HardLinks and ProcessVisibility. A file that says nothing of it gets a mark of the panel's and the line at the
 * end; one that says otherwise is somebody's choice (29/12/2026): it stays, and so does what the kernel does now. Only the
 * page's button writes the panel's line, with what the file said in a comment above it. A link in place of sysctl.conf is
 * never written through.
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
        String text = java.util.Objects.requireNonNullElse(HandEdits.text(conf), "");
        for (Setting s : settings) {
            // The file says otherwise: whoever wrote it chose it, and the running kernel is as they want it too.
            String said = value(text, s.name());
            if (said != null && !said.equals(s.value())) continue;
            String now = read.apply(s.name());
            if (!s.value().equals(now)) {
                if (write.test(s.name() + "=" + s.value())) done.add(s.name() + " was " + now + ", now " + s.value());
                else LOGGER.warning("[" + tag + "] LEFT: sysctl " + s.name() + "=" + s.value() + " failed (it is " + now + ")");
            }
        }
        List<String> lines = null;
        for (Setting s : settings) {
            List<String> next = withSetting(lines == null ? text : String.join("\n", lines) + "\n", s);
            if (next != null) lines = next;
        }
        if (lines != null) {
            AtomicReplace.textKeepingRights(conf, String.join("\n", lines) + "\n", "rw-r--r--");
            List<String> names = new ArrayList<>();
            for (Setting s : settings) if (value(text, s.name()) == null) names.add(s.name() + "=" + s.value());
            done.add(conf + ": " + String.join(", ", names) + ", read at every boot");
        }
        return done;
    }

    /** What a sysctl.conf says of a setting: the last line counts; null when it says nothing. Pure. */
    static String value(String text, String name) {
        String out = null;
        for (String l : text.split("\n")) {
            String line = l.replaceFirst("#.*$", "").strip();
            int eq = line.indexOf('=');
            if (eq > 0 && line.substring(0, eq).strip().equals(name)) out = line.substring(eq + 1).strip().replaceAll("^\"|\"$", "");
        }
        return out;
    }

    /** The settings as one place of HandEdits: what the file says of them, and what the panel wants. */
    static HandEdits.Place place(String id, Path conf, List<Setting> settings, Runnable repair) {
        return HandEdits.Place.part(id, conf, () -> {
            String text = HandEdits.text(conf);
            return text == null ? null : settings.stream().filter(s -> value(text, s.name()) != null).map(s -> s.name() + "=" + value(text, s.name()))
                    .collect(java.util.stream.Collectors.joining("\n"));
        }, () -> settings.stream().map(s -> s.name() + "=" + s.value()).collect(java.util.stream.Collectors.joining("\n")), repair)
                .before(() -> {
                    String text = HandEdits.text(conf);
                    if (text == null) return;
                    List<String> out = new ArrayList<>();
                    for (String l : text.lines().toList())
                        out.add(settings.stream().anyMatch(s -> value(l, s.name()) != null && !value(l, s.name()).equals(s.value())) ? "# Before DaemoxCP Web: " + l.strip() : l);
                    AtomicReplace.textKeepingRights(conf, String.join("\n", out) + "\n", "rw-r--r--");
                }).since(Redrawn.BEFORE);
    }

    /** The lines of sysctl.conf with the setting at the end, when none says anything of it; null when one does, whatever it says. Pure. */
    static List<String> withSetting(String text, Setting s) {
        if (value(text, s.name()) != null) return null;
        List<String> lines = new ArrayList<>(text.isEmpty() ? List.of() : List.of(text.split("\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        lines.add(s.mark());
        lines.add(s.name() + "=" + s.value());
        return lines;
    }
}
