package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The notice of a package job that did not get to its end (UPDATES-LIKE-MAIL.md, stage 1b; DaemoxCP Mail's
 * PackageRecovery, its finding 147: the only trace of an interrupted job was a WARNING line in the log, nothing on the
 * page). It says which job, with which packages, whether they are locked again, and what the panel did to complete it
 * (InterruptedJobRecovery). It stays on disk until an administrator says they have checked: the Updates page shows it
 * (stage 4 and 5).
 */
public final class InterruptedJobNotice {

    private InterruptedJobNotice() {}

    private static final Logger LOGGER = Logger.getLogger(InterruptedJobNotice.class.getName());

    /** Where the notice lives. A variable only so that the tests do not write in /var/db. */
    static Path notice = Path.of(RcService.DATA_DIR, "package-job-interrupted.json");

    /** How many interruptions the notice keeps, the newest with the ones before it inside. */
    static final int KEPT = 5;

    private static String now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /**
     * A job was interrupted: which one (from the record it wrote next to its list), with which packages. A notice
     * already there is not overwritten: it is kept inside the new one.
     */
    static void recordInterruption(JSONObject job, List<String> packages) {
        JSONObject n = new JSONObject()
                .put("turnId", job.optString("turnId", ""))
                .put("description", job.optString("description", ""))
                .put("startedUtc", job.optString("startedUtc", ""))
                .put("detectedUtc", now())
                .put("packages", new JSONArray(packages));
        JSONObject old = notice();
        if (!old.isEmpty()) n.put("earlier", old);
        // At most KEPT notices in the chain: one per interruption nobody closed, the oldest dropped
        JSONObject at = n;
        for (int depth = 1; at != null; depth++) {
            JSONObject next = at.optJSONObject("earlier");
            if (next != null && depth >= KEPT) { at.remove("earlier"); break; }
            at = next;
        }
        write(n);
        // The job's id and the packages in English; the description is in the panel's language (the notice)
        LOGGER.warning("Interrupted package job recorded in " + notice + ": job "
                + (job.optString("turnId", "").isEmpty() ? "of unknown id" : job.optString("turnId")) + ", packages " + packages);
    }

    /**
     * Like recordInterruption, once per job: the restore runs again every 30 seconds while pkg still works, and the
     * same job must not pile up as its own "earlier".
     */
    public static void recordOnce(JSONObject job, List<String> packages) {
        String id = job.optString("turnId", "");
        if (!id.isEmpty() && id.equals(notice().optString("turnId"))) return;
        recordInterruption(job, packages);
    }

    /** The packages are locked again: the notice says so, and stays until someone checks. */
    public static void markRelocked() {
        JSONObject n = notice();
        if (n.isEmpty() || n.has("relockedUtc")) return;
        write(n.put("relockedUtc", now()));
    }

    /**
     * The interrupted job was completed by the panel (InterruptedJobRecovery): the notice says what it did and whether
     * everything adds up. If there was no notice (a job that had unlocked nothing, so it left no list), it is made from
     * the job's trace.
     */
    static void recordRecovery(JSONObject running, JSONObject recovery) {
        List<String> names = new ArrayList<>();
        JSONArray ch = recovery.optJSONArray("changed");
        for (int i = 0; ch != null && i < ch.length(); i++) names.add(ch.getJSONObject(i).optString("name"));
        write(of(running, names).put("recovery", recovery));
    }

    /** That job's notice: the one on disk if it is its own, otherwise a new one with the earlier inside. */
    private static JSONObject of(JSONObject trace, List<String> packages) {
        String id = trace.optString("id", "");
        JSONObject n = notice();
        if (n.isEmpty() || !id.equals(n.optString("turnId", id))) {
            recordInterruption(new JSONObject().put("turnId", id).put("description", trace.optString("description", ""))
                    .put("startedUtc", trace.optString("startedUtc", "")), packages);
            n = notice();
        }
        return n;
    }

    /**
     * What the panel does with the rest of the interrupted job (JobResume): "waiting", "running", "done", "failed" (why
     * in {@code detail}), or not at all: "twice".
     */
    static void recordResume(JSONObject trace, String state, String detail) {
        write(of(trace, List.of()).put("resume", new JSONObject().put("state", state).put("detail", detail == null ? "" : detail).put("atUtc", now())));
    }

