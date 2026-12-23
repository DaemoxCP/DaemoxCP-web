package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * JobResume: "Update everything", interrupted, goes on by itself, once, with the steps and the changes approved; never
 * after going back to another boot environment; and the notice says how it ended. The trace is a dead process's.
 */
public class JobResumeTest {

    static int failed;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final JSONArray STEPS = new JSONArray().put(new JSONObject().put("kind", "os").put("name", "").put("signature", ""))
            .put(new JSONObject().put("kind", "package").put("name", "nginx").put("signature", ""));

    static JSONObject trace(String id, JSONObject resume) throws Exception {
        Process p = new ProcessBuilder("true").start();
        p.waitFor();
        JSONObject t = new JSONObject().put("id", id).put("description", "update everything").put("startedUtc", java.time.Instant.now().toString())
                .put("startedEpoch", 1_000_000).put("pid", p.pid()).put("inventory", new JSONObject().put("nginx", "1.28"))
                .put("services", new JSONObject().put("nginx", true));
        return resume == null ? t : t.put("resume", resume);
    }

    static String watch(InterruptedJobRecovery.Machine m, java.util.function.Function<JSONObject, JSONObject> starter) {
        InterruptedJobRecovery.completeIfInterrupted(m);
        return JobResume.once(starter);
    }

    static String state() {
        JSONObject s = InterruptedJobNotice.notice().optJSONObject("resume");
        return s == null ? "" : s.optString("state");
    }

    static void clean() throws Exception {
        for (Path p : List.of(PackageQueue.running(), JobResume.file(), InterruptedJobNotice.notice)) Files.deleteIfExists(p);
    }

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        Path d = Files.createTempDirectory("job-resume");
        PackageQueue.turnLock = d.resolve("package-turn.lock");
        PackageQueue.list = d.resolve("list");
        InterruptedJobNotice.notice = d.resolve("interrupted.json");
        JobJournal.dir = d.resolve("jobs");
        Map<String, Boolean> services = new TreeMap<>(Map.of("nginx", true));
        PackageQueue.snapshot = () -> new JSONObject().put("inventory", new JSONObject().put("nginx", "1.28")).put("services", new JSONObject().put("nginx", true));
        String[] booted = {"default"};
        JobResume.bootEnvironment = () -> booted[0];
        InterruptedJobRecoveryTest.Fake m = new InterruptedJobRecoveryTest.Fake();
        m.inventory.put("nginx", "1.28");
        m.service("nginx", true, 10);
        List<JSONObject> asked = new ArrayList<>();
        java.util.function.Function<JSONObject, JSONObject> starts = left -> {
            asked.add(left);
            return new JSONObject().put("success", true).put("jobId", "all-2");
        };

        System.out.println("== 1. The trace keeps what is needed ==");
        JSONObject kept = JobResume.of(STEPS, new JSONObject().put("nginx", "1.29"), 0);
        java.util.concurrent.CountDownLatch end = new java.util.concurrent.CountDownLatch(1), begun = new java.util.concurrent.CountDownLatch(1);
        JSONObject[] during = {null};
        String[] endedAs = {""};
        PackageJobs.startResumable("all-1", "update_everything", "update everything", "test", kept, j -> {
            during[0] = PackageQueue.runningRecord();
            j.complete("done");
            begun.countDown();
        }, j -> endedAs[0] = j.status);
        if (!begun.await(60, java.util.concurrent.TimeUnit.SECONDS)) {
            // Its way back is a real boot environment, named after the second: another run of this test may have just made it.
            System.out.println("CANNOT RUN: the job did not begin (another run of this test in the same second?)");
            System.exit(75);
        }
        check("while the job runs, its trace holds the steps, the approved changes and the boot environment", during[0].optString("id").equals("all-1")
                && during[0].getJSONObject("resume").getJSONArray("steps").length() == 2 && during[0].getJSONObject("resume").optString("bootEnvironment").equals("default")
                && during[0].getJSONObject("resume").getJSONObject("approved").optString("nginx").equals("1.29"));
        for (int i = 0; i < 100 && PackageQueue.holder() != null; i++) Thread.sleep(50);
        check("  when it ends by itself, well or not, nothing is left to resume", PackageQueue.runningRecord().isEmpty()
                && JobResume.once(starts).isEmpty() && asked.isEmpty());
        check("  and what follows its end was told how it ended", endedAs[0].equals("completed"));

