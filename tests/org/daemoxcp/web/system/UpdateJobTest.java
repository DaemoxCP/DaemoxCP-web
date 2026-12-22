package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

/**
 * UPDATES-LIKE-MAIL.md, stage 1: the job of the software's updates, its log on disk, and the package turn across
 * processes (DaemoxCP Mail's rules, now in the web panel).
 *
 * <ol>
 *   <li>The log on disk (JobJournal): the folder only for root (0700), each file 0600, its name (UTC time, type, id),
 *       the start line, every line with its UTC time, the end with status and duration; the list with the status read
 *       from the end; a log read only by a name of the right form; the oldest beyond the number kept removed; an error
 *       followed by a job of the same family that went well: settled.</li>
 *   <li>The job (UpdateJob): "completed" or "error" seen only once the end is written (written to FAIL without it:
 *       the job that says completed and then goes on); what waits for the end runs before the end line, while the
 *       page still sees "running"; the end once only; a job that ends without an outcome is an error; the duration in
 *       seconds; an unknown job said as unknown.</li>
 *   <li>The turn across processes (PackageQueue): a second real process holds it, and this one does not take it and
 *       says it is another panel process, with its pid; killed with kill -9, the turn is free again for the locks, and a
 *       real job waits until the dead job is completed from its trace; the trace of the
 *       running job on disk (id, pid, packages at the start) and gone at the release; who wrote the list, next to it,
 *       gone with it.</li>
 * </ol>
 *
 * Everything in a test folder; nothing on the machine changes. On the VM, like the others:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.UpdateJobTest
 */