    /** A PHP jail caught in the middle of its update was put back: {version, ok, why}. */
    static void recordJail(JSONObject trace, JSONObject jail) {
        write(of(trace, List.of()).put("jail", jail));
    }

    /** The notice states a completed and verified job: something to read, not something to do. */
    static boolean completed(JSONObject n) {
        JSONObject r = n.optJSONObject("recovery"), jail = n.optJSONObject("jail"), s = n.optJSONObject("resume");
        // Resumed and ended well: whatever the recovery still found wrong was put right by the rest of the update.
        if (s != null) return "done".equals(s.optString("state"));
        if (r == null && jail == null) return false;
        return (r == null || r.optBoolean("ok")) && (jail == null || jail.optBoolean("ok"));
    }

    /** The notice, or an empty object if there is none. */
    public static JSONObject notice() {
        try { return new JSONObject(Files.readString(notice)); }
        catch (Exception e) { return new JSONObject(); }
    }

    /** For the page: the notice with its text, and the packages still unlocked if the list is still on disk. */
    public static JSONObject status() {
        JSONObject r = new JSONObject().put("success", true);
        JSONObject n = notice();
        r.put("notice", n.isEmpty() ? JSONObject.NULL : n.put("text", text(n)).put("completed", completed(n)));
        if (PackageQueue.statePresent() && !PackageQueue.listAtWork()) r.put("stillUnprotected", new JSONArray(statePackages()));
        return r;
    }

