package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.regex.Pattern;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A crontab's jobs changed from the page: a job saved, switched off or on, deleted, the variables, the whole text;
 * each change checked against the version read, by cron's rules, the copy before it kept.
 *
 * <p>Split out of {@link CronManagement} (CLASS-SPLIT.md, stage 4).
 */
public final class CronEdits {

    private CronEdits() {}

    static final int MAX_LINES = 1000;
    static final Pattern VARIABLE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

    // ===================== Changes =====================

    /**
     * The heart of every change: reads, checks the version, builds the new text,
     * checks it, saves the copy of the previous one, installs, reads back.
     */
    static CronManagement.Reply edit(String panelUser, String name, String versionRead, String what,
                                     Function<String, String> change) {
        try {
            if (CronManagement.user(name) == null) return CronManagement.error(404, I18n.tr("server.cronJobs.noUser"));
            if (versionRead == null || !CronManagement.HEX.matcher(versionRead).matches())
                return CronManagement.error(400, I18n.tr("server.cronJobs.noVersion"));
            String previous = CronManagement.os.read(name);
            if (!CronVersions.version(previous).equals(versionRead))
                return CronManagement.error(409, I18n.tr("server.cronJobs.changedMeanwhile", Map.of("user", name)));
            String after;
            try {
                after = change.apply(previous == null ? "" : previous);
            } catch (Cron.ParseError e) {
                return CronManagement.error(400, e.getMessage());
            }
            String problem = validate(after);
            if (problem != null) return CronManagement.error(400, problem);
            String misplaced = newMisplaced(name, previous, after);
            if (misplaced != null) return CronManagement.error(400, misplaced);
            if (after.equals(previous == null ? "" : previous))
                return CronManagement.ok(new JSONObject().put("version", CronVersions.version(previous)).put("unchanged", true)
                        .put("message", I18n.tr("server.cronJobs.nothingToChange")));

            Path copy = CronVersions.saveVersion(name, previous);
            if (after.isBlank()) {
                if (previous != null) CronManagement.os.remove(name);
            } else {
                try {
                    CronManagement.os.install(name, after);
                } catch (IOException e) {
                    // The crontab has not changed: the "before" copy would be the same as the current one.
                    if (copy != null) Files.deleteIfExists(copy);
                    CronManagement.LOGGER.warning("crontab refused the text for " + name + ": " + e.getMessage());
                    return CronManagement.error(400, I18n.tr("server.cronJobs.rejected"));
                }
            }
            String current = CronManagement.os.read(name);
            CronManagement.LOGGER.info("Cron of " + name + ": " + what + " (" + panelUser + ")");
            return CronManagement.ok(new JSONObject().put("version", CronVersions.version(current)).put("message", I18n.tr("server.cronJobs.updated", Map.of("user", name))));
        } catch (Exception e) {
            CronManagement.LOGGER.log(Level.WARNING, "Changing the crontab of " + name + " failed", e);
            return CronManagement.error(500, I18n.tr("server.cronJobs.changeFailed", Map.of("error", CronManagement.kind(e))));
        }
    }

    /** What is wrong with a text to install, or null. The rules of cron, plus the panel's limits. */
    static String validate(String text) {
        if (text.length() > CronManagement.MAX_TEXT) return I18n.tr("server.cronJobs.tooBig", Map.of("kb", CronManagement.MAX_TEXT / 1024));
        List<Cron.Line> lines = Cron.read(text, false);
        if (text.split("\n", -1).length > MAX_LINES + 1) return I18n.tr("server.cronJobs.tooManyLines", Map.of("n", MAX_LINES));
        List<String> errors = new ArrayList<>();
        int number = 1;
        for (Cron.Line r : lines) {
            int linesHere = r.text.split("\n", -1).length;
            if (r.kind == Cron.Line.Kind.JOB && !r.job.errors.isEmpty())
                errors.add(I18n.tr("server.cronm.lineErrors", java.util.Map.of("n", String.valueOf(number + linesHere - 1), "err", String.valueOf(String.join("; ", r.job.errors)))));
            number += linesHere;
        }
        if (errors.isEmpty()) return null;
        return I18n.trn("server.cronJobs.errors", errors.size(), Map.of("list", String.join(" ", errors.subList(0, Math.min(5, errors.size())))))
                + (errors.size() > 5 ? " " + I18n.tr("server.cronJobs.andOthers", Map.of("n", errors.size() - 5)) : "");
    }

