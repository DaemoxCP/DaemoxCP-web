package org.daemoxcp.web.system;

import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A package job that died halfway is completed by the panel (InterruptedJobRecovery, UPDATES-LIKE-MAIL.md stage 1b,
 * from DaemoxCP Mail), with a fake system:
 *
 *  1. the package turn leaves its trace: written when a job takes it, with packages and services as they were, removed
 *     when it is released; the relock (takeForLocks) leaves none;
 *  2. what is changed, and what to do with a service: restart if it still runs on the old files, start if it was on
 *     and fell, only check if it already started after the change, nothing if it was off and still is;
 *  3. the completion: services restarted with their configuration tested first and a new pid, a service that falls
 *     started again, files that do not match reinstalled; every fault (configuration refused, same pid, not running
 *     after, files still broken) said in the notice; a notice created for a job that had unlocked nothing;
 *  4. when it waits and when it does nothing: a job of a live process, the list still on disk, pkg still working;
 *     otherwise it takes the turn, completes and removes the trace;
 *  5. the interruption's notice: recorded once per job, marked when the packages are locked again, not closed while
 *     packages are still unlocked, then closed.
 *
 * Usage:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.InterruptedJobRecoveryTest
 */
public class InterruptedJobRecoveryTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Shell.Result result(int code, String out) { return new Shell.Result(code, out, false, List.of()); }

    /** A fake machine: packages, services with pids and start times, and the faults to plant. */
    static final class Fake implements InterruptedJobRecovery.Machine {
        long now = 2_000_000;
        boolean installing;
        Map<String, String> inventory = new TreeMap<>();
        Map<String, Long> installed = new TreeMap<>();
        Map<String, List<String>> servicesOf = new TreeMap<>();
        Map<String, Boolean> running = new TreeMap<>();
        Map<String, Integer> pid = new TreeMap<>();
        Map<String, Long> started = new TreeMap<>();
        java.util.Set<String> configRefused = new java.util.TreeSet<>(), samePid = new java.util.TreeSet<>(),
                cannotStart = new java.util.TreeSet<>(), broken = new java.util.TreeSet<>(), stillBroken = new java.util.TreeSet<>();
        String reinstallError;
        /** What the catalogue holds for a package that is not installed: a reinstallation brings it. */
        Map<String, String> catalogue = new TreeMap<>();
        List<String> protectedAgain = new ArrayList<>();
        List<String> restarted = new ArrayList<>(), startedAgain = new ArrayList<>(), reinstalled = new ArrayList<>();
        int pids = 100;

        void service(String name, boolean on, long since) {
            running.put(name, on);
            if (on) { pid.put(name, ++pids); started.put(name, since); }
        }

        @Override public long now() { return now; }
        @Override public boolean installing() { return installing; }
        @Override public Map<String, String> inventory() { return new TreeMap<>(inventory); }
        @Override public Map<String, Long> installTimes(Collection<String> names) {
            Map<String, Long> m = new LinkedHashMap<>();
            for (String n : names) if (installed.containsKey(n)) m.put(n, installed.get(n));
            return m;
        }
        @Override public Map<String, Long> installTimesAll() { return new TreeMap<>(installed); }
        @Override public List<String> servicesOf(String pkg) { return servicesOf.getOrDefault(pkg, List.of()); }
        @Override public Map<String, Boolean> servicesState() { return new TreeMap<>(running); }
        @Override public String pid(String service) { return running.getOrDefault(service, false) ? String.valueOf(pid.get(service)) : ""; }
        @Override public long processStart(String p) {
            for (Map.Entry<String, Integer> e : pid.entrySet())
                if (String.valueOf(e.getValue()).equals(p)) return started.getOrDefault(e.getKey(), -1L);
            return -1;
        }
        @Override public Shell.Result configTest(String service) {
            return configRefused.contains(service) ? result(1, "syntax error") : result(0, "");
        }
        @Override public boolean restart(String s) {
            restarted.add(s);
            if (cannotStart.contains(s)) { running.put(s, false); return false; }
            if (!samePid.contains(s)) pid.put(s, ++pids);
            started.put(s, now);
            if (slow.contains(s)) running.put(s, false);
            return true;
        }
        @Override public boolean start(String s) {
            startedAgain.add(s);
            if (cannotStart.contains(s)) return false;
            running.put(s, true);
            pid.put(s, ++pids);
            started.put(s, now);
            return true;
        }
        @Override public boolean running(String s) { return running.getOrDefault(s, false); }
        /** Up only once it is given its time: MySQL updating its data at its first start with a new version. */
        java.util.Set<String> slow = new java.util.TreeSet<>(), starting = new java.util.TreeSet<>();
        @Override public boolean cameUp(String s) {
            if (slow.remove(s)) running.put(s, true);
            return running(s);
        }
        @Override public boolean starting(String s) { return starting.contains(s); }
        @Override public List<String> checksumFailures(Collection<String> pkgs) {
            List<String> out = new ArrayList<>();
            for (String p : pkgs) if (broken.contains(p)) out.add(p);
            return out;
        }
        @Override public String reinstall(List<String> pkgs) {
            reinstalled.addAll(pkgs);
            if (reinstallError != null) return reinstallError;
            for (String p : pkgs) if (!stillBroken.contains(p)) broken.remove(p);
            for (String p : pkgs) if (!inventory.containsKey(p) && catalogue.containsKey(p)) { inventory.put(p, catalogue.get(p)); installed.put(p, now); }
            return null;
        }
        @Override public void protect(String pkg) { protectedAgain.add(pkg); }
    }

    static Path dir;

    /** A trace of a job of a dead process: the inventory and the services at its start. */
    static JSONObject trace(String id, Map<String, String> inventory, Map<String, Boolean> services) throws Exception {
        Process p = new ProcessBuilder("true").start();
        p.waitFor();
        JSONObject inv = new JSONObject(), svc = new JSONObject();
        inventory.forEach(inv::put);
        services.forEach(svc::put);
        return new JSONObject().put("id", id).put("description", "guided update of nginx-probe")
                .put("startedUtc", "2026-11-08T10:00:00Z").put("startedEpoch", 1_000_000).put("pid", p.pid())
                .put("inventory", inv).put("services", svc);
    }

    static void writeTrace(JSONObject t) throws Exception {
        Files.writeString(PackageQueue.running(), t.toString(2));
    }

    static void clean() throws Exception {
        Files.deleteIfExists(PackageQueue.running());
        Files.deleteIfExists(InterruptedJobNotice.notice);
        Files.deleteIfExists(PackageQueue.list);
    }

    /** A machine where the job upgraded nginx-probe 1.0 -> 1.1 (installed at 1_500_000) and nginx runs since 1_200_000. */
    static Fake upgradedNginx() {
        Fake f = new Fake();
        f.inventory.put("nginx-probe", "1.1");
        f.inventory.put("php84", "8.4.1");
        f.installed.put("nginx-probe", 1_500_000L);
        f.servicesOf.put("nginx-probe", List.of("nginx"));
        f.service("nginx", true, 1_200_000);
        f.service("php_fpm", true, 1_200_000);
        f.service("kafka", false, 0);
        return f;
    }

    static Map<String, String> before() { return Map.of("nginx-probe", "1.0", "php84", "8.4.1"); }
    static Map<String, Boolean> servicesBefore() { return Map.of("nginx", true, "php_fpm", true, "kafka", false); }

    public static void main(String[] args) throws Exception {
        dir = Files.createTempDirectory("interrupted-recovery");
        PackageQueue.list = dir.resolve("locks");
        PackageQueue.turnLock = dir.resolve("package-turn.lock");
        InterruptedJobNotice.notice = dir.resolve("interrupted.json");
        I18n.setProcessLanguage("en");

        System.out.println("== 1. The trace of the turn");
        PackageQueue.snapshot = () -> new JSONObject().put("inventory", new JSONObject().put("a", "1"))
                .put("services", new JSONObject().put("nginx", true));
        check("a job takes the turn", PackageQueue.take("job-1", "a test job") == null);
        JSONObject rec = PackageQueue.runningRecord();
        check("its trace is written: who, from which process, packages and services " + rec.keySet(),
                "job-1".equals(rec.optString("id")) && rec.optLong("pid") == ProcessHandle.current().pid()
                        && "1".equals(rec.getJSONObject("inventory").optString("a")) && rec.getJSONObject("services").optBoolean("nginx"));
        check("it sits next to the turn's lock (tests that move the lock move it too)",
                PackageQueue.running().getParent().equals(dir));
        PackageQueue.release("job-1");
        check("released: the trace is gone", !Files.exists(PackageQueue.running()));
        check("the relock takes the turn without leaving a trace",
                PackageQueue.takeForLocks("relock", "relock") == null && !Files.exists(PackageQueue.running()));
        PackageQueue.release("relock");

        System.out.println("== 2. Decisions");
        Map<String, String[]> ch = InterruptedJobRecovery.changes(
                Map.of("a", "1", "b", "1", "c", "1"), Map.of("a", "2", "c", "1", "d", "1"));
        check("changes: upgraded, removed, installed, and the unchanged left out",
                ch.size() == 3 && ch.get("a")[1].equals("2") && ch.get("b")[1].isEmpty() && ch.get("d")[0].isEmpty() && !ch.containsKey("c"));
        check("running on the old files: restart", InterruptedJobRecovery.decide(true, true, 100, 200) == InterruptedJobRecovery.Action.RESTART);
        check("running, start time unknown: restart (the safe side)", InterruptedJobRecovery.decide(true, true, -1, 200) == InterruptedJobRecovery.Action.RESTART);
        check("already started after the change (a reboot): only check", InterruptedJobRecovery.decide(true, true, 300, 200) == InterruptedJobRecovery.Action.CHECK);
        check("on at the start, off now: start", InterruptedJobRecovery.decide(true, false, -1, 200) == InterruptedJobRecovery.Action.START);
        check("off at the start and now: nothing", InterruptedJobRecovery.decide(false, false, -1, 200) == null);

        System.out.println("== 2c. The unprotected packages: of a job at work, or of one that was interrupted");
        clean();
        check("a job at work unprotects nginx-probe", PackageQueue.take("list-1", "guided update of nginx-probe") == null
                && PackageQueue.writeState(List.of("nginx-probe")) == null);
        check("  nobody is told that something was interrupted", PackageQueue.listAtWork() && !InterruptedJobNotice.status().has("stillUnprotected"));
        PackageQueue.release("list-1");
        check("  the job gone and its list still there: said", !PackageQueue.listAtWork()
                && InterruptedJobNotice.status().getJSONArray("stillUnprotected").toList().equals(List.of("nginx-probe")));
        Path record = PackageQueue.jobRecordPath();
        JSONObject wrote = PackageQueue.jobRecord();
        check("  the list's record says when its job began, to know its pid again after a restart",
                Math.abs(wrote.optLong("startedEpoch") - System.currentTimeMillis() / 1000) < 600);
        long init = 1;
        Files.writeString(record, wrote.put("pid", init).toString());
        check("  written by another panel still at work: not said", PackageQueue.listAtWork());
        Files.writeString(record, wrote.put("startedEpoch", 1000).toString());
        check("  its pid now another program's (the server restarted): said", !PackageQueue.listAtWork());
        PackageQueue.clearState();

        System.out.println("== 3. The completion");
        clean();
        Fake f = upgradedNginx();
        JSONObject r = InterruptedJobRecovery.complete(f, trace("guid-1", before(), servicesBefore()));
        JSONObject n = InterruptedJobNotice.notice();
        check("nginx, which still ran on the old files, restarted; php_fpm (not concerned) not touched",
                f.restarted.equals(List.of("nginx")));
        check("verified: ok, nothing to do, and the notice is created for a job that unlocked nothing",
                r.optBoolean("ok") && InterruptedJobNotice.completed(n));
        String text = InterruptedJobNotice.text(n);
        check("the notice says what changed and what was done: " + text,
                text.contains("nginx-probe 1.0 -> 1.1") && text.contains("nginx restarted (pid 101 -> ")
                        && text.contains("nothing to do"));
        check("the page shows it as completed", InterruptedJobNotice.status().getJSONObject("notice").optBoolean("completed"));

        clean();
        f = upgradedNginx();
        f.started.put("nginx", 1_600_000L);         // started after the package: the machine rebooted
        r = InterruptedJobRecovery.complete(f, trace("guid-2", before(), servicesBefore()));
        check("a service already on the new files is only checked, not restarted",
                f.restarted.isEmpty() && r.optBoolean("ok") && r.getJSONArray("services").getJSONObject(0).optString("action").equals("check"));

        clean();
        f = upgradedNginx();
        f.configRefused.add("nginx");
        r = InterruptedJobRecovery.complete(f, trace("guid-3", before(), servicesBefore()));
        check("a configuration refused: not restarted (it would stop), and said",
                f.restarted.isEmpty() && !r.optBoolean("ok") && r.getJSONArray("problems").toString().contains("does not accept its configuration")
                        && !InterruptedJobNotice.completed(InterruptedJobNotice.notice()));

        clean();
        f = upgradedNginx();
        f.samePid.add("nginx");
        r = InterruptedJobRecovery.complete(f, trace("guid-4", before(), servicesBefore()));
        check("the same pid after the restart: said", !r.optBoolean("ok") && r.getJSONArray("problems").toString().contains("same process"));

        clean();
        f = upgradedNginx();
        f.cannotStart.add("nginx");
        r = InterruptedJobRecovery.complete(f, trace("guid-5", before(), servicesBefore()));
        check("a service that does not come back: said", !r.optBoolean("ok") && r.getJSONArray("problems").toString().contains("nginx is not running"));

        clean();
        f = upgradedNginx();
        f.running.put("php_fpm", false);             // fell during the job
        r = InterruptedJobRecovery.complete(f, trace("guid-6", before(), servicesBefore()));
        check("a service on at the start and off now is started again", f.startedAgain.equals(List.of("php_fpm")) && r.optBoolean("ok"));
        check("kafka, off at the start, stays off", !f.startedAgain.contains("kafka") && !f.restarted.contains("kafka"));

        System.out.println("\n== A service that takes a while to start ==");
        // MySQL 8.4.11 -> 8.4.13 on the VM: "not running" for 24 seconds after the restart, while it updates its data.
        int[] asked = {0};
        check("up at the third look: it is up (asked 3 times)", PackageServices.waitUp(() -> ++asked[0] >= 3, () -> false, 5, 5, 50) && asked[0] == 3);
        long t0 = System.currentTimeMillis();
        check("down, with no sign of starting: no, after the short time", !PackageServices.waitUp(() -> false, () -> false, 1, 60, 100)
                && System.currentTimeMillis() - t0 < 4000);
        int[] looks = {0};
        check("starting: waited for past the short time", PackageServices.waitUp(() -> ++looks[0] >= 4, () -> true, 0, 60, 50) && looks[0] == 4);
        long t1 = System.currentTimeMillis();
        check("starting for ever: no, after the long time", !PackageServices.waitUp(() -> false, () -> true, 0, 1, 100)
                && System.currentTimeMillis() - t1 < 4000);
        int[] single = {0};
        check("only a look, for one that is down: asked once", !PackageServices.waitUp(() -> { single[0]++; return false; }, () -> false, 0, 60, 50) && single[0] == 1);
        check("MySQL's programs are starting while they are young: one at work for longer is not waited for",
                PackageServices.young("  700\n   12\n", 600) && !PackageServices.young("  700\n 86400\n", 600) && !PackageServices.young("", 600) && !PackageServices.young(null, 600));
        java.util.function.Supplier<List<String>> wereServices = JobSnapshot.services;
        java.util.function.Predicate<String> wasCameUp = JobSnapshot.cameUp;
        List<String> waitedFor = new ArrayList<>();
        JobSnapshot.services = () -> List.of();
        JobSnapshot.cameUp = s -> { waitedFor.add(s); return true; };
        check("a service that ran before and is not there now has fallen, one that did not run has not", JobSnapshot.fallen(new java.util.TreeMap<>(Map.of("nginx", true, "kafka", false))).equals(List.of("nginx"))
                && waitedFor.isEmpty());
        JobSnapshot.services = wereServices;
        JobSnapshot.cameUp = wasCameUp;

        System.out.println("\n== The completion, again ==");
        clean();
        f = upgradedNginx();
        f.slow.add("nginx");
        r = InterruptedJobRecovery.complete(f, trace("guid-12", before(), servicesBefore()));
        check("a service that takes its time to start is waited for, not said stopped", r.optBoolean("ok") && f.restarted.contains("nginx"));

        clean();
        f = upgradedNginx();
        f.running.put("php_fpm", false);
        f.starting.add("php_fpm");
        r = InterruptedJobRecovery.complete(f, trace("guid-13", before(), servicesBefore()));
        check("a service whose program is at work already is not started a second time, and it is said",
                f.startedAgain.isEmpty() && !r.optBoolean("ok") && r.getJSONArray("problems").toString().contains("php_fpm is not running"));

        clean();
        f = upgradedNginx();
        f.broken.add("nginx-probe");
        r = InterruptedJobRecovery.complete(f, trace("guid-7", before(), servicesBefore()));
        check("files that do not match are reinstalled, then checked again: ok",
                f.reinstalled.equals(List.of("nginx-probe")) && r.optBoolean("ok") && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("Reinstalled"));
        clean();
        f = upgradedNginx();
        f.inventory.put("oldlib", "2.0");
        f.installed.put("oldlib", 1_400_000L);
        f.inventory.put("glib", "2.2");
        f.installed.put("glib", 1_499_000L);
        f.inventory.put("libz", "1.4");
        f.installed.put("libz", 1_499_995L);
        Map<String, String> four = new TreeMap<>(before());
        four.putAll(Map.of("oldlib", "1.0", "glib", "2.1", "libz", "1.3"));
        r = InterruptedJobRecovery.complete(f, trace("guid-21", four, servicesBefore()));
        check("cut right after the last package's files: it, those of the last seconds and the one before are installed again, no other (" + f.reinstalled + ")",
                f.reinstalled.equals(List.of("glib", "libz", "nginx-probe")) && r.optBoolean("ok"));
        check("  and the notice says why", InterruptedJobNotice.text(InterruptedJobNotice.notice())
                .contains("their installation may not have finished: glib libz nginx-probe.") && !InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("Reinstalled"));
        clean();
        f = upgradedNginx();
        f.reinstallError = "pkg install -f exit 1";
        r = InterruptedJobRecovery.complete(f, trace("guid-22", before(), servicesBefore()));
        check("  it cannot be done: to do, with the command", !r.optBoolean("ok") && r.getJSONArray("problems").toString().contains("pkg install -f nginx-probe"));
        check("the Java the panel runs on is left to its own update; nothing installed, nothing to do",
                InterruptedJobRecovery.lastInstalled(Map.of("openjdk25", 900L, "libX11", 895L, "zip", 100L)).equals(List.of("libX11", "zip"))
                        && InterruptedJobRecovery.lastInstalled(Map.of()).isEmpty());

        clean();
        f = upgradedNginx();
        f.broken.add("nginx-probe");
        f.stillBroken.add("nginx-probe");
        r = InterruptedJobRecovery.complete(f, trace("guid-8", before(), servicesBefore()));
        check("still broken after the reinstallation: said", !r.optBoolean("ok") && r.getJSONArray("problems").toString().contains("still do not match"));

        clean();
        f = upgradedNginx();
        f.installed.put("php84", 1_400_000L);      // installed again by the job, at the same version
        f.servicesOf.put("php84", List.of("php_fpm"));
        r = InterruptedJobRecovery.complete(f, trace("guid-11", before(), servicesBefore()));
        check("a package installed again at the same version after the job started counts as changed: its service restarted",
                f.restarted.containsAll(List.of("nginx", "php_fpm")) && r.optBoolean("ok"));
        check("  and the notice says it was installed again, not \"8.4.1 -> 8.4.1\": " + InterruptedJobNotice.text(InterruptedJobNotice.notice()),
                InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("php84 8.4.1 (installed again")
                        && !InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("8.4.1 -> 8.4.1"));
        clean();
        f = upgradedNginx();
        f.installed.put("php84", 900_000L);        // installed before the job: not its doing
        f.servicesOf.put("php84", List.of("php_fpm"));
        r = InterruptedJobRecovery.complete(f, trace("guid-12", before(), servicesBefore()));
        check("one installed before the job started, at the same version, is not counted",
                f.restarted.equals(List.of("nginx")) && r.getJSONArray("changed").length() == 1);

        clean();
        f = upgradedNginx();
        f.inventory.put("nginx-probe", "1.0");
        f.installed.put("nginx-probe", 900_000L);  // as before the job: it touched nothing
        r = InterruptedJobRecovery.complete(f, trace("guid-10", before(), servicesBefore()));
        check("stopped before changing anything: nothing done, no notice", r == null && f.restarted.isEmpty() && InterruptedJobNotice.notice().isEmpty());

        System.out.println("== 4. When it waits");
        clean();
        // The live job's turn first (with a trace on disk no real job takes it: case 4b), then its trace.
        PackageQueue.take("guid-11-live", "a live job of this process");
        writeTrace(trace("guid-11", before(), servicesBefore()).put("pid", ProcessHandle.current().pid()));
        f = upgradedNginx();
        check("a job of this process still running: nothing", InterruptedJobRecovery.completeIfInterrupted(f).isEmpty() && f.restarted.isEmpty());
        PackageQueue.release("guid-11-live");

        clean();
        Process live = new ProcessBuilder("sleep", "30").start();
        Thread.sleep(1100);     // its trace written after it started, as a job's is
        writeTrace(trace("guid-12", before(), servicesBefore()).put("pid", live.pid()).put("startedEpoch", System.currentTimeMillis() / 1000));
        f = upgradedNginx();
        check("a job of another live process: nothing", InterruptedJobRecovery.completeIfInterrupted(f).isEmpty() && Files.exists(PackageQueue.running()));
        // After a restart of the server the dead job's pid can be another process's, started after the trace: not the
        // writer, the job is completed (otherwise it would stay "running" for ever).
        writeTrace(trace("guid-13", before(), servicesBefore()).put("pid", live.pid()).put("startedEpoch", System.currentTimeMillis() / 1000 - 3600));
        f = upgradedNginx();
        String reused = InterruptedJobRecovery.completeIfInterrupted(f);
        check("its pid used again by a process started after the trace: completed (" + reused + ")",
                reused.contains("all verified") && !Files.exists(PackageQueue.running()));
        live.destroy();

        clean();
        writeTrace(trace("guid-14", before(), servicesBefore()));
        Files.writeString(PackageQueue.list, "nginx-probe\n");
        f = upgradedNginx();
        check("the list of unlocked packages still on disk: it waits", InterruptedJobRecovery.completeIfInterrupted(f).isEmpty()
                && Files.exists(PackageQueue.running()) && f.restarted.isEmpty());
        Files.delete(PackageQueue.list);
        f.installing = true;
        check("pkg still working: it waits", InterruptedJobRecovery.completeIfInterrupted(f).isEmpty() && Files.exists(PackageQueue.running()));
        f.installing = false;
        String done = InterruptedJobRecovery.completeIfInterrupted(f);
        check("then it completes, removes the trace and gives the turn back (" + done + ")",
                done.contains("all verified") && !Files.exists(PackageQueue.running()) && PackageQueue.holder() == null
                        && f.restarted.equals(List.of("nginx")));

        System.out.println("== 4a. Put in order by the installation, where no panel is on (PackageJobWatch.putInOrder)");
        clean();
        f = upgradedNginx();
        check("nothing left halfway: nothing done", !PackageJobWatch.leftHalfway() && PackageJobWatch.putInOrder(() -> "RELOCKED ", f, 1).isEmpty());
        writeTrace(trace("guid-14a", before(), servicesBefore()));
        Files.writeString(PackageQueue.list, "nginx-probe\n");
        check("a list and a trace of a dead job: both are said", PackageJobWatch.leftHalfway());
        int[] times = {0};
        String ordered = PackageJobWatch.putInOrder(() -> {
            // The first time pkg does not lock one of them: the list stays, and it is tried again.
            if (++times[0] < 2) return "not yet ";
            try { Files.delete(PackageQueue.list); } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            return "RELOCKED ";
        }, f, 1);
        check("  the packages protected again, then the job completed (" + ordered + ")", times[0] == 2 && ordered.startsWith("not yet RELOCKED ")
                && ordered.contains("all verified") && !Files.exists(PackageQueue.running()) && f.restarted.equals(List.of("nginx")));
        check("  and a new job takes the turn", PackageQueue.take("guid-14b", "fail2ban") == null);
        PackageQueue.release("guid-14b");
        Files.writeString(PackageQueue.list, "nginx-probe\n");
        times[0] = 0;
        PackageJobWatch.putInOrder(() -> { times[0]++; return ""; }, upgradedNginx(), 1);
        check("one that never succeeds does not go on for ever", times[0] == 24 && Files.exists(PackageQueue.list));
        Files.delete(PackageQueue.list);

        System.out.println("== 4b. No real job over the trace of a dead one");
        clean();
        writeTrace(trace("guid-15", before(), servicesBefore()));
        String notTaken = PackageQueue.take("catalog-1", "catalog refresh");
        check("a real job does not take the turn while the dead job waits to be completed, and says so (" + notTaken + ")",
                notTaken != null && notTaken.equals(I18n.tr("server.turn.interruptedPending")) && PackageQueue.holder() == null);
        check("  the dead job's trace is still the dead job's", "guid-15".equals(PackageQueue.runningRecord().optString("id")));
        check("  the locks can still be put back meanwhile", PackageQueue.takeForLocks("relock-6", "relock") == null
                && "guid-15".equals(PackageQueue.runningRecord().optString("id")));
        PackageQueue.release("relock-6");
        check("  released, the trace stays", "guid-15".equals(PackageQueue.runningRecord().optString("id")));
        f = upgradedNginx();
        String completed6 = InterruptedJobRecovery.completeIfInterrupted(f);
        check("  the recovery completes it (" + completed6 + "), then a real job takes the turn",
                completed6.contains("all verified") && PackageQueue.take("catalog-2", "catalog refresh") == null);
        PackageQueue.release("catalog-2");
        check("  and its own trace goes with it", !Files.exists(PackageQueue.running()));

        System.out.println("== 5. The interruption's notice");
        clean();
        JSONObject job = new JSONObject().put("turnId", "guid-20").put("description", "guided update of nginx-probe")
                .put("startedUtc", "2026-12-21T01:00:00Z");
        InterruptedJobNotice.recordOnce(job, List.of("nginx-probe"));
        InterruptedJobNotice.recordOnce(job, List.of("nginx-probe"));
        JSONObject once = InterruptedJobNotice.notice();
        check("recorded once per job, not piled up as its own earlier", "guid-20".equals(once.optString("turnId")) && !once.has("earlier"));
        check("  only for root (0600)", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(InterruptedJobNotice.notice)).equals("rw-------"));
        check("  its text: not locked again yet, the packages to check", InterruptedJobNotice.text(once).contains("NOT protected again yet")
                && InterruptedJobNotice.text(once).contains("pkg check -s nginx-probe"));
        Files.writeString(PackageQueue.list, "nginx-probe\n");
        JSONObject refused = InterruptedJobNotice.dismiss();
        check("not closed while packages are still unlocked", !refused.optBoolean("success") && Files.exists(InterruptedJobNotice.notice)
                && InterruptedJobNotice.status().getJSONArray("stillUnprotected").toList().equals(List.of("nginx-probe")));
        Files.delete(PackageQueue.list);
        InterruptedJobNotice.markRelocked();
        check("marked when locked again", InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("were protected again on"));
        InterruptedJobNotice.recordOnce(job.put("turnId", "guid-21"), List.of("php84"));
        check("another job: the one before kept inside it", InterruptedJobNotice.notice().getJSONObject("earlier").optString("turnId").equals("guid-20"));
        for (int k = 22; k < 30; k++) InterruptedJobNotice.recordOnce(job.put("turnId", "guid-" + k), List.of("php84"));
        int depth = 0;
        for (JSONObject at = InterruptedJobNotice.notice(); at != null; at = at.optJSONObject("earlier")) depth++;
        check("ten interruptions nobody closed: the five newest kept (" + depth + ")", depth == InterruptedJobNotice.KEPT
                && InterruptedJobNotice.notice().optString("turnId").equals("guid-29"));
        check("then closed", InterruptedJobNotice.dismiss().optBoolean("success") && InterruptedJobNotice.notice().isEmpty());

        System.out.println("== A package missing in the middle ==");
        clean();
        Fake gone = new Fake();
        gone.inventory.putAll(Map.of("php84", "8.4.28"));
        gone.catalogue.putAll(Map.of("nginx", "1.30.9", "zip", "3.1", "newlib", "1.0"));
        gone.servicesOf.put("nginx", List.of("nginx"));
        gone.service("nginx", false, 0);
        JSONObject caught = trace("all-40", Map.of("nginx", "1.30.5", "php84", "8.4.26", "oldlib", "1", "zip", "3.0"), Map.of("nginx", true))
                .put("locked", new org.json.JSONArray().put("nginx").put("php84"));
        PackageQueue.writeJson(PackageQueue.running(), caught);
        PackageQueue.planInTrace("all-40", new JSONObject("{\"changes\":[{\"type\":\"upgrade\",\"name\":\"nginx\",\"to\":\"1.30.9\"},{\"type\":\"install\",\"name\":\"newlib\",\"to\":\"1.0\"},"
                + "{\"type\":\"remove\",\"name\":\"oldlib\"}]}"));
        PackageQueue.planInTrace("all-40", new JSONObject("{\"changes\":[{\"type\":\"reinstall\",\"name\":\"zip\",\"to\":\"3.1\"}]}"));
        PackageQueue.planInTrace("another", new JSONObject("{\"changes\":[{\"type\":\"upgrade\",\"name\":\"php84\",\"to\":\"9\"}]}"));
        JSONObject written = PackageQueue.runningRecord().optJSONObject("targets");
        check("the trace holds what the plans of the job's steps install, not what they remove, and no other job's: " + written,
                written != null && written.keySet().equals(java.util.Set.of("nginx", "newlib", "zip")));
        InterruptedJobRecovery.completeIfInterrupted(gone);
        check("taken away by pkg and not back yet: installed again; one the plan removed stays removed, a new one waits for its step (" + gone.reinstalled + ")",
                gone.reinstalled.equals(List.of("nginx", "zip")));
        check("  the one that was protected is protected again, the other is not", gone.protectedAgain.equals(List.of("nginx")));
        check("  its service starts again, and the notice says it", gone.startedAgain.contains("nginx")
                && InterruptedJobNotice.completed(InterruptedJobNotice.notice())
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("installed again: nginx zip."));
        clean();
        gone = new Fake();
        gone.inventory.put("php84", "8.4.28");
        gone.reinstallError = "pkg install -f exit 1";
        PackageQueue.writeJson(PackageQueue.running(), trace("all-41", Map.of("nginx", "1.30.5", "php84", "8.4.26"), Map.of())
                .put("targets", new JSONObject().put("nginx", "1.30.9")));
        InterruptedJobRecovery.completeIfInterrupted(gone);
        check("it cannot be installed again: to do, with its name and the command", !InterruptedJobNotice.completed(InterruptedJobNotice.notice())
                && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("pkg install nginx"));
        check("pkg does not answer (no inventory at all): nothing is taken for missing", InterruptedJobRecovery.missing(new JSONObject()
                .put("targets", new JSONObject().put("nginx", "1")).put("inventory", new JSONObject().put("nginx", "1")), Map.of()).isEmpty());

        clean();
        Files.deleteIfExists(PackageQueue.turnLock);
        Files.delete(dir);
        System.out.println(failed == 0 ? "ALL OK" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
