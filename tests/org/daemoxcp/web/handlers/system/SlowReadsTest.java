package org.daemoxcp.web.handlers.system;

import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The System page's slow reads out of the handlers' line (SlowReads; security review 01/12/2026, F58). Until then
 * updates_status, the previews, the jails' status and the release check ran holding the root part's one lock for
 * handlers, sign-in included, with commands that had no time limit: a viewer sending a few dozen of them kept every
 * other administrator and every sign-in waiting.
 *
 * <ol>
 *   <li>a slow read does not hold the handlers' lock: another handler runs while it waits;</li>
 *   <li>the same read asked by several requests runs once, and each gets its own copy of the answer;</li>
 *   <li>one read at a time per session, refused at once; at most two at the same time for the panel, the others wait
 *       their turn without the lock, and are refused if it does not come;</li>
 *   <li>a command of a slow read stops at its time limit (SystemApi.out, run); outside a read it has the jobs' longer
 *       one (SystemApi.jobCommandLimit, an hour; CommandTimeLimitTest checks it stops there); the two
 *       helpers with their own limit (PackageUpdates.outcome, SystemStatus.run) now stop the command at it, where they
 *       first read the whole output and only then looked at the time;</li>
 *   <li>the sources: the slow actions go through SlowReads, and they are all reads of system.view.</li>
 * </ol>
 *
 * Run it on the VM (it runs sleep), from the project's folder (it reads src/):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.SlowReadsTest
 */