        System.out.println("== 2. Interrupted ==");
        clean();
        PackageQueue.writeJson(PackageQueue.running(), trace("all-1", kept));
        String said = watch(m, starts);
        check("interrupted before any package changed (FreeBSD's patches): it goes on (" + said + ")", asked.size() == 1
                && asked.get(0).getJSONObject("resume").getJSONArray("steps").length() == 2 && said.contains("all-1 goes on as all-2"));
        check("  with what tells, at the end, whether a package is missing", asked.get(0).optJSONObject("inventory") != null
                && asked.get(0).getJSONObject("inventory").optString("nginx").equals("1.28"));
        check("  the trace and what was kept are gone, the notice says it runs", PackageQueue.runningRecord().isEmpty() && !Files.exists(JobResume.file())
                && state().equals("running") && !InterruptedJobNotice.completed(InterruptedJobNotice.notice())
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("is going on with what was left"));
        check("  once only", JobResume.once(starts).isEmpty() && asked.size() == 1);
        // A job that ends before its start has even been noted (its boot environment could not be made): how it ended stays.
        clean();
        PackageQueue.writeJson(PackageQueue.running(), trace("all-1", kept));
        watch(m, x -> {
            JobResume.ended(x, false, "no space for the way back.");
            return new JSONObject().put("success", true).put("jobId", "all-3");
        });
        check("a resumed job that ends at once: its end is not covered by \"it is going on\"", state().equals("failed")
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("no space for the way back."));
        clean();
        PackageQueue.writeJson(PackageQueue.running(), trace("all-1", kept));
        watch(m, x -> new JSONObject().put("success", false).put("error", "another job holds the turn"));
        check("one that cannot start only now: it still waits, and what is left is kept", state().equals("waiting") && Files.exists(JobResume.file())
                && !JobResume.left().isEmpty() && String.valueOf(RunningWork.first()).contains("(all-1)"));
        JobResume.forget();
        check("  with nothing left, no restart of the server waits for it", JobResume.left().isEmpty() && RunningWork.first() == null);
        PackageQueue.writeJson(PackageQueue.running(), trace("all-1", kept));
        check("  and one waits for a job just interrupted, before the panel has looked at it", String.valueOf(RunningWork.first()).contains("(all-1)"));
        PackageQueue.writeJson(PackageQueue.running(), trace("all-1", kept).put("startedUtc", java.time.Instant.now().minusSeconds(7 * 3600).toString()));
        check("    not for ever: after six hours the restart is often the cure", RunningWork.first() == null);
        PackageQueue.deleteRunning();
        JobSnapshot.services = () -> List.of();
        JSONObject left = asked.get(0);
        left.put("services", new JSONObject());
        JobResume.ended(left, true, "");
        check("ended well: something to read, nothing to do", state().equals("done") && InterruptedJobNotice.completed(InterruptedJobNotice.notice())
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("nothing to do"));
        JobResume.ended(left.put("services", new JSONObject().put("nginx", true)), true, "");
        check("ended well with a service that ran at the start and does not now: to do, and it is named", state().equals("failed")
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("nginx is not running"));
        JobResume.inventory = () -> new TreeMap<>(Map.of("pkg", "2.9"));
        JobResume.ended(new JSONObject(left.toString()).put("services", new JSONObject()).put("targets", new JSONObject().put("nginx", "1.29")), true, "");
        check("ended well with a package missing that was there at the start: to do, and it is named", state().equals("failed")
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("nginx is missing"));
        JobResume.ended(left, false, "the plan changed.");
        check("ended badly: to do, with the reason", !InterruptedJobNotice.completed(InterruptedJobNotice.notice())
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("the plan changed. Once that is solved, press"));

