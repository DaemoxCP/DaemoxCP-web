package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.JavaUpdate;
import org.daemoxcp.web.system.PackagePlan;
import org.daemoxcp.web.system.PackageQueue;
import org.daemoxcp.web.system.RunningWork;
import org.daemoxcp.web.system.UpdateJob;
import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The last step of "Update everything", the Java this panel runs on (JavaStep), up to the hand-over to the program that
 * works with the panel stopped: the checks that refuse, the plan approved and the plan of now, the plan that would
 * update others too, the wait for the panel's other jobs. And its place: the last step, once, the panel's own Java and
 * no other package; never in another step.
 *
 * <p>daemon(8) is a script of the test: no package and no service is touched. The download and the whole step are tried
 * on the VM, with the real pkg.
 *
 * Usage: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.JavaStepTest
 */
public class JavaStepTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String SIG = "0123456789abcdef";
    static final String JDK = Path.of(System.getProperty("java.home")).getFileName().toString();

    static void set(String field, Object value) throws Exception { set(JavaUpdate.class, field, value); }
    static void set(Class<?> of, String field, Object value) throws Exception {
        Field f = of.getDeclaredField(field);
        f.setAccessible(true);
        f.set(null, value);
    }

    static Path tool(Path p, String text) throws Exception {
        Files.writeString(p, "#!/bin/sh\n" + text + "\n");
        return Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
    }

    static JSONObject plan(String to, JSONObject... more) {
        JSONArray c = new JSONArray().put(new JSONObject().put("type", "upgrade").put("name", JDK).put("from", "1.0").put("to", to));
        for (JSONObject m : more) c.put(m);
        JSONObject p = new JSONObject().put("measured", true).put("changes", c).put("unlockedPackages", new JSONArray().put(JDK));
        return p.put("signature", PackagePlan.changesSignature(p));
    }

    static JSONObject passes(JSONObject plan) {
        return new JSONObject().put("success", true).put("canProceed", true).put("checks", new JSONArray()).put("plan", plan);
    }

    static UpdateEverything.Step st(String kind, String name, String signature) { return new UpdateEverything.Step(kind, name, signature); }
    static boolean ok(UpdateEverything.Step... steps) { return UpdateEverything.problem(List.of(steps), Map.of(), List.of("8.4")) == null; }

    static UpdateJob run(String signature) {
        UpdateJob j = UpdateJob.create("java-step-" + System.nanoTime(), "update_everything", "test");
        JavaStep.steps(j, JDK, signature);
        j.finish();
        return j;
    }
    static String log(UpdateJob j) { return j.toJson().getString("consoleLog"); }

    public static void main(String[] args) throws Exception {
        Path d = Files.createTempDirectory("java-step-test").toRealPath();
        System.setProperty("daemoxcp.web.jobs.dir", d.resolve("jobs").toString());
        I18n.setProcessLanguage("en");
        Path calls = d.resolve("calls"), state = Files.createDirectories(d.resolve("java-update"));
        set("dir", state);
        set("script", tool(d.resolve("daemoxcp-web-java"), "exit 0"));
        set("daemon", tool(d.resolve("daemon"), "echo \"$*\" >> '" + calls + "'").toString());
        set("strangers", (java.util.function.Supplier<List<String>>) List::of);
        Class<?> conditions = Class.forName("org.daemoxcp.web.system.JavaUpdate$Conditions");
        var make = conditions.getDeclaredConstructors()[0];
        make.setAccessible(true);
        AtomicReference<Object> now = new AtomicReference<>(make.newInstance(false, false, false, 9_000_000L, 1L));
        set("conditions", (java.util.function.Supplier<Object>) now::get);
        JavaStep.askEveryMillis = 100;
        JSONObject one = plan("2.0");
        String sig = one.getString("signature");

        System.out.println("== Its place ==");
        check("after everything, once: accepted", ok(st("os", "", ""), st("plain", "", SIG), st("package", "nginx", SIG), st("jail", "8.4", ""), st("java", JDK, SIG)));
        check("alone, and without a fingerprint (checked at its turn): accepted", ok(st("java", JDK, "")));
        check("before anything else: refused", !ok(st("java", JDK, SIG), st("jail", "8.4", "")) && !ok(st("java", JDK, SIG), st("package", "nginx", SIG)));
        check("twice: refused", !ok(st("java", JDK, SIG), st("java", JDK, SIG)));
        check("another package in its place: refused", !ok(st("java", "nginx", SIG)) && !ok(st("java", "openjdk", SIG)) && !ok(st("java", "", SIG)));
        check("a fingerprint that is not one: refused", !ok(st("java", JDK, "x")));
        check("the panel's Java among the packages' steps: refused", !ok(st("package", JDK, SIG)));
        UpdateEverything.oldLibrariesInUse = () -> true;
        check("packages first when FreeBSD waits for them: still the last", UpdateEverything.packagesFirst(List.of(st("os", "", ""), st("plain", "", SIG), st("java", JDK, SIG)))
                .stream().map(UpdateEverything.Step::kind).toList().equals(List.of("plain", "os", "java")));
        UpdateEverything.oldLibrariesInUse = () -> false;
        check("no other plan may change it while the panel runs", SystemPackages.changesPanelJava(one) != null
                && SystemPackages.changesPanelJava(new JSONObject().put("changes", new JSONArray().put(new JSONObject().put("name", "nginx")))) == null);
        check("  nor unlock it", SystemPackages.reasonNotToUnlock(new JSONObject().put("name", JDK).put("version", "1.0").put("to", "1.0.1")) != null);

        System.out.println("\n== What stops it before the panel does ==");
        JavaStep.plan = n -> one;
        JavaStep.preflight = n -> new JSONObject().put("success", true).put("canProceed", false).put("checks", new JSONArray()
                .put(new JSONObject().put("label", "Fine").put("level", "ok").put("detail", "yes")).put(new JSONObject().put("label", "Java").put("level", "block").put("detail", "too little space")));
        UpdateJob j = run(sig);
        check("a check that blocks: its reason, and in the log which", "error".equals(j.status) && j.errorMessage.equals("too little space") && log(j).contains("Java: too little space"));
        JavaStep.preflight = n -> passes(one);
        j = run(SIG);
        check("another plan than the one approved", "error".equals(j.status) && !j.handedOver);
        JSONObject wide = plan("2.0", new JSONObject().put("type", "upgrade").put("name", "alsa-lib").put("from", "1").put("to", "2"));
        JavaStep.preflight = n -> passes(wide);
        j = run(wide.getString("signature"));
        check("a plan that updates others too: they come first, by name", "error".equals(j.status) && j.errorMessage.contains("alsa-lib"));
        JavaStep.preflight = n -> passes(one);

        String fetch = JavaUpdate.FETCH;
        check("the download works on a copy of pkg's database", fetch.contains("PKG_DBDIR=\"$t\"") && fetch.indexOf("cp -Rp") < fetch.indexOf("unlock"));

        System.out.println("\n== The hand-over ==");
        AtomicReference<String> job = new AtomicReference<>("SQL import (imp-1)");
        RunningWork.watch(job::get);
        Method hand = JavaStep.class.getDeclaredMethod("handOver", UpdateJob.class, String.class, JSONObject.class);
        hand.setAccessible(true);
        // The job that asks holds the package turn, as "Update everything" does: it does not wait for itself.
        set(PackageQueue.class, "turnLock", d.resolve("package-turn.lock"));
        set(PackageQueue.class, "list", d.resolve("list"));
        UpdateJob w = UpdateJob.create("java-step-wait", "update_everything", "test");
        check("the turn taken", PackageQueue.take(w.id, "Update everything") == null);
        JavaStep.waitMillis = 300;
        check("another job of the panel's still at work after the wait: named, Java not touched", "SQL import (imp-1)".equals(hand.invoke(null, w, JDK, one)) && !Files.exists(calls)
                && !JavaUpdate.running());
        check("  and the log says it waits, once", log(w).split("Waiting for a job of the panel to end", -1).length == 2);
        JavaStep.waitMillis = 20_000;
        Thread ends = new Thread(() -> { try { Thread.sleep(500); } catch (InterruptedException e) { return; } job.set(null); });
        ends.start();
        check("it ends meanwhile: handed over", hand.invoke(null, w, JDK, one) == null && JavaUpdate.running() && Files.readString(calls).trim().endsWith(" update"));
        ends.join();
        check("until that job ends the page follows it", w.id.equals(UpdateEverything.actionPackageTurn(null).optString("jobId"))
                && !UpdateEverything.actionPackageTurn(null).has("java"));
        w.finish();
        PackageQueue.release(w.id);
        check("  then the update of Java, and the page is told so", UpdateEverything.actionPackageTurn(null).optBoolean("running")
                && UpdateEverything.actionPackageTurn(null).getJSONObject("java").optBoolean("running")
                && I18n.tr("server.everything.java").equals(UpdateEverything.actionPackageTurn(null).optString("who")));
        Files.delete(state.resolve("status"));
        check("  afterwards nothing", !UpdateEverything.actionPackageTurn(null).has("java"));

        new ProcessBuilder("/bin/rm", "-rf", d.toString()).start().waitFor(20, TimeUnit.SECONDS);
        System.out.println(failed == 0 ? "\nALL PASSED" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
