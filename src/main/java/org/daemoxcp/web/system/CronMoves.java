package org.daemoxcp.web.system;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.logging.Level;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Jobs moved to the crontab of their site's user, one or all of them, removed first and added after; and the off
 * marks of before moved to today's, at every start.
 *
 * <p>Split out of {@link CronManagement} (CLASS-SPLIT.md, stage 4).
 */
public final class CronMoves {

    private CronMoves() {}

    /** How many jobs a "Move all" moves at most: a ceiling, not an expected limit. */
    static final int MAX_MOVES = 200;

    /**
     * At every start (RootPartStart.bootRepairs): the disabled jobs still marked with {@link Cron#LEGACY_OFF_MARK} ("#[spento] ",
     * written until 25/11/2026, r26) take the current mark, in every crontab of the machine. Only the mark changes: the
     * crontab is read with Cron.read and written again with Cron.text, which writes every disabled job with OFF_MARK and
     * everything else byte for byte; a crontab whose other lines would not come back identical is left alone. The copy
     * before the change is kept like the one of any other edit. Returns how many crontabs changed.
     */
    public static int moveOldOffMarks() {
        synchronized (CronManagement.class) {
            int moved = 0;
            try {
                for (String name : CronManagement.os.usersWithCrontab()) {
                    try {
                        String before = CronManagement.os.read(name);
                        if (before == null || !before.contains(Cron.LEGACY_OFF_MARK)) continue;
                        String after = Cron.text(Cron.read(before, false));
                        if (after.equals(before) || !onlyMarksChanged(before, after)) continue;
                        CronVersions.saveVersion(name, before);
                        CronManagement.os.install(name, after);
                        moved++;
                        CronManagement.LOGGER.info("Cron of " + name + ": disabled jobs moved to the mark " + Cron.OFF_MARK.strip());
                    } catch (Exception e) {
                        CronManagement.LOGGER.log(Level.WARNING, "Cron of " + name + ": the old mark of disabled jobs stays", e);
                    }
                }
            } catch (Exception e) {
                CronManagement.LOGGER.log(Level.WARNING, "The crontabs could not be listed: the old mark of disabled jobs stays", e);
            }
            return moved;
        }
    }

    /** True if after is before with only LEGACY_OFF_MARK turned into OFF_MARK at the start of some lines. */
    static boolean onlyMarksChanged(String before, String after) {
        String b = before.endsWith("\n") ? before : before + "\n";
        String[] x = b.split("\n", -1), y = after.split("\n", -1);
        if (x.length != y.length) return false;
        for (int i = 0; i < x.length; i++)
            if (!x[i].equals(y[i]) && !(x[i].startsWith(Cron.LEGACY_OFF_MARK)
                    && y[i].equals(Cron.OFF_MARK + x[i].substring(Cron.LEGACY_OFF_MARK.length())))) return false;
        return true;
    }

    /**
     * Moves the job at index from the named crontab to the crontab of its site's user.
     *
     * The order is deliberate: first it is REMOVED from the source, then added to the
     * destination. The other way round, a destination already installed and a source that
     * cannot be rewritten would make the job run TWICE, and a job that runs twice can send
     * two emails or issue two invoices, while one that skips a run starts again at the next
     * one. Both texts are checked before touching any crontab, and if the addition fails
     * the source goes back to how it was.
     *
     * The line moves IDENTICAL, byte for byte: the command is not rewritten. A job that
     * depended on root privileges is not moved at all (SiteCron holds it back), and so
     * there is nothing to guess here.
     */
    public static CronManagement.Reply move(String panelUser, String owner, String readVersion, int index) {
        synchronized (CronManagement.class) {
            try {
                if (CronManagement.user(owner) == null) return CronManagement.error(404, I18n.tr("server.cronJobs.noUser"));
                if (readVersion == null || !CronManagement.HEX.matcher(readVersion).matches())
                    return CronManagement.error(400, I18n.tr("server.cronJobs.noVersion"));
                String before = CronManagement.os.read(owner);
                if (!CronVersions.version(before).equals(readVersion))
                    return CronManagement.error(409, I18n.tr("server.cronJobs.changedMeanwhile", Map.of("user", owner)));
                List<Cron.Line> lines = Cron.read(before == null ? "" : before, false);
                Cron.Line line;
                try { line = CronManagement.jobAt(lines, index); }
                catch (Cron.ParseError e) { return CronManagement.error(400, e.getMessage()); }
                SiteCron.Verdict v = SiteCron.judge(owner, line.job.command);
                if (!v.movable()) return CronManagement.error(400, I18n.tr("server.cronJobs.notToMove"));
                String to = v.siteUser();
                if (CronManagement.user(to) == null) return CronManagement.error(404, I18n.tr("server.cronJobs.noUser"));
                CronManagement.Reply failure = transfer(owner, before, lines, index, to);
                if (failure != null) return failure;
                CronManagement.LOGGER.info("Cron line " + index + " moved from " + owner + " to " + to
                        + " (site " + v.site() + ", by " + panelUser + ")");
                // The warning travels with the outcome: the job is moved, and it says what must be
                // fixed so that it writes again where it meant to.
                String warning = v.warning() == null ? "" : CronManagement.noteText(v.warning());
                String message = I18n.tr("server.cronJobs.moved", Map.of("site", v.site(), "user", to));
                return CronManagement.ok(new JSONObject().put("version", CronVersions.version(CronManagement.os.read(owner)))
                        .put("from", owner).put("to", to).put("site", v.site())
                        .put("warning", warning)
                        .put("message", warning.isEmpty() ? message : message + " " + warning));
            } catch (Exception e) {
                CronManagement.LOGGER.log(Level.WARNING, "Moving a cron line of " + owner + " failed", e);
                return CronManagement.error(500, I18n.tr("server.cronJobs.changeFailed", Map.of("error", CronManagement.kind(e))));
            }
        }
    }