        System.out.println("== 3. When it does not go on ==");
        clean();
        asked.clear();
        PackageQueue.writeJson(PackageQueue.running(), trace("all-3", JobResume.of(STEPS, new JSONObject(), 1)));
        check("interrupted a second time: not by itself, and the notice says it", watch(m, starts).isEmpty() && asked.isEmpty() && state().equals("twice")
                && PackageQueue.runningRecord().isEmpty() && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("does not try again by itself"));
        clean();
        booted[0] = "packages-before-2026-12-22";
        PackageQueue.writeJson(PackageQueue.running(), trace("all-4", kept));
        check("the server went back to another boot environment: not resumed, and no notice for who went back on purpose", watch(m, starts).isEmpty() && asked.isEmpty()
                && InterruptedJobNotice.notice().isEmpty() && PackageQueue.runningRecord().isEmpty()
                && !Files.exists(JobResume.file()));
        booted[0] = "default";
        clean();
        PackageQueue.writeJson(PackageQueue.running(), trace("guided-1", null));
        check("a job with nothing to go on with: only the recovery, no notice", watch(m, starts).isEmpty() && asked.isEmpty()
                && InterruptedJobNotice.notice().isEmpty() && PackageQueue.runningRecord().isEmpty());

        System.out.println("== 4. Not lost, not repeated ==");
        clean();
        PackageQueue.writeJson(PackageQueue.running(), trace("all-5", kept));
        check("the turn is another's at that moment: kept for the next round", watch(m, x -> new JSONObject().put("success", false)).isEmpty()
                && Files.exists(JobResume.file()) && state().equals("waiting"));
        check("  then it goes on", !JobResume.once(starts).isEmpty() && !Files.exists(JobResume.file()));
        clean();
        PackageQueue.writeJson(PackageQueue.running(), trace("all-6", kept));
        check("a step that is no longer possible: said, not tried at every round", watch(m, x -> new JSONObject().put("success", false).put("never", true)
                .put("error", "PHP 8.2 has no jail here.")).isEmpty() && !Files.exists(JobResume.file()) && state().equals("failed")
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("PHP 8.2 has no jail here."));
        clean();
        Files.writeString(JobResume.file(), "{ broken");
        check("a file that cannot be read is removed", JobResume.once(starts).isEmpty() && !Files.exists(JobResume.file()));
        clean();
        PackageQueue.writeJson(PackageQueue.running(), trace("all-9", new JSONObject(kept.toString()).put("language", "it")));
        String[] spoken = {""};
        watch(m, x -> { spoken[0] = I18n.current(); return new JSONObject().put("success", false); });
        check("what goes on speaks the language of who started it", spoken[0].equals("it") && I18n.current().equals("en"));
        asked.clear();
        PackageQueue.take("other-1", "another job");
        PackageQueue.deleteRunning();      // its trace could not be written: the turn alone says it
        check("not while another job holds the turn", JobResume.once(starts).isEmpty() && asked.isEmpty() && Files.exists(JobResume.file()));
        PackageQueue.release("other-1");
        check("  then it goes on", !JobResume.once(starts).isEmpty() && asked.size() == 1);