    /**
     * The fields of a job from the page, checked. Throws {@code Cron.ParseError} with the reason. Every value is taken
     * as the page sends it (r4): a text with a space at its start or end, or a value of another type, is refused, never
     * trimmed nor turned into a string or a boolean.
     */
    static String jobText(JSONObject l) {
        String when = field(l, "when"), command = field(l, "command"), description = field(l, "description");
        boolean errorsOnly = flag(l, "errorsOnly"), noLog = flag(l, "noLog"), off = flag(l, "off");
        if (when.isBlank()) throw new Cron.ParseError(I18n.tr("server.cronJobs.noSchedule"));
        if (when.length() > Cron.MAX_WHEN || !CronManagement.printable(when)) throw new Cron.ParseError(I18n.tr("server.cronJobs.badSchedule"));
        if (!when.equals(when.strip())) throw new Cron.ParseError(I18n.tr("server.cronJobs.scheduleEdges"));
        Cron.Job probe = Cron.parse(when + " true", false);
        if (!probe.valid()) throw new Cron.ParseError(I18n.tr("server.cronJobs.invalidSchedule", Map.of("errors", String.join("; ", probe.errors))));
        if (!"true".equals(probe.command) || probe.onlyErrors || probe.noLog)
            throw new Cron.ParseError(I18n.tr("server.cron.err.onlyFields"));
        // Only the schedule's warnings: the ones about the fake command "true" do not count.
        for (String a : probe.warnings) throw new Cron.ParseError(a);
        if (command.isBlank()) throw new Cron.ParseError(I18n.tr("server.cronJobs.noCommand"));
        if (command.length() > Cron.MAX_COMMAND) throw new Cron.ParseError(I18n.tr("server.cronJobs.commandTooLong", Map.of("n", Cron.MAX_COMMAND)));
        if (!CronManagement.printable(command)) throw new Cron.ParseError(I18n.tr("server.cronJobs.commandChars"));
        if (!command.equals(command.strip())) throw new Cron.ParseError(I18n.tr("server.cronJobs.commandEdges"));
        if (command.startsWith("-")) throw new Cron.ParseError(I18n.tr("server.cronJobs.commandDash"));
        if (description.length() > Cron.MAX_DESCRIPTION) throw new Cron.ParseError(I18n.tr("server.cronJobs.descriptionTooLong", Map.of("n", Cron.MAX_DESCRIPTION)));
        if (!CronManagement.printable(description)) throw new Cron.ParseError(I18n.tr("server.cronJobs.descriptionChars"));
        if (!description.equals(description.strip())) throw new Cron.ParseError(I18n.tr("server.cronJobs.descriptionEdges"));
        String t = Cron.jobText(probe.when, errorsOnly, noLog, command, off, description);
        // What was written is read back: it must come back identical.
        List<Cron.Line> r = Cron.read(t, false);
        if (r.size() != 1 || r.get(0).kind != Cron.Line.Kind.JOB || !r.get(0).job.command.equals(command)
                || r.get(0).off != off || !r.get(0).description.equals(description))
            throw new Cron.ParseError(I18n.tr("server.cronJobs.notRoundTrip"));
        return t;
    }

    /** A text of the job: absent is empty; of another type (null included) it is refused, never turned into a string. */
    private static String field(JSONObject l, String name) {
        Object v = l.opt(name);
        if (v == null) return "";
        if (v instanceof String s) return s;
        throw new Cron.ParseError(I18n.tr("server.cronJobs.badField", Map.of("field", name)));
    }

    /** A switch of the job: absent is off; anything but true or false is refused ("true" is not true). */
    private static boolean flag(JSONObject l, String name) {
        Object v = l.opt(name);
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        throw new Cron.ParseError(I18n.tr("server.cronJobs.badField", Map.of("field", name)));
    }

