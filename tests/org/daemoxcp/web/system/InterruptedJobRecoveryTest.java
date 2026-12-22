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
        boolean pkgRunning;
        Map<String, String> inventory = new TreeMap<>();
        Map<String, Long> installed = new TreeMap<>();
        Map<String, List<String>> servicesOf = new TreeMap<>();
        Map<String, Boolean> running = new TreeMap<>();
        Map<String, Integer> pid = new TreeMap<>();
        Map<String, Long> started = new TreeMap<>();
        java.util.Set<String> configRefused = new java.util.TreeSet<>(), samePid = new java.util.TreeSet<>(),
                cannotStart = new java.util.TreeSet<>(), broken = new java.util.TreeSet<>(), stillBroken = new java.util.TreeSet<>();
        String reinstallError;
        List<String> restarted = new ArrayList<>(), startedAgain = new ArrayList<>(), reinstalled = new ArrayList<>();
        int pids = 100;

        void service(String name, boolean on, long since) {
            running.put(name, on);
            if (on) { pid.put(name, ++pids); started.put(name, since); }
        }

        @Override public long now() { return now; }
        @Override public boolean pkgRunning() { return pkgRunning; }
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
        @Override public List<String> checksumFailures(Collection<String> pkgs) {
            List<String> out = new ArrayList<>();
            for (String p : pkgs) if (broken.contains(p)) out.add(p);
            return out;
        }
        @Override public String reinstall(List<String> pkgs) {
            reinstalled.addAll(pkgs);
            if (reinstallError != null) return reinstallError;
            for (String p : pkgs) if (!stillBroken.contains(p)) broken.remove(p);
            return null;
        }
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

        clean();
        f = upgradedNginx();
        f.broken.add("nginx-probe");
        r = InterruptedJobRecovery.complete(f, trace("guid-7", before(), servicesBefore()));
        check("files that do not match are reinstalled, then checked again: ok",
                f.reinstalled.equals(List.of("nginx-probe")) && r.optBoolean("ok") && InterruptedJobNotice.text(InterruptedJobNotice.notice()).contains("Reinstalled"));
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
        f.pkgRunning = true;
        check("pkg still working: it waits", InterruptedJobRecovery.completeIfInterrupted(f).isEmpty() && Files.exists(PackageQueue.running()));
        f.pkgRunning = false;
        String done = InterruptedJobRecovery.completeIfInterrupted(f);
        check("then it completes, removes the trace and gives the turn back (" + done + ")",
                done.contains("all verified") && !Files.exists(PackageQueue.running()) && PackageQueue.holder() == null
                        && f.restarted.equals(List.of("nginx")));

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

        clean();
        Files.deleteIfExists(PackageQueue.turnLock);
        Files.delete(dir);
        System.out.println(failed == 0 ? "ALL OK" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