    /** The names written in the interrupted job's list. */
    public static List<String> statePackages() {
        try {
            return Files.readAllLines(PackageQueue.list).stream().map(String::trim)
                    .filter(l -> !l.isEmpty() && PackagePlan.validName(l)).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * The administrator has checked: the notice is closed. Not while packages are still unlocked: that is not a
     * notice to file away, it is a job to finish.
     */
    public static JSONObject dismiss() {
        if (PackageQueue.statePresent())
            return new JSONObject().put("success", false).put("error", I18n.tr("server.recovery.cannotDismiss"));
        try {
            Files.deleteIfExists(notice);
            return new JSONObject().put("success", true).put("note", I18n.tr("server.recovery.dismissed"));
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Cannot remove " + notice, e);
            return new JSONObject().put("success", false).put("error", org.daemoxcp.web.webserver.ExchangeHelpers.failure(e));
        }
    }

    private static void write(JSONObject n) {
        try {
            Files.createDirectories(notice.getParent());
            Path tmp = notice.resolveSibling(notice.getFileName() + ".tmp");
            Files.writeString(tmp, n.toString(2) + "\n", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            Files.move(tmp, notice, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Cannot write " + notice, e);
        }
    }

    /** What the panel did when completing the job, in one sentence: packages, reinstallations, services. */
    static String actions(JSONObject r) {
        List<String> parts = new ArrayList<>();
        JSONArray ch = r.optJSONArray("changed");
        if (ch != null && ch.length() > 0) {
            List<String> list = new ArrayList<>();
            for (int i = 0; i < ch.length(); i++) {
                JSONObject c = ch.getJSONObject(i);
                if (c.optBoolean("sameVersion"))
                    list.add(I18n.tr("server.recovery.actions.sameVersion", Map.of("name", c.optString("name"), "version", c.optString("to"))));
                else
                    list.add(c.optString("name") + " " + (c.optString("from").isEmpty() ? "-" : c.optString("from")) + " -> "
                            + (c.optString("to").isEmpty() ? "-" : c.optString("to")));
            }
            parts.add(I18n.tr("server.recovery.actions.changed", Map.of("list", String.join(", ", list))));
        }
        JSONArray re = r.optJSONArray("reinstalled");
        if (re != null && re.length() > 0)
            parts.add(I18n.tr("server.recovery.actions.reinstalled", Map.of("list",
                    String.join(" ", re.toList().stream().map(String::valueOf).toList()))));
        JSONArray last = r.optJSONArray("lastInstalled");
        if (last != null && last.length() > 0)
            parts.add(I18n.tr("server.recovery.actions.lastInstalled", Map.of("list",
                    String.join(" ", last.toList().stream().map(String::valueOf).toList()))));
        JSONArray back = r.optJSONArray("broughtBack");
        if (back != null && back.length() > 0)
            parts.add(I18n.tr("server.recovery.actions.broughtBack", Map.of("list",
                    String.join(" ", back.toList().stream().map(String::valueOf).toList()))));
        JSONArray sv = r.optJSONArray("services");
        List<String> handled = new ArrayList<>();
        for (int i = 0; sv != null && i < sv.length(); i++) {
            JSONObject o = sv.getJSONObject(i);
            handled.add(I18n.tr("server.recovery.actions." + o.optString("action"), Map.of("s", o.optString("name"),
                    "before", o.optString("pidBefore", "?"), "after", o.optString("pidAfter", "?"))));
        }
        parts.add(handled.isEmpty() ? I18n.tr("server.recovery.actions.noServices")
                : I18n.tr("server.recovery.actions.services", Map.of("list", String.join(", ", handled))));
        return String.join(" ", parts);
    }

    /** The notice's text in the request's language. */
    static String text(JSONObject n) {
        String what = I18n.forReader(n.optString("description", ""));
        String list = String.join(" ", n.optJSONArray("packages") == null ? List.of()
                : n.getJSONArray("packages").toList().stream().map(String::valueOf).toList());
        String state = !n.optString("relockedUtc").isEmpty()
                ? I18n.tr("server.recovery.relocked", Map.of("when", I18n.utc(n.optString("relockedUtc"))))
                : I18n.tr("server.recovery.notYetRelocked");
        JSONObject r = n.optJSONObject("recovery"), jail = n.optJSONObject("jail"), s = n.optJSONObject("resume");
        if (jail != null || s != null) {
            List<String> parts = new ArrayList<>();
            parts.add(I18n.tr("server.recovery.stoppedText", Map.of("what", what.isEmpty() ? I18n.tr("server.recovery.unknownJob") : what,
                    "started", I18n.utc(n.optString("startedUtc", "?")), "detected", I18n.utc(n.optString("detectedUtc", "?")))));
            if (r != null) parts.add(actions(r));
            if (jail != null) parts.add(I18n.tr(jail.optBoolean("ok") ? "server.recovery.jailBack" : "server.recovery.jailNotBack",
                    Map.of("v", jail.optString("version"), "why", jail.optString("why"))));
            String how = s == null ? "" : s.optString("state");
            if (r != null && !"done".equals(how) && r.optJSONArray("problems") != null)
                for (Object p : r.getJSONArray("problems").toList()) parts.add(String.valueOf(p));
            if (s != null) parts.add(I18n.tr("server.recovery.resume." + how, Map.of("when", I18n.utc(s.optString("atUtc", "?")), "why", s.optString("detail"))));
            return String.join(" ", parts);
        }
        if (r != null) {
            // The panel completed it: what it did, and only if something does not add up, what is left.
            Map<String, String> v = new java.util.HashMap<>();
            v.put("what", what.isEmpty() ? I18n.tr("server.recovery.unknownJob") : what);
            v.put("started", I18n.utc(n.optString("startedUtc", "?")));
            v.put("detected", I18n.utc(n.optString("detectedUtc", "?")));
            v.put("done", I18n.utc(r.optString("finishedUtc", "?")));
            v.put("actions", actions(r));
            v.put("problems", String.join(" ", r.optJSONArray("problems") == null ? List.of()
                    : r.getJSONArray("problems").toList().stream().map(String::valueOf).toList()));
            return I18n.tr(r.optBoolean("ok") ? "server.recovery.completedText" : "server.recovery.completedProblemsText", v);
        }
        return I18n.tr("server.recovery.text", Map.of(
                "what", what.isEmpty() ? I18n.tr("server.recovery.unknownJob") : what,
                "started", I18n.utc(n.optString("startedUtc", "?")),
                "detected", I18n.utc(n.optString("detectedUtc", "?")),
                "state", state,
                "list", list.isEmpty() ? "?" : list));
    }
}
