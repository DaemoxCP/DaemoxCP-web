package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The panel's side of the update of the Java it runs on (JavaUpdate); the program that does it has its own test
 * (JavaUpdateScriptTest).
 *
 * <ol>
 *   <li>The plan handed over: one text for one plan, and refused when it is not the panel's Java alone; the words and
 *   the paths the program refuses are refused here too.</li>
 *   <li>The state: only the known keys, a link or a file too big not read; running only with its process, or for a
 *   moment without; what the page is told, for how long, and its log only if it is one of the panel's.</li>
 *   <li>Why not now, one reason at a time.</li>
 *   <li>The hand-over, with a script in place of daemon(8): the door closed before the look at the other jobs, a job at
 *   work that keeps it back without a trace, the program started with fixed words; a daemon that fails leaves nothing.</li>
 *   <li>Meanwhile no job takes the package turn, except the one that puts the locks back; a cut update is asked to be
 *   put in order once.</li>
 * </ol>
 *
 * Usage, anywhere but in the project's folder's database: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.JavaUpdateTest
 */
public class JavaUpdateTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static JSONObject change(String type, String name, String from, String to) {
        return new JSONObject().put("type", type).put("name", name).put("from", from).put("to", to);
    }
    static JSONObject plan(JSONObject... changes) {
        return new JSONObject().put("measured", true).put("changes", new JSONArray(List.of(changes))).put("unlockedPackages", new JSONArray().put("openjdk25"));
    }
    static final JSONObject JAVA = change("upgrade", "openjdk25", "25.0.4+7.f.1_1", "25.0.5.1+2.f.1_1");

    interface Work { Object run() throws Exception; }
    static boolean refused(Work w) {
        try { w.run(); return false; } catch (IOException e) { return true; } catch (Exception e) { return false; }
    }

    static void state(String text) throws IOException { Files.writeString(JavaUpdate.statusFile(), text); }
    static String state(String state, String step, String reason, String pid, Instant updated, String log) {
        return "state=" + state + "\nstep=" + step + "\nreason=" + reason + "\ndetail=kafka \npackage=openjdk25\nfrom=1\nto=2\npid=" + pid
                + "\nstarted=" + updated + "\nupdated=" + updated + "\nlog=" + log + "\n";
    }

    static Path tool(Path p, String text) throws IOException {
        Files.writeString(p, "#!/bin/sh\n" + text + "\n");
        return Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
    }

    public static void main(String[] args) throws Exception {
        Path d = Files.createTempDirectory("java-update-test").toRealPath();
        System.setProperty("daemoxcp.web.jobs.dir", d.resolve("jobs").toString());
        I18n.setProcessLanguage("en");
        JavaUpdate.dir = Files.createDirectories(d.resolve("java-update"));
        PackageQueue.turnLock = d.resolve("package-turn.lock");
        PackageQueue.list = d.resolve("list");
        Path calls = d.resolve("calls");
        JavaUpdate.script = tool(d.resolve("daemoxcp-web-java"), "exit 0");
        JavaUpdate.daemon = tool(d.resolve("daemon"), "echo \"$*\" >> '" + calls + "'").toString();

        System.out.println("== 1. The plan ==");
        String text = JavaUpdate.planText("openjdk25", "/usr/local/openjdk25", "/home/panel/daemoxcp-web.jar", "/var/db/x.log", plan(JAVA));
        check("one plan, one text", text.equals("""
                package=openjdk25
                home=/usr/local/openjdk25
                from=25.0.4+7.f.1_1
                to=25.0.5.1+2.f.1_1
                jar=/home/panel/daemoxcp-web.jar
                log=/var/db/x.log
                unlock=openjdk25
                change=upgrade openjdk25 25.0.4+7.f.1_1 25.0.5.1+2.f.1_1
                """));
        check("a new package it needs is part of it", JavaUpdate.planText("openjdk25", "/j", "/p.jar", "", plan(JAVA, change("install", "libx", "", "1.0_1,2")))
                .endsWith("change=install libx 1.0_1,2\n"));
        check("another package updated, removed or put in again: refused", refused(() -> JavaUpdate.planText("openjdk25", "/j", "/p.jar", "", plan(JAVA, change("upgrade", "nginx", "1", "2"))))
                && refused(() -> JavaUpdate.planText("openjdk25", "/j", "/p.jar", "", plan(JAVA, change("remove", "kafka", "1", ""))))
                && refused(() -> JavaUpdate.planText("openjdk25", "/j", "/p.jar", "", plan(JAVA, change("reinstall", "kafka", "1", "1")))));
        check("a plan without Java, or that removes or lowers it: refused", refused(() -> JavaUpdate.planText("openjdk25", "/j", "/p.jar", "", plan()))
                && refused(() -> JavaUpdate.planText("openjdk25", "/j", "/p.jar", "", plan(change("remove", "openjdk25", "1", ""))))
                && refused(() -> JavaUpdate.planText("openjdk25", "/j", "/p.jar", "", plan(change("downgrade", "openjdk25", "2", "1")))));
        check("a name, a version or a path that is not one: refused", refused(() -> JavaUpdate.planText("openjdk25", "/j", "/p.jar", "", plan(change("upgrade", "openjdk25", "1", "2;id"))))
                && refused(() -> JavaUpdate.planText("openjdk25", "/j/../k", "/p.jar", "", plan(JAVA)))
                && refused(() -> JavaUpdate.planText("openjdk25", "/j", "p.jar", "", plan(JAVA)))
                && refused(() -> JavaUpdate.planText("openjdk25", "/j", "/p q.jar", "", plan(JAVA)))
                && refused(() -> JavaUpdate.planText("openjdk25", "/j", "/p.jar", "", plan(JAVA).put("unlockedPackages", new JSONArray().put("-a")))));
        check("the others it would update: named, a new one is not", JavaUpdate.others(plan(JAVA, change("upgrade", "alsa-lib", "1", "2"), change("install", "x", "", "1")), "openjdk25")
                .equals(List.of("alsa-lib")) && JavaUpdate.others(null, "openjdk25").isEmpty());
        check("the download: values as words, the script fixed", JavaUpdate.fetchValues("openjdk25", plan(JAVA)).subList(1, 3).equals(List.of("openjdk25", "openjdk25"))
                && JavaUpdate.FETCH.contains("upgrade -F -y -U \"$p\"") && !JavaUpdate.FETCH.contains("openjdk"));

        System.out.println("\n== 2. The state ==");
        Instant now = Instant.now();
        check("no state: nothing running, nothing to tell", !JavaUpdate.running() && JavaUpdate.last() == null);
        state("state=done\nstate=failed\nevil=1\nto=a\u0007b\nfrom=1\nno line\n");
        check("the first of two, only the known keys, no unprintable value", JavaUpdate.read().equals(Map.of("state", "done", "from", "1")));
        state(state("running", "keep", "", "", now, ""));
        check("just written, without a process yet: running", JavaUpdate.running());
        state(state("running", "keep", "", "", now.minus(JavaUpdate.STARTING).minusSeconds(1), ""));
        check("  a minute later: not running, and the page is told it was cut", !JavaUpdate.running() && "interrupted".equals(JavaUpdate.last().optString("state")));
        state(state("running", "keep", "", "", now.plusSeconds(3600), ""));
        check("  nor with a time still to come", !JavaUpdate.running());
        Process other = new ProcessBuilder("/bin/sleep", "60").start();
        state(state("running", "keep", "", "" + other.pid(), now, ""));
        check("the pid of another program: not running", !JavaUpdate.running());
        other.destroyForcibly().waitFor();
        Path works = tool(d.resolve("works-daemoxcp-web-java"), "read x");
        Process its = new ProcessBuilder("/bin/sh", works.toString()).start();
        state(state("running", "install", "", "" + its.pid(), now.minus(Duration.ofMinutes(20)), ""));
        JSONObject last = JavaUpdate.last();
        check("its own process, however long: running, with its step", JavaUpdate.running() && last.optBoolean("running") && "install".equals(last.optString("step"))
                && "2".equals(last.optString("to")) && RunningWork.described("Update of the panel's Java to 2", "install").length() > 0);
        its.destroyForcibly().waitFor();
        check("  killed: not running", !JavaUpdate.running());
        state(state("done", "end", "", "1", now, ""));
        check("done: told, without a log", "done".equals(JavaUpdate.last().optString("state")) && !JavaUpdate.last().has("log"));
        state(state("done", "end", "", "1", now.minus(JavaUpdate.TOLD_DONE).minusSeconds(1), ""));
        check("  for an hour", JavaUpdate.last() == null);
        Path log = JobJournal.open("java-1", JavaUpdate.JOB_TYPE, System.currentTimeMillis());
        Files.writeString(log, "what it did\n");
        state(state("back", "end", "services", "1", now.minus(Duration.ofDays(2)), log.toString()));
        last = JavaUpdate.last();
        check("the Java from before back: told for days, with the reason, what did not answer and the log", "services".equals(last.optString("reason"))
                && "kafka".equals(last.optString("detail")) && last.optString("log").contains("what it did"));
        state(state("back", "end", "services", "1", now.minus(JavaUpdate.TOLD).minusSeconds(1), log.toString()));
        check("  and then no more", JavaUpdate.last() == null);
        Files.writeString(d.resolve("secret"), "a secret");
        state(state("back", "end", "made_up", "1", now, d.resolve("secret").toString()));
        check("a log that is not one of the panel's: not read; a reason it does not know: not said", "".equals(JavaUpdate.last().optString("log")) && "".equals(JavaUpdate.last().optString("reason")));
        state(state("made_up", "end", "", "1", now, ""));
        check("a state it does not know: nothing to tell", JavaUpdate.last() == null);
        state("state=done\n" + "x".repeat(17 * 1024));
        check("a file too big: not read", JavaUpdate.read().isEmpty());
        Files.delete(JavaUpdate.statusFile());
        Files.writeString(d.resolve("elsewhere"), state("done", "end", "", "1", now, ""));
        Files.createSymbolicLink(JavaUpdate.statusFile(), d.resolve("elsewhere"));
        check("a link in its place: not followed", JavaUpdate.read().isEmpty());
        Files.delete(JavaUpdate.statusFile());

        System.out.println("\n== 3. Why not now ==");
        JavaUpdate.Conditions fine = new JavaUpdate.Conditions(false, false, false, 9_000_000, 1_300_000);
        JavaUpdate.conditions = () -> fine;
        JavaUpdate.strangers = List::of;
        check("nothing in the way", JavaUpdate.notNow() == null);
        JavaUpdate.conditions = () -> new JavaUpdate.Conditions(true, false, false, 9_000_000, 1);
        check("a restart of the server scheduled", I18n.tr("server.java.restart").equals(JavaUpdate.notNow()));
        JavaUpdate.conditions = () -> new JavaUpdate.Conditions(false, true, false, 9_000_000, 1);
        check("a FreeBSD upgrade halfway", I18n.tr("server.java.jump").equals(JavaUpdate.notNow()));
        JavaUpdate.conditions = () -> new JavaUpdate.Conditions(false, false, true, 9_000_000, 1);
        check("an update of the panel", I18n.tr("server.java.panelUpdate").equals(JavaUpdate.notNow()));
        JavaUpdate.conditions = () -> new JavaUpdate.Conditions(false, false, false, 1024 * 100, 1024 * 1300);
        check("no space: how much is needed and how much there is", JavaUpdate.notNow().contains("1300 MB") && JavaUpdate.notNow().contains("100."));
        JavaUpdate.conditions = () -> fine;
        JavaUpdate.strangers = () -> List.of("alice", "bob");
        check("programs of others: their users", JavaUpdate.notNow().contains("alice, bob"));
        JavaUpdate.strangers = List::of;
        String daemon = JavaUpdate.daemon;
        JavaUpdate.daemon = d.resolve("nothing").toString();
        check("no daemon(8)", JavaUpdate.notNow().contains("nothing"));
        JavaUpdate.daemon = daemon;
        Path script = JavaUpdate.script;
        JavaUpdate.script = d.resolve("nowhere");
        check("the program not installed", JavaUpdate.notNow().contains("nowhere"));
        JavaUpdate.script = script;

        System.out.println("\n== 4. The hand-over ==");
        AtomicReference<String> job = new AtomicReference<>();
        AtomicReference<Boolean> doorClosed = new AtomicReference<>();
        RunningWork.watch(() -> { doorClosed.set(JavaUpdate.running()); return job.get(); });
        job.set("SQL import (imp-1)");
        check("another job at work: named, nothing begun, no state left", "SQL import (imp-1)".equals(JavaUpdate.handOver("openjdk25", plan(JAVA)))
                && !Files.exists(JavaUpdate.statusFile()) && !Files.exists(calls));
        check("  the door was already closed when it looked", Boolean.TRUE.equals(doorClosed.get()));
        job.set(null);
        check("handed over", JavaUpdate.handOver("openjdk25", plan(JAVA)) == null && JavaUpdate.running());
        Map<String, String> st = JavaUpdate.read();
        Path newLog = Path.of(st.get("log"));
        check("  the plan for root alone, with the log of a job of the panel's", Files.readString(JavaUpdate.dir.resolve("plan")).contains("\nlog=" + newLog + "\n")
                && PosixFilePermissions.toString(Files.getPosixFilePermissions(JavaUpdate.dir.resolve("plan"))).equals("rw-------")
                && PosixFilePermissions.toString(Files.getPosixFilePermissions(JavaUpdate.dir)).equals("rwx------")
                && newLog.getParent().equals(JobJournal.dir) && newLog.getFileName().toString().contains("java_update"));
        check("  the program started detached, with fixed words", Files.readString(calls).equals("-f -o " + newLog + " -t daemoxcp-web-java /bin/sh " + script + " update\n"));
        check("  the versions in the state", "25.0.4+7.f.1_1".equals(st.get("from")) && "25.0.5.1+2.f.1_1".equals(st.get("to")) && "turn".equals(st.get("step")));

        System.out.println("\n== 5. Meanwhile, and after a cut ==");
        check("no other job takes the package turn, and it says why", I18n.tr("server.turn.javaRunning").equals(PackageQueue.take("t-1", "Another")));
        check("  the one that puts the locks back does", PackageQueue.takeForLocks("t-2", "Locks") == null);
        PackageQueue.release("t-2");
        check("  the server's restart would wait, as for a scheduled one", RestartLock.ahead());
        JavaUpdate.settle();
        check("while it runs nothing is put in order", Files.readString(calls).lines().count() == 1);
        state(state("running", "stop", "", "999999", now, newLog.toString()));
        JavaUpdate.settle();
        JavaUpdate.settle();
        check("cut: the program is asked to put it in order, once, in the same log", Files.readString(calls).lines().skip(1).toList()
                .equals(List.of("-f -o " + newLog + " -t daemoxcp-web-java /bin/sh " + script + " finish")));
        Files.delete(JavaUpdate.statusFile());
        JavaUpdate.daemon = tool(d.resolve("daemon-no"), "exit 3").toString();
        check("daemon(8) that fails: refused, and nothing says it runs", refused(() -> JavaUpdate.handOver("openjdk25", plan(JAVA))) && !Files.exists(JavaUpdate.statusFile()));
        check("a plan that is not Java alone: refused, and nothing says it runs", refused(() -> JavaUpdate.handOver("openjdk25", plan(JAVA, change("upgrade", "nginx", "1", "2"))))
                && !Files.exists(JavaUpdate.statusFile()));
        check("a turn is free again", PackageQueue.take("t-3", "Another") == null);
        PackageQueue.release("t-3");

        new ProcessBuilder("/bin/rm", "-rf", d.toString()).start().waitFor(20, TimeUnit.SECONDS);
        System.out.println(failed == 0 ? "\nALL PASSED" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
