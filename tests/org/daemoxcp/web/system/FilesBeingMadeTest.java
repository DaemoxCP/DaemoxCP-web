package org.daemoxcp.web.system;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONObject;

/**
 * A copy cut by the panel's stop, or by the power (FilesBeingMade, 23/12/2026): written down while it is made, hidden and
 * removed at the next start. The site's worker is a stand-in (SiteFiles.launcher); the real one is in SiteFilesTest.
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.FilesBeingMadeTest
 */
public class FilesBeingMadeTest {

    static int failed = 0;
    static final String A = "shop.example.net", B = "blog.example.net";
    static final List<List<String>> asked = new CopyOnWriteArrayList<>();
    static volatile String dropAnswer = "{\"success\":true}";

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK  " : "  NO  ") + what);
        if (!ok) failed++;
    }

    static List<String> writtenDown() throws Exception {
        if (!Files.isDirectory(FilesBeingMade.folder)) return List.of();
        try (var d = Files.list(FilesBeingMade.folder)) { return d.map(p -> p.getFileName().toString()).sorted().toList(); }
    }

    /** The worker's arguments, from its operation. */
    static List<String> worker(List<String> argv) {
        return argv.subList(argv.indexOf(SiteFilesWorker.class.getName()) + 1, argv.size());
    }

    static SiteFiles.Outcome says(String json) { return new SiteFiles.Outcome(0, json.getBytes(StandardCharsets.UTF_8), false); }

    /** The removal is in the background: waited for, ten seconds at most. */
    static boolean soon(java.util.concurrent.Callable<Boolean> what) throws Exception {
        for (int i = 0; i < 200; i++) {
            if (what.call()) return true;
            Thread.sleep(50);
        }
        return false;
    }

    static List<List<String>> drops() { return asked.stream().filter(a -> a.get(0).equals("drop_making")).toList(); }

    /** As the panel of before left it: written down, and this one knows nothing of it. */
    static String left(String site, String to) throws Exception {
        String making = SiteFilesWorker.newMakingName();
        Files.createDirectories(FilesBeingMade.folder);
        Files.writeString(FilesBeingMade.folder.resolve(making), new JSONObject().put("site", site).put("to", to).toString());
        return making;
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("files-being-made");
        VirtualHost.vhosts = Files.createDirectories(base.resolve("vhosts"));
        for (String site : List.of(A, B)) Files.writeString(VirtualHost.vhosts.resolve(site + ".conf"), "server {\n    server_name " + site + ";\n}\n");
        SiteUser.sites = Files.createDirectories(base.resolve("sites"));
        SiteUser.pool = Files.createDirectories(base.resolve("pool"));
        SiteUser.passwd = Files.writeString(base.resolve("passwd"), "");
        FilesBeingMade.folder = base.resolve("state/files-being-made");
        FilesBeingMade.pause = Duration.ofMillis(100);
        try {
            whileItIsMade();
            atTheNextStart();
            busy();
            stopped();
        } finally {
            try (var w = Files.walk(base)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static JSONObject copy(String site) {
        return SiteFiles.call(site, "copy", "big", "big-copy", new JSONObject().put("to", "old"), null);
    }

    static void whileItIsMade() throws Exception {
        System.out.println("== While it is made ==");
        String[] seen = new String[3];
        SiteFiles.launcher = (argv, env, stdin, to, timeout) -> {
            List<String> a = worker(argv);
            asked.add(a);
            if (a.get(0).equals("drop_making")) return says(dropAnswer);
            try {
                String making = new JSONObject(a.get(a.size() - 1)).getString("making");
                Path p = FilesBeingMade.folder.resolve(making);
                seen[0] = Files.readString(p);
                seen[1] = PosixFilePermissions.toString(Files.getPosixFilePermissions(p)) + " " + PosixFilePermissions.toString(Files.getPosixFilePermissions(p.getParent()));
                seen[2] = FilesBeingMade.of(A.toUpperCase()).contains(making) + " " + FilesBeingMade.of(B).isEmpty();
            } catch (Exception e) {
                seen[0] = e.toString();
            }
            return says("{\"success\":true,\"copied\":1}");
        };
        check("a copy goes", copy(A).optBoolean("success"));
        JSONObject o = new JSONObject(seen[0].startsWith("{") ? seen[0] : "{}");
        check("  written down before it begins, with its site and its folder (" + seen[0] + ")", o.optString("site").equals(A) && o.optString("to").equals("old"));
        check("  for root alone (" + seen[1] + ")", "rw------- rwx------".equals(seen[1]));
        check("  hidden on its site, not on another", "true true".equals(seen[2]));
        check("  once whole: nothing written down, nothing hidden, nothing to remove", writtenDown().isEmpty() && FilesBeingMade.of(A).isEmpty() && drops().isEmpty());

        SiteFiles.Launcher answers = SiteFiles.launcher;
        SiteFiles.launcher = (argv, env, stdin, to, timeout) ->
                worker(argv).get(0).equals("copy") ? new SiteFiles.Outcome(-1, new byte[0], true) : answers.run(argv, env, stdin, to, timeout);
        check("one stopped at its limit: removed at once, in its folder", "timeout".equals(copy(A).optString("code")) && drops().size() == 1
                && drops().get(0).get(2).equals("old") && SiteFilesWorker.MAKING.matcher(drops().get(0).get(3)).matches());
        check("  and no longer written down", writtenDown().isEmpty() && FilesBeingMade.of(A).isEmpty());
        dropAnswer = "{\"success\":false,\"code\":\"failed\"}";
        check("  not removable: in sight, to delete, not hidden for ever", "timeout".equals(copy(A).optString("code")) && writtenDown().isEmpty() && FilesBeingMade.of(A).isEmpty());
        dropAnswer = "{\"success\":true}";
        SiteFiles.launcher = answers;
    }

    static void atTheNextStart() throws Exception {
        System.out.println("\n== At the next start ==");
        asked.clear();
        FilesBeingMade.atBoot();
        check("nothing written down: nothing done", asked.isEmpty());
        String one = left(A, "old"), two = left(A, ""), other = left(B, ""), gone = left("deleted.example.net", "");
        Files.writeString(FilesBeingMade.folder.resolve(SiteFilesWorker.newMakingName()), "{\"site\":");
        Files.writeString(FilesBeingMade.folder.resolve("notes.txt"), "{\"site\":\"" + A + "\",\"to\":\"\"}");
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        SiteFiles.Launcher answers = SiteFiles.launcher;
        SiteFiles.launcher = (argv, env, stdin, to, timeout) -> {
            try { go.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return answers.run(argv, env, stdin, to, timeout);
        };
        FilesBeingMade.atBoot();
        check("hidden at once, before they are removed", FilesBeingMade.of(A).equals(java.util.Set.of(one, two)) && FilesBeingMade.of(B).equals(java.util.Set.of(other)));
        check("  one site after the other, as a work on its files: it is not deleted meanwhile", soon(() -> FileJobs.working(B)) && !FileJobs.working(A));
        go.countDown();
        check("both of a site and the other site's: removed, nothing written down any more", soon(() -> writtenDown().isEmpty() && FilesBeingMade.of(A).isEmpty() && FilesBeingMade.of(B).isEmpty())
                && drops().size() == 3);
        check("  each in its folder of its site", drops().stream().anyMatch(d -> d.get(1).equals(SiteFiles.publicHtml(A).toString()) && d.get(2).equals("old") && d.get(3).equals(one))
                && drops().stream().anyMatch(d -> d.get(1).equals(SiteFiles.publicHtml(A).toString()) && d.get(2).isEmpty() && d.get(3).equals(two))
                && drops().stream().anyMatch(d -> d.get(1).equals(SiteFiles.publicHtml(B).toString()) && d.get(3).equals(other)));
        check("  a site deleted meanwhile, a line cut while it was written, a file of another name: only forgotten", drops().stream().noneMatch(d -> d.get(3).equals(gone)));
        SiteFiles.launcher = answers;
        asked.clear();
        dropAnswer = "{\"success\":false,\"code\":\"denied\"}";
        left(A, "");
        FilesBeingMade.atBoot();
        check("one that cannot be removed: tried once, then in sight", soon(() -> writtenDown().isEmpty() && FilesBeingMade.of(A).isEmpty()) && drops().size() == 1);
        dropAnswer = "{\"success\":true}";
        check("  the site is free", soon(() -> !FileJobs.working(A)));
    }

    static void busy() throws Exception {
        System.out.println("\n== A site busy with something else ==");
        asked.clear();
        VirtualHost.busy.add(A);
        String making = left(A, "");
        FilesBeingMade.atBoot();
        Thread.sleep(400);
        check("waited for: hidden, not touched", drops().isEmpty() && FilesBeingMade.of(A).contains(making));
        VirtualHost.busy.remove(A);
        check("  then removed", soon(() -> writtenDown().isEmpty() && FilesBeingMade.of(A).isEmpty()) && drops().size() == 1);
        asked.clear();
        FilesBeingMade.tries = 2;
        VirtualHost.busy.add(A);
        making = left(A, "");
        FilesBeingMade.atBoot();
        check("busy to the end: in sight, and still written down for the next start", soon(() -> FilesBeingMade.of(A).isEmpty()) && drops().isEmpty() && writtenDown().equals(List.of(making)));
        VirtualHost.busy.remove(A);
        FilesBeingMade.atBoot();
        check("  which removes it", soon(() -> writtenDown().isEmpty()) && drops().size() == 1);
    }

    /** Last: a panel that stops does not begin anything again. */
    static void stopped() throws Exception {
        System.out.println("\n== The panel stopped while it is made ==");
        asked.clear();
        SiteFiles.Launcher answers = SiteFiles.launcher;
        java.util.concurrent.CountDownLatch cut = new java.util.concurrent.CountDownLatch(1), begun = new java.util.concurrent.CountDownLatch(1);
        SiteFiles.launcher = (argv, env, stdin, to, timeout) -> {
            if (!worker(argv).get(0).equals("copy")) return answers.run(argv, env, stdin, to, timeout);
            begun.countDown();
            try { cut.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return new SiteFiles.Outcome(-1, new byte[0], false);
        };
        FileJobs.waitFor = Duration.ZERO;
        FileJobs.run(A, "anna", "copy", () -> copy(A));
        begun.await();
        Thread stop = new Thread(RunningWork::stopAll);
        stop.start();
        check("the stop is known", soon(FileJobs::stopping));
        cut.countDown();
        stop.join();
        check("not removed now, and still written down", soon(() -> !FileJobs.working(A)) && drops().isEmpty() && writtenDown().size() == 1);
    }
}