    /** A new job (index -1, at the end) or an existing one rewritten. */
    public static CronManagement.Reply save(String panelUser, String name, String versionRead, int index, JSONObject job) {
        synchronized (CronManagement.class) {
            CronManagement.Reply readOnly = CronManagement.readOnly(name);
            if (readOnly != null) return readOnly;
            return edit(panelUser, name, versionRead, index < 0 ? I18n.tr("server.cronJobs.log.added") : I18n.tr("server.cronJobs.log.edited", Map.of("line", index)), t -> {
                String change = jobText(job);
                List<Cron.Line> lines = Cron.read(t, false);
                if (index < 0) {
                    lines.add(new Cron.Line(Cron.Line.Kind.JOB, change));
                } else {
                    CronManagement.jobAt(lines, index).text = change;
                }
                return Cron.text(lines);
            });
        }
    }

    /**
     * The job of a site that is being ADDED to a crontab that does not belong to its user.
     *
     * It looks only at new jobs, not at the ones that were already there: if it blocked those
     * too, a crontab with an old misplaced job could no longer be touched, and to fix one
     * line you would first have to fix another. The old ones are moved by "Move".
     *
     * The comparison is on the COMMAND, not on the line: disabling a job changes its line
     * ({@code "#[off] "} goes into it) and so does changing its schedule, and neither
     * of them adds a command that was not there before. Comparing the lines, disabling an
     * old misplaced job would be refused, which is the opposite of what is needed.
     */
    static String newMisplaced(String crontabOwner, String before, String after) {
        Set<String> had = new TreeSet<>();
        for (Cron.Line r : Cron.read(before == null ? "" : before, false))
            if (r.kind == Cron.Line.Kind.JOB) had.add(r.job.command);
        SiteCron.Known known = SiteCron.known();
        for (Cron.Line r : Cron.read(after, false)) {
            if (r.kind != Cron.Line.Kind.JOB || had.contains(r.job.command)) continue;
            SiteCron.Verdict v = SiteCron.judge(crontabOwner, r.job.command, known);
            if (v.movable())
                return I18n.tr("server.cronJobs.belongsToSite",
                        Map.of("site", v.site(), "user", v.siteUser()));
        }
        return null;
    }

    /** Turns a job on or off: the line stays, with or without {@code "#[off] "} in front. */
    public static CronManagement.Reply toggle(String panelUser, String name, String versionRead, int index, boolean off) {
        synchronized (CronManagement.class) {
            CronManagement.Reply readOnly = CronManagement.readOnly(name);
            if (readOnly != null) return readOnly;
            return edit(panelUser, name, versionRead, I18n.tr(off ? "server.cronJobs.log.disabled" : "server.cronJobs.log.enabled", Map.of("line", index)), t -> {
                List<Cron.Line> lines = Cron.read(t, false);
                Cron.Line r = CronManagement.jobAt(lines, index);
                if (!r.job.valid()) throw new Cron.ParseError(I18n.tr("server.cronJobs.hasErrors"));
                if (r.off == off) return t;
                int a = r.text.lastIndexOf('\n');
                String description = a < 0 ? "" : r.text.substring(0, a + 1), entryLine = r.text.substring(a + 1);
                r.text = description + (off ? Cron.OFF_MARK + entryLine : Cron.withoutOffMark(entryLine));
                return Cron.text(lines);
            });
        }
    }

    /** Removes a job, with its description. */
    public static CronManagement.Reply delete(String panelUser, String name, String versionRead, int index) {
        synchronized (CronManagement.class) {
            CronManagement.Reply readOnly = CronManagement.readOnly(name);
            if (readOnly != null) return readOnly;
            return edit(panelUser, name, versionRead, I18n.tr("server.cronJobs.log.deleted", Map.of("line", index)), t -> {
                List<Cron.Line> lines = Cron.read(t, false);
                lines.remove(CronManagement.jobAt(lines, index));
                // If only empty lines are left, the crontab is no longer needed.
                return lines.stream().allMatch(x -> x.kind == Cron.Line.Kind.EMPTY) ? "" : Cron.text(lines);
            });
        }
    }