        clean();
        // Each run its own number: two runs of this test at once must not see each other's.
        String number = String.valueOf(100_000 + ProcessHandle.current().pid());
        int[] rounds = {0};
        PackageJobWatch.watchSeconds = 86_400;      // its rounds are the ones asked here
        PackageJobWatch.start(() -> "", () -> { rounds[0]++; return "gone on"; });
        ServerStart.going = () -> false;
        String pattern = PackageJobWatch.installers;
        PackageJobWatch.installers = "sleep " + number;
        Process outlives = new ProcessBuilder("sleep", number).start();
        for (int i = 0; i < 50 && PackageJobWatch.installing().isEmpty(); i++) Thread.sleep(100);
        check("a freebsd-update that outlived the panel still installs: nothing goes on meanwhile", !PackageJobWatch.installing().isEmpty()
                && !PackageJobWatch.watchOnce().contains("gone on") && rounds[0] == 0);
        outlives.destroyForcibly().waitFor();
        RestartLock.reader = now -> new RestartLock.State(true, now + 60_000, true);
        RestartLock.forget();
        PackageQueue.writeJson(PackageQueue.running(), trace("guided-2", null).put("inventory", new JSONObject()).put("services", new JSONObject()));
        check("  nor with a restart of the server scheduled: it would be cut once more", !PackageJobWatch.watchOnce().contains("gone on") && rounds[0] == 0);
        check("    and the interrupted job is completed after it, not before", !PackageQueue.runningRecord().isEmpty());
        PackageQueue.deleteRunning();
        RestartLock.reader = now -> RestartLock.State.UNKNOWN;
        RestartLock.forget();
        check("  nor when nobody can say whether one is", !PackageJobWatch.watchOnce().contains("gone on") && rounds[0] == 0);
        int[] times = {0};
        RestartLock.ttlMs = 0;
        RestartLock.reader = now -> times[0]++ == 0 ? RestartLock.State.NONE : new RestartLock.State(true, now + 60_000, true);
        check("  nor when it was scheduled while the interrupted job was being completed", !PackageJobWatch.watchOnce().contains("gone on") && rounds[0] == 0 && times[0] == 2);
        RestartLock.reader = now -> RestartLock.State.NONE;
        RestartLock.forget();
        ServerStart.going = () -> true;
        PackageQueue.writeJson(PackageQueue.running(), trace("guided-3", null).put("inventory", new JSONObject()).put("services", new JSONObject()));
        check("  nor while the server still starts its services: one not running yet has not fallen", !PackageJobWatch.watchOnce().contains("gone on")
                && rounds[0] == 0 && !PackageQueue.runningRecord().isEmpty());
        PackageQueue.deleteRunning();
        ServerStart.going = () -> false;
        check("  once it has ended, it goes on", PackageJobWatch.watchOnce().contains("gone on") && rounds[0] == 1);
        // As ps wrote them on the server two minutes after its start (23/12/2026), and once it had ended.
        String rc = "    1 Is+  /bin/sh -o verify /etc/rc autoboot\n   18 I+   /bin/sh -o verify /etc/rc autoboot\n87319 S    /usr/local/sbin/clamd\n";
        java.time.Duration two = java.time.Duration.ofMinutes(2);
        check("the server still starts its services: rc is at work", ServerStart.going(rc, two));
        check("  what a script left in the background is not the start", !ServerStart.going("    1 I    /bin/sh -o verify /etc/rc autoboot\n    1 Ss   /usr/sbin/cron -s\n", two));
        check("  nor what only names it, nor the start of a jail", !ServerStart.going("    1 Is   vi /etc/rc\n  700 Is   /bin/sh /etc/rc autoboot\n    1 Is   /bin/sh /etc/rc\n", two));
        check("  a start that never ends is not waited for ever", !ServerStart.going(rc, java.time.Duration.ofMinutes(16)) && !ServerStart.going(rc, null));
        java.time.Instant at = java.time.Instant.ofEpochSecond(1_794_062_283);
        check("  how long it has been up, from kern.boottime", two.equals(ServerStart.sinceBoot("{ sec = 1794062163, usec = 48178 } Sat Nov  7 15:36:03 2026", at))
                && ServerStart.sinceBoot("", at) == null);
        PackageJobWatch.installers = pattern;
        java.util.regex.Pattern whole = java.util.regex.Pattern.compile(pattern);
        check("  what installs: pkg by name and by path, the server's or a jail's, and freebsd-update", List.of("pkg upgrade -y -U", "/usr/sbin/pkg -j daemoxcp_php85 upgrade -y",
                "/usr/local/sbin/pkg-static add x", "/bin/sh /usr/sbin/freebsd-update -j x install").stream().allMatch(c -> whole.matcher(c).matches())
                && List.of("vi pkg notes", "/home/someone/pkg upgrade", "pkgsearch x").stream().noneMatch(c -> whole.matcher(c).matches()));

        System.out.println("== 5. The notice ==");
        clean();
        InterruptedJobNotice.recordResume(trace("old-1", null), "done", "");
        PackageQueue.writeJson(PackageQueue.running(), trace("all-7", kept));
        watch(m, starts);
        JSONObject n = InterruptedJobNotice.notice();
        check("another job's notice, not closed, is kept inside the new one", n.optString("turnId").equals("all-7") && n.getJSONObject("earlier").optString("turnId").equals("old-1"));
        clean();
        InterruptedJobNotice.recordJail(trace("jail-1", null), new JSONObject().put("version", "8.4").put("ok", true).put("why", ""));
        check("a jail put back: said, nothing to do", InterruptedJobNotice.completed(InterruptedJobNotice.notice())
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("The jail of PHP 8.4, caught in the middle of its update, was put back"));
        InterruptedJobNotice.recordJail(trace("jail-1", null), new JSONObject().put("version", "8.4").put("ok", false).put("why", "no snapshot"));
        check("  not put back: to do, with the reason", !InterruptedJobNotice.completed(InterruptedJobNotice.notice())
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("could not be put back as it was before it: no snapshot"));

        clean();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