public class UpdateJobTest {

    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        Path d = Files.createTempDirectory("update-job-test");
        Path keepDir = JobJournal.dir;
        int keepKeep = JobJournal.keep;
        Path keepList = PackageQueue.list, keepLock = PackageQueue.turnLock;
        var keepSnapshot = PackageQueue.snapshot;
        try {
            JobJournal.dir = d.resolve("jobs");
            PackageQueue.list = d.resolve("panel-maintenance-locks");
            PackageQueue.turnLock = d.resolve("package-turn.lock");
            PackageQueue.snapshot = () -> new JSONObject().put("inventory", new JSONObject().put("nginx", "1.28.0"))
                    .put("services", new JSONObject().put("nginx", true));
            journal();
            job();
            turn(d);
        } finally {
            JobJournal.dir = keepDir;
            JobJournal.keep = keepKeep;
            PackageQueue.list = keepList;
            PackageQueue.turnLock = keepLock;
            PackageQueue.snapshot = keepSnapshot;
            try (var s = Files.walk(d)) {
                s.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void journal() throws Exception {
        System.out.println("== 1. The log on disk ==");
        long t = System.currentTimeMillis();
        Path fa = JobJournal.open("osp-1", "os-patch", t);
        JobJournal.append(fa, "first line");
        JobJournal.append(fa, "second line");
        JobJournal.end(fa, "completed", "", "patched", 7);
        String text = Files.readString(fa);
        check("the folder exists, only for root (0700)",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(JobJournal.dir)).equals("rwx------"));
        check("the file only for root (0600)", PosixFilePermissions.toString(Files.getPosixFilePermissions(fa)).equals("rw-------"));
        check("the name: UTC time, type, id (" + fa.getFileName() + ")",
                fa.getFileName().toString().matches("[0-9]{8}-[0-9]{6}-os-patch__osp-1\\.log"));
        check("the start line", text.startsWith("=== job osp-1 (os-patch) started 20"));
        check("every line with its UTC time", text.matches("(?s).*\\n20[0-9-]+T[0-9:]+Z first line\\n20[0-9-]+T[0-9:]+Z second line\\n.*"));
        check("the end: status, outcome and duration", text.trim().endsWith("=== end: completed after 7 s; outcome: patched ==="));
        Path fb = JobJournal.open("upd-2", "update_everything", t + 1000);
        JobJournal.end(fb, "error", "pkg said\nno", "", 3);
        Path fc = JobJournal.open("upd-3", "guided_update", t + 2000);
        JobJournal.append(fc, "working");
        JSONArray list = JobJournal.list(10).getJSONArray("journals");
        StringBuilder statuses = new StringBuilder();
        for (int i = 0; i < list.length(); i++)
            statuses.append(list.getJSONObject(i).getString("type")).append('=').append(list.getJSONObject(i).getString("status")).append(' ');
        check("the list, newest first, the status from the end: " + statuses.toString().trim(),
                statuses.toString().trim().equals("guided_update=unfinished update_everything=error os-patch=completed"));
        check("the error on one line in the end line", Files.readString(fb).contains("; error: pkg said no ==="));
        JSONObject r = JobJournal.read(fa.getFileName().toString());
        check("a log read by its name", r.optBoolean("success") && r.getString("text").contains("second line"));
        for (String bad : new String[]{"../etc/passwd", "x.log", "20000101-000000-x__y.log/../../z", ""}) {
            JSONObject x = JobJournal.read(bad);
            check("refused: \"" + bad + "\"", !x.optBoolean("success") && x.optString("text").isEmpty());
        }
        JobJournal.end(fc, "completed", "", "", 1);
        JSONArray settled = JobJournal.list(10).getJSONArray("journals");
        check("an error of a package job followed by another package job that went well: settled",
                settled.getJSONObject(1).getBoolean("settled") && !settled.getJSONObject(0).getBoolean("settled")
                && !settled.getJSONObject(2).getBoolean("settled"));
        JobJournal.keep = 4;
        for (int i = 0; i < 3; i++) JobJournal.open("old-" + i, "jail_update", t - 86_400_000L * (i + 1));
        JobJournal.open("new-1", "jail_update", t + 5000);
        List<Path> left = JobJournal.files();
        check("4 kept, the newest (" + left.size() + ")", left.size() == 4
                && left.stream().noneMatch(p -> p.getFileName().toString().contains("old-")));
    }

    static void job() throws Exception {
        System.out.println("\n== 2. The job ==");
        UpdateJob j = UpdateJob.create("upd-test-1", "update_everything", "Update everything");
        check("just made: pending", "pending".equals(j.toJson().getString("status")));
        j.status = "running";
        j.write("step 1");
        j.complete("all done");
        // Written to FAIL without visibleStatus: the job says completed and still has work to do
        check("completed but the end not written: still running", "running".equals(j.toJson().getString("status")));
        String[] seen = new String[1];
        j.beforeEnd(() -> {
            j.write("way back: removed, nothing changed");
            seen[0] = j.visibleStatus();
        });
        j.beforeEnd(() -> { throw new IllegalStateException("a cleanup that throws"); });
        j.finish();
        j.finish();
        check("the end written: completed", "completed".equals(j.toJson().getString("status")));
        check("meanwhile, what waited for the end saw running", "running".equals(seen[0]));
        Path f = JobJournal.files().stream().filter(p -> p.getFileName().toString().contains("upd-test-1")).findFirst().orElseThrow();
        List<String> lines = Files.readAllLines(f);
        long ends = lines.stream().filter(l -> l.contains("=== end: ")).count();
        check("the cleanup's line before the end, the end the last line, once (" + ends + ")", ends == 1
                && lines.get(lines.size() - 1).contains("=== end: completed") && lines.get(lines.size() - 2).contains("way back"));
        check("the duration in seconds, not milliseconds", j.toJson().getLong("elapsedSeconds") < 60);
        UpdateJob k = UpdateJob.create("upd-test-2", "update_everything", "Update everything");
        k.status = "running";
        k.finish();
        check("ended without an outcome: an error that says so", "error".equals(k.toJson().getString("status"))
                && k.toJson().getString("errorMessage").equals(I18n.tr("server.updateJob.noOutcome")));
        UpdateJob e = UpdateJob.create("upd-test-3", "guided_update", "nginx");
        e.status = "running";
        e.fail("pkg refused");
        check("failed but the end not written: still running", "running".equals(e.toJson().getString("status")));
        e.finish();
        check("then: error, with its message", "error".equals(e.toJson().getString("status"))
                && "pkg refused".equals(e.toJson().getString("errorMessage")));
        JSONObject unknown = UpdateJob.status("upd-no-such-job");
        check("an unknown job: said as unknown", !unknown.getBoolean("success") && unknown.getBoolean("unknown"));
        check("a known one: its state", UpdateJob.status("upd-test-1").getJSONObject("job").getString("result").equals("all done"));
    }

    static void turn(Path d) throws Exception {
        System.out.println("\n== 3. The turn across processes ==");
        check("free at the start", PackageQueue.take("p-1", "maintenance") == null);
        JSONObject rec = PackageQueue.runningRecord();
        check("the running job's trace: id, pid, packages and services at the start (" + rec.optString("id") + ")",
                "p-1".equals(rec.optString("id")) && rec.optLong("pid") == ProcessHandle.current().pid()
                && "1.28.0".equals(rec.optJSONObject("inventory").optString("nginx")));
        check("the lock file names the process", Files.readString(PackageQueue.turnLock).startsWith("pid " + ProcessHandle.current().pid() + ", maintenance"));
        check("the lock file and the trace only for root (0600)",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(PackageQueue.turnLock)).equals("rw-------")
                && PosixFilePermissions.toString(Files.getPosixFilePermissions(PackageQueue.running())).equals("rw-------"));
        check("who holds it for the log: this job in this process", PackageQueue.holderForLog().equals("job p-1 in this process"));
        check("the list written", PackageQueue.writeState(List.of("nginx", "php84")) == null);
        JSONObject job = PackageQueue.jobRecord();
        check("who wrote it, next to it: the turn's id and the packages", "p-1".equals(job.optString("turnId"))
                && job.getJSONArray("packages").length() == 2);
        PackageQueue.clearState();
        check("the list and who wrote it gone together", !PackageQueue.statePresent() && PackageQueue.jobRecord().isEmpty());
        PackageQueue.release("p-1");
        check("released: the trace gone", PackageQueue.runningRecord().isEmpty() && PackageQueue.holder() == null);

        String javaBin = ProcessHandle.current().info().command().orElse("java");
        Process other = new ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"),
                "org.daemoxcp.web.system.PackageTurnHolder", d.toString()).redirectErrorStream(true).start();
        try {
            BufferedReader out = new BufferedReader(new InputStreamReader(other.getInputStream(), StandardCharsets.UTF_8));
            String first = out.readLine();
            check("the second process holds the turn (" + first + ")", "HELD".equals(first));
            String busy = PackageQueue.take("p-2", "upgrade of nginx");
            check("this one does not take it, and says another panel process holds it, with its pid (" + busy + ")",
                    busy != null && busy.contains(I18n.tr("server.turn.otherProcess", java.util.Map.of("who", "pid " + other.pid())).split(":")[0])
                    && busy.contains("pid " + other.pid()));
            check("nor for the locks", PackageQueue.takeForLocks("p-3", "locks") != null);
            check("for the log: another panel process, its pid, its job", PackageQueue.holderForLog().equals("job holder-1, pid " + other.pid()));
            other.destroyForcibly();
            other.waitFor();
            // Killed, the cross-process lock is free at once; its job's trace stays for the running panel, which
            // completes the job from it (InterruptedJobRecovery): until then no real job starts (UPDATES-LIKE-MAIL.md
            // stage 6, 21/12/2026).
            check("killed with kill -9: the turn is free again for putting the locks back", PackageQueue.takeForLocks("p-4", "after the kill") == null);
            PackageQueue.release("p-4");
            check("  a real job waits until the dead job is completed, and says so",
                    I18n.tr("server.turn.interruptedPending").equals(PackageQueue.take("p-5", "after the kill"))
                            && "holder-1".equals(PackageQueue.runningRecord().optString("id")));
            PackageQueue.deleteRunning();
            check("  completed (its trace gone): a real job takes the turn", PackageQueue.take("p-6", "after the recovery") == null);
            PackageQueue.release("p-6");
        } finally {
            other.destroyForcibly();
        }
    }

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }
}