    /**
     * The variables at the top of the crontab (before the first job): MAILTO, PATH, SHELL... Those
     * further down apply only to the jobs below them, and stay where they are.
     */
    public static CronManagement.Reply variables(String panelUser, String name, String versionRead, JSONArray variables) {
        synchronized (CronManagement.class) {
            CronManagement.Reply readOnly = CronManagement.readOnly(name);
            if (readOnly != null) return readOnly;
            return edit(panelUser, name, versionRead, I18n.tr("server.cronJobs.log.variables"), t -> {
                List<String> newLines = new ArrayList<>();
                Set<String> names = new TreeSet<>();
                for (int k = 0; variables != null && k < variables.length(); k++) {
                    JSONObject v = variables.optJSONObject(k);
                    if (v == null) throw new Cron.ParseError(I18n.tr("server.cronJobs.badVariable"));
                    // As the page sends them: a name with a space is not a name, and a value keeps its spaces (cron
                    // reads them between quotes, Cron.variableLine).
                    if (!(v.opt("name") instanceof String n) || !(v.opt("value") instanceof String value))
                        throw new Cron.ParseError(I18n.tr("server.cronJobs.badVariable"));
                    if (!VARIABLE_NAME.matcher(n).matches())
                        throw new Cron.ParseError(I18n.tr("server.cronJobs.badVariableName"));
                    if (!names.add(n)) throw new Cron.ParseError(I18n.tr("server.cronJobs.repeatedVariable", Map.of("name", n)));
                    if (value.length() > Cron.MAX_VALUE || !CronManagement.printable(value))
                        throw new Cron.ParseError(I18n.tr("server.cronJobs.badValue", Map.of("name", n)));
                    newLines.add(Cron.variableLine(n, value));
                }
                if (newLines.size() > 50) throw new Cron.ParseError(I18n.tr("server.cronJobs.tooManyVariables"));
                List<Cron.Line> lines = Cron.read(t, false);
                int where = -1;
                for (int k = 0; k < lines.size() && lines.get(k).kind != Cron.Line.Kind.JOB; ) {
                    if (lines.get(k).kind == Cron.Line.Kind.VARIABLE) {
                        if (where < 0) where = k;
                        lines.remove(k);
                    } else {
                        k++;
                    }
                }
                if (where < 0) where = 0;
                for (int k = newLines.size() - 1; k >= 0; k--) lines.add(where, new Cron.Line(Cron.Line.Kind.VARIABLE, newLines.get(k)));
                return lines.stream().allMatch(x -> x.kind == Cron.Line.Kind.EMPTY) ? "" : Cron.text(lines);
            });
        }
    }

    /** The whole text, written by hand. */
    public static CronManagement.Reply saveText(String panelUser, String name, String versionRead, String text) {
        synchronized (CronManagement.class) {
            CronManagement.Reply readOnly = CronManagement.readOnly(name);
            if (readOnly != null) return readOnly;
            return edit(panelUser, name, versionRead, I18n.tr("server.cronJobs.log.rewritten"), t -> normalize(text));
        }
    }

    /** A text written by hand or restored: Unix newlines, only printable ASCII and tabs, a newline at the end. */
    static String normalize(String text) {
        if (text == null) throw new Cron.ParseError(I18n.tr("server.cronJobs.noText"));
        String t = text.replace("\r\n", "\n");
        if (t.length() > CronManagement.MAX_TEXT) throw new Cron.ParseError(I18n.tr("server.cronJobs.tooBig", Map.of("kb", CronManagement.MAX_TEXT / 1024)));
        String[] rawLines = t.split("\n", -1);
        for (int k = 0; k < rawLines.length; k++) {
            String l = rawLines[k];
            for (int j = 0; j < l.length(); j++) {
                char c = l.charAt(j);
                if ((c < 0x20 || c > 0x7E) && c != '\t')
                    throw new Cron.ParseError(I18n.tr("server.cronJobs.lineBadChar", Map.of("line", k + 1)));
            }
            if (l.length() > 999) throw new Cron.ParseError(I18n.tr("server.cronJobs.lineTooLong", Map.of("line", k + 1)));
        }
        if (t.isBlank()) return "";
        return t.endsWith("\n") ? t : t + "\n";
    }
}