    /**
     * The actual transfer: null if it went well, otherwise the error response and neither
     * of the two crontabs changed (or the source put back as it was).
     */
    private static CronManagement.Reply transfer(String from, String before, List<Cron.Line> lines, int index, String to)
            throws IOException {
        String line = lines.get(index).text;
        List<Cron.Line> without = new ArrayList<>(lines);
        without.remove(index);
        String sourceAfter = Cron.text(without);
        String targetBefore = CronManagement.os.read(to);
        String targetAfter = (targetBefore == null || targetBefore.isEmpty()
                ? "" : targetBefore.endsWith("\n") ? targetBefore : targetBefore + "\n") + line + "\n";
        // Both checked before writing: better two refusals than a half-written crontab.
        String problem = CronEdits.validate(sourceAfter);
        if (problem == null) problem = CronEdits.validate(targetAfter);
        if (problem != null) return CronManagement.error(400, problem);
        CronVersions.saveVersion(from, before);
        CronVersions.saveVersion(to, targetBefore);
        try {
            if (sourceAfter.isBlank()) CronManagement.os.remove(from); else CronManagement.os.install(from, sourceAfter);
        } catch (IOException e) {
            CronManagement.LOGGER.warning("crontab refused the text for " + from + ": " + e.getMessage());
            return CronManagement.error(400, I18n.tr("server.cronJobs.rejected"));
        }
        try {
            CronManagement.os.install(to, targetAfter);
        } catch (IOException e) {
            // The destination said no: the source goes back to how it was, so the job is not lost.
            String restored;
            try {
                if (before == null || before.isEmpty()) CronManagement.os.remove(from); else CronManagement.os.install(from, before);
                restored = I18n.tr("server.cronJobs.moveUndone");
            } catch (IOException e2) {
                restored = I18n.tr("server.cronJobs.moveLost", Map.of("user", from));
            }
            CronManagement.LOGGER.warning("crontab refused the moved line for " + to + ": " + e.getMessage());
            return CronManagement.error(400, I18n.tr("server.cronJobs.moveFailed", Map.of("user", to)) + " " + restored);
        }
        return null;
    }

    /**
     * Moves all the misplaced jobs that can be moved, one by one through the path
     * above. Reads again at every round because every move changes the indexes, and sets aside
     * the lines that have already failed, so the loop always ends.
     */
    public static CronManagement.Reply moveAll(String panelUser) {
        synchronized (CronManagement.class) {
            JSONArray results = new JSONArray();
            Set<String> tried = new TreeSet<>();
            int done = 0, withWarning = 0;
            try {
                for (int round = 0; round < MAX_MOVES; round++) {
                    String owner = null, version = null;
                    int index = -1;
                    SiteCron.Known known = SiteCron.known();
                    for (String name : CronManagement.os.usersWithCrontab()) {
                        if (!CronManagement.USER_PATTERN.matcher(name).matches()) continue;
                        String text;
                        try {
                            text = CronManagement.os.read(name);
                        } catch (JailFiles.TooLarge e) {
                            continue;   // never parsed (F69): nothing in it is moved
                        }
                        if (text == null) continue;
                        List<Cron.Line> lines = Cron.read(text, false);
                        for (int k = 0; k < lines.size() && index < 0; k++) {
                            Cron.Line r = lines.get(k);
                            if (r.kind != Cron.Line.Kind.JOB || tried.contains(name + "\u0000" + r.text)) continue;
                            if (SiteCron.judge(name, r.job.command, known).movable()) {
                                owner = name; version = CronVersions.version(text); index = k;
                            }
                        }
                        if (index >= 0) break;
                    }
                    if (index < 0) break;
                    String text = CronManagement.os.read(owner);
                    tried.add(owner + "\u0000" + Cron.read(text, false).get(index).text);
                    CronManagement.Reply r = move(panelUser, owner, version, index);
                    if (r.status() == 200) {
                        done++;
                        if (!r.body().optString("warning").isEmpty()) withWarning++;
                    }
                    // A move done says it in "message", one refused in "error" (the pages' shape): each line has its own.
                    results.put(new JSONObject().put("from", owner)
                            .put("success", r.status() == 200)
                            .put("warning", r.body().optString("warning"))
                            .put("message", r.body().optString(r.status() == 200 ? "message" : "error")));
                }
            } catch (Exception e) {
                CronManagement.LOGGER.log(Level.WARNING, "Moving every misplaced cron line failed", e);
                return CronManagement.error(500, I18n.tr("server.cronJobs.changeFailed", Map.of("error", CronManagement.kind(e))));
            }
            String message = I18n.trn("server.cronJobs.movedAll", done, Map.of("n", done));
            // How many have something to fix is said right away: the line-by-line list is below,
            // but whoever pressed the button must know that it did not end there.
            if (withWarning > 0) message += " " + I18n.trn("server.cronJobs.movedWithWarning", withWarning,
                    Map.of("n", withWarning));
            return CronManagement.ok(new JSONObject().put("done", done).put("withWarning", withWarning)
                    .put("results", results).put("message", message));
        }
    }
}