public class SlowReadsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static HttpHandler oneAtATime(HttpHandler h) throws Exception {
        Method m = org.daemoxcp.web.webserver.SSLWebServer.class.getDeclaredMethod("oneAtATime", HttpHandler.class);
        m.setAccessible(true);
        return (HttpHandler) m.invoke(null, h);
    }

    static boolean locked() throws Exception {
        Method m = org.daemoxcp.web.webserver.SSLWebServer.class.getDeclaredMethod("handlersLocked");
        m.setAccessible(true);
        return (boolean) m.invoke(null);
    }

    static SystemCall call(String session, String action, Map<String, Object> values) {
        JSONObject req = new JSONObject(values).put("action", action);
        return new SystemCall(null, session, req);
    }

    /** A slow read run as the panel runs it: inside a handler that holds the handlers' lock. */
    static Thread inHandler(String session, String action, Map<String, Object> values, SystemAction work, List<JSONObject> answers) {
        Thread t = new Thread(() -> {
            try {
                oneAtATime(ex -> {
                    try {
                        JSONObject a = SlowReads.read(action, call(session, action, values), work);
                        synchronized (answers) { answers.add(a); }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }).handle(null);
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        t.start();
        return t;
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");

        System.out.println("== 1. A slow read does not hold the handlers' lock ==");
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        List<JSONObject> answers = new ArrayList<>();
        Thread slow = inHandler("s1", "updates_status", Map.of(), c -> {
            started.countDown();
            release.await(30, TimeUnit.SECONDS);
            return new JSONObject().put("success", true).put("dryRun", "nothing");
        }, answers);
        check("the read started", started.await(10, TimeUnit.SECONDS));
        long t0 = System.nanoTime();
        oneAtATime(ex -> { }).handle(null);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check("another handler runs while it waits (" + ms + " ms)", ms < 1000);
        release.countDown();
        slow.join(10_000);
        check("  the read ends with its answer, and the lock is taken back as it was", answers.size() == 1
                && answers.get(0).optBoolean("success") && !locked());

        System.out.println("\n== 2. The same read asked several times runs once ==");
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        answers.clear();
        SystemAction once = c -> {
            runs.incrementAndGet();
            go.await(30, TimeUnit.SECONDS);
            return new JSONObject().put("success", true).put("jails", new org.json.JSONArray(List.of("84")));
        };
        List<Thread> same = new ArrayList<>();
        for (int i = 0; i < 6; i++) same.add(inHandler("same-" + i, "jails_updates_status", Map.of("phpVersion", "84"), once, answers));
        Thread.sleep(800);
        go.countDown();
        for (Thread t : same) t.join(10_000);
        check("six requests, from six sessions: the read ran " + runs.get() + " time(s), six answers", runs.get() == 1 && answers.size() == 6);
        answers.get(0).put("mine", true);
        check("  each answer is a copy of its own", answers.stream().filter(a -> a.has("mine")).count() == 1
                && answers.stream().allMatch(a -> a.optBoolean("success") && a.getJSONArray("jails").length() == 1));
        AtomicInteger twiceRuns = new AtomicInteger();
        CountDownLatch twiceGo = new CountDownLatch(1);
        answers.clear();
        SystemAction twice = c -> {
            twiceRuns.incrementAndGet();
            twiceGo.await(30, TimeUnit.SECONDS);
            return new JSONObject().put("success", true);
        };
        Thread click1 = inHandler("double", "updates_status", Map.of(), twice, answers);
        Thread.sleep(400);
        Thread click2 = inHandler("double", "updates_status", Map.of(), twice, answers);
        Thread.sleep(400);
        twiceGo.countDown();
        click1.join(10_000);
        click2.join(10_000);
        check("  the same session asks the same read again while it runs (a double click): it waits for the same answer, "
                + "not refused: ran " + twiceRuns.get() + " time(s), " + answers, twiceRuns.get() == 1 && answers.size() == 2
                && answers.stream().allMatch(x -> x.optBoolean("success")));
        check("  another value (another jail) is another read",
                !SlowReads.key("jails_updates_status", new JSONObject().put("phpVersion", "84"))
                        .equals(SlowReads.key("jails_updates_status", new JSONObject().put("phpVersion", "85"))));
        I18n.setCurrent("it");
        String italian = SlowReads.key("updates_status", new JSONObject());
        I18n.setCurrent("en");
        check("  and so is another language (the answers carry texts)", !italian.equals(SlowReads.key("updates_status", new JSONObject())));

        System.out.println("\n== 3. One read per session, two at once for the panel ==");
        CountDownLatch hold = new CountDownLatch(1);
        AtomicInteger now = new AtomicInteger(), most = new AtomicInteger(), ran = new AtomicInteger();
        SystemAction held = c -> {
            int n = now.incrementAndGet();
            most.accumulateAndGet(n, Math::max);
            ran.incrementAndGet();
            try {
                hold.await(30, TimeUnit.SECONDS);
            } finally {
                now.decrementAndGet();
            }
            return new JSONObject().put("success", true);
        };
        answers.clear();
        Thread a = inHandler("busy", "package_preflight", Map.of("package", "nginx"), held, answers);
        Thread.sleep(400);
        JSONObject second = SlowReads.read("updates_status", call("busy", "updates_status", Map.of()), c -> new JSONObject().put("success", true));
        check("the same session asks another read while one runs: refused at once: " + second,
                !second.optBoolean("success") && I18n.tr("server.w.slowRead.oneAtATime").equals(second.optString("error")));
        List<Thread> others = new ArrayList<>();
        for (int i = 0; i < 3; i++) others.add(inHandler("other-" + i, "package_preflight", Map.of("package", "pkg" + i), held, answers));
        Thread.sleep(1200);
        check("four reads asked by four sessions: " + now.get() + " run, the others wait", now.get() == 2 && ran.get() == 2);
        check("  and they wait without the handlers' lock", !locked());
        hold.countDown();
        a.join(10_000);
        for (Thread t : others) t.join(10_000);
        check("  then all four run, never more than two at once (" + most.get() + ")", ran.get() == 4 && most.get() == 2
                && answers.size() == 4 && answers.stream().allMatch(x -> x.optBoolean("success")));

        Duration savedWait = SlowReads.WAIT;
        SlowReads.WAIT = Duration.ofSeconds(1);
        CountDownLatch stuck = new CountDownLatch(1);
        answers.clear();
        SystemAction never = c -> { stuck.await(30, TimeUnit.SECONDS); return new JSONObject().put("success", true); };
        Thread x1 = inHandler("full-1", "os_preflight", Map.of("target", "15.2"), never, answers);
        Thread x2 = inHandler("full-2", "os_preflight", Map.of("target", "16.0"), never, answers);
        Thread.sleep(400);
        long w0 = System.nanoTime();
        JSONObject third = SlowReads.read("panel_release_check", call("full-3", "panel_release_check", Map.of()), c -> new JSONObject().put("success", true));
        long waited = (System.nanoTime() - w0) / 1_000_000;
        check("both turns taken for longer than a read waits: the next one is refused (" + waited + " ms): " + third,
                !third.optBoolean("success") && I18n.tr("server.w.slowRead.busy").equals(third.optString("error")) && waited >= 900);
        stuck.countDown();
        x1.join(10_000);
        x2.join(10_000);
        SlowReads.WAIT = savedWait;
        JSONObject after = SlowReads.read("panel_release_check", call("full-3", "panel_release_check", Map.of()), c -> new JSONObject().put("success", true));
        check("  once they end, a read gets its turn again", after.optBoolean("success"));
        JSONObject boom = null;
        try {
            SlowReads.read("panel_release_check", call("boom", "panel_release_check", Map.of()), c -> { throw new IllegalStateException("planted"); });
        } catch (IllegalStateException e) {
            boom = new JSONObject().put("thrown", e.getMessage());
        }
        JSONObject afterBoom = SlowReads.read("panel_release_check", call("boom", "panel_release_check", Map.of()), c -> new JSONObject().put("success", true));
        check("  a read that fails gives back its turn and its session's", boom != null && afterBoom.optBoolean("success"));

        System.out.println("\n== 4. A command of a slow read stops at its time limit ==");
        Duration savedTimeout = SlowReads.commandTimeout;
        SlowReads.commandTimeout = Duration.ofSeconds(1);
        long c0 = System.nanoTime();
        JSONObject cut = SlowReads.read("updates_status", call("cmd", "updates_status", Map.of()), c -> new JSONObject()
                .put("success", true).put("out", SystemApi.out("sleep 30; echo late")).put("run", SystemApi.run("sleep 30")));
        long cutMs = (System.nanoTime() - c0) / 1_000_000;
        check("in a slow read, out and run of a command that would take 30 s: stopped (" + cutMs + " ms): " + cut,
                cutMs < 10_000 && !cut.optString("out").contains("late") && !cut.optBoolean("run", true));
        long o0 = System.nanoTime();
        String untimed = SystemApi.out("sleep 2; echo done");
        long oMs = (System.nanoTime() - o0) / 1_000_000;
        check("  outside a slow read the read's limit does not cut it (" + oMs + " ms, the read's limit is 1000): " + untimed,
                "done".equals(untimed) && oMs >= 2000);
        SlowReads.commandTimeout = savedTimeout;
        check("  and the commands answer as before: out with errors, run's exit code",
                SystemApi.out("echo a; echo b >&2").equals("a\nb") && SystemApi.run("true") && !SystemApi.run("false"));

        long p0 = System.nanoTime();
        PackageUpdates.CommandResult r = PackageUpdates.outcome("sleep 90; echo late");
        long pMs = (System.nanoTime() - p0) / 1_000_000;
        check("PackageUpdates.outcome stops a command at 60 s (" + pMs + " ms): " + r, pMs < 75_000 && !r.succeeded() && !r.output().contains("late"));
        // The script fixed text, its values as "$1" (SHELL-VALUES, MAIL-PARITY.md stage 5): none here.
        Method statusRun = org.daemoxcp.web.system.SystemStatus.class.getDeclaredMethod("run", String.class, int.class, String[].class);
        statusRun.setAccessible(true);
        long s0 = System.nanoTime();
        Object sr = statusRun.invoke(null, "sleep 30; echo late", 1, new String[0]);
        long sMs = (System.nanoTime() - s0) / 1_000_000;
        check("SystemStatus.run stops a command at its limit (" + sMs + " ms, limit 1 s): " + sr, sMs < 10_000 && !String.valueOf(sr).contains("late")
                && String.valueOf(sr).contains("succeeded=false"));
        Object ok = statusRun.invoke(null, "echo fine", 5, new String[0]);
        check("  and a quick one answers as before: " + ok, String.valueOf(ok).contains("output=fine") && String.valueOf(ok).contains("succeeded=true"));

        System.out.println("\n== 5. The sources ==");
        String api = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/SystemApi.java"));
        check("SystemApi.handle sends the slow actions to SlowReads", api.contains("SlowReads.ACTIONS.contains(action) ? SlowReads.read(action, call, handler) : handler.run(call)"));
        java.lang.reflect.Field f = org.daemoxcp.web.webserver.Routes.class.getDeclaredField("SYSTEM_ACTIONS");
        f.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, String> perms = (Map<String, String>) f.get(null);
        List<String> notReads = new ArrayList<>();
        org.daemoxcp.web.webserver.Access access = org.daemoxcp.web.webserver.Routes.all().stream()
                .filter(x -> "/system_api".equals(x.path())).findFirst().orElseThrow().access();
        for (String act : SlowReads.ACTIONS)
            if (!SystemApi.ACTIONS.containsKey(act) || !perms.containsKey(act) || "system.manage".equals(perms.get(act)) || access.changes("POST", act)) notReads.add(act);
        check("every slow action is an action of SystemApi and a read (it changes nothing): " + notReads, notReads.isEmpty());
        // The pages queue these same reads (system-api.js), so that one never meets the session's refusal of another.
        String js = Files.readString(Path.of("src/main/resources/assets/system-api.js"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("const SYS_SLOW_READS = \\[([^\\]]*)\\];").matcher(js);
        java.util.Set<String> queued = new java.util.TreeSet<>();
        if (m.find()) for (java.util.regex.Matcher n = java.util.regex.Pattern.compile("'([a-z0-9_]+)'").matcher(m.group(1)); n.find(); ) queued.add(n.group(1));
        check("the pages queue exactly the slow reads (system-api.js SYS_SLOW_READS " + queued + ")", queued.equals(new java.util.TreeSet<>(SlowReads.ACTIONS))
                && js.contains("if (SYS_SLOW_READS.indexOf(action) < 0) return now(action, extra);")
                && js.contains("sysSlowReadQueue.then(() => now(action, extra))") && js.contains("const now = panelKeepMark(sysApiNow);"));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
